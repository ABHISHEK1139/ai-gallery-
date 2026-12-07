package com.example.search

import com.example.data.db.PersonEntity
import com.example.domain.RelationshipRules
import org.json.JSONArray
import kotlin.math.min

data class PersonSlot(
    val label: String,
    val matchedPersonIds: Set<Long>,
    val isAmbiguousGroup: Boolean // true when e.g. two sisters both match "sister" / "didi"
)

data class QuerySuggestion(
    val originalToken: String,
    val suggestedText: String,
    val category: String // "person" | "place"
)

data class ParsedQuery(
    val rawQuery: String,
    val personSlots: List<PersonSlot>,
    val placeFilter: String?,
    val solarPhases: Set<String>,
    val solarLabel: String?,
    val mediaTypeHint: String?, // "image" | "video" | null
    val yearFilter: Int?,
    val monthFilter: Int?,
    val explicitlyRequestsScreenshots: Boolean,
    val semanticTerms: List<String>,
    val expandedActionHints: List<String>,
    val suggestions: List<QuerySuggestion>
) {
    val hasStructuredFilters: Boolean
        get() = personSlots.isNotEmpty() ||
            placeFilter != null ||
            solarPhases.isNotEmpty() ||
            mediaTypeHint != null ||
            yearFilter != null ||
            monthFilter != null ||
            explicitlyRequestsScreenshots

    val hasSemanticTerms: Boolean
        get() = semanticTerms.isNotEmpty()

    val isPureMetadataQuery: Boolean
        get() = hasStructuredFilters && !hasSemanticTerms && expandedActionHints.isEmpty()
}

class QueryParser {

    fun parse(
        rawQuery: String,
        people: List<PersonEntity>,
        knownPlaces: List<String>,
        droppedFilterKeys: Set<String> = emptySet()
    ): ParsedQuery {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            return ParsedQuery(
                rawQuery = "",
                personSlots = emptyList(),
                placeFilter = null,
                solarPhases = emptySet(),
                solarLabel = null,
                mediaTypeHint = null,
                yearFilter = null,
                monthFilter = null,
                explicitlyRequestsScreenshots = false,
                semanticTerms = emptyList(),
                expandedActionHints = emptyList(),
                suggestions = emptyList()
            )
        }

        val tokens = tokenize(trimmed)
        val lowerTokens = tokens.map { it.lowercase() }
        val consumedIndices = mutableSetOf<Int>()
        val activePeople = people.filter { !it.isIgnored }

        // Build normalized token-sequence alias -> list of matching PersonEntity (supports multi-word names like "Abhishek Kumar")
        val aliasTokensToPeople = mutableMapOf<List<String>, MutableList<PersonEntity>>()
        val candidateNamesForFuzzy = mutableListOf<Pair<String, String>>() // (displayLabel, normalized)

        for (person in activePeople) {
            val names = mutableListOf<String>()
            person.displayName?.takeIf { it.isNotBlank() }?.let {
                names.add(it)
                candidateNamesForFuzzy.add(it to it.lowercase())
            }
            person.relationship?.takeIf { it.isNotBlank() }?.let { rel ->
                names.add(rel)
                names.addAll(RelationshipRules.defaultAliasesFor(rel))
            }
            parseJsonStringList(person.aliasesJson).forEach { alias ->
                names.add(alias)
                candidateNamesForFuzzy.add(alias to alias.lowercase())
            }
            if (person.isSelf) {
                names.addAll(RelationshipRules.defaultAliasesFor("me"))
            }
            for (n in names.map { it.trim() }.filter { it.isNotBlank() }.distinct()) {
                val seq = tokenize(n).map { it.lowercase() }
                if (seq.isNotEmpty()) {
                    val list = aliasTokensToPeople.getOrPut(seq) { mutableListOf() }
                    if (list.none { it.id == person.id }) list.add(person)
                }
            }
        }

        val personSlots = mutableListOf<PersonSlot>()
        val matchedSlotKeys = mutableSetOf<String>()
        val personConsumedIndices = mutableSetOf<Int>()

        // 1. Match people & relationship aliases using dynamic longest-first token spans up to 16 tokens (R28)
        val maxAliasTokens = aliasTokensToPeople.keys.maxOfOrNull { it.size }?.coerceIn(1, 16) ?: 3
        var i = 0
        while (i < tokens.size) {
            if (i in consumedIndices) {
                i++
                continue
            }
            var matchedSpanLen = 0
            for (spanLen in maxAliasTokens downTo 1) {
                if (i + spanLen > tokens.size) continue
                if ((i until i + spanLen).any { it in consumedIndices }) continue
                val spanLower = lowerTokens.subList(i, i + spanLen)
                // Special care for single-token Hinglish "me" ("diwali me", "2024 me", "ayodhya me" = "in/during ...")
                // Only treat "me" as Self at query start, after English prepositions/conjunctions, or right after another person.
                if (spanLen == 1 && spanLower[0] == "me") {
                    val prev = lowerTokens.getOrNull(i - 1)
                    val isEnglishSelfContext = i == 0 ||
                        prev in ENGLISH_ME_PRECEDERS ||
                        (i - 1) in personConsumedIndices
                    if (!isEnglishSelfContext) continue
                }
                val matched = aliasTokensToPeople[spanLower]
                if (!matched.isNullOrEmpty()) {
                    val slotKey = "person:${matched.map { it.id }.sorted().joinToString(",")}"
                    if (slotKey !in droppedFilterKeys) {
                        if (slotKey !in matchedSlotKeys) {
                            val rawSpan = tokens.subList(i, i + spanLen).joinToString(" ")
                            val label = if (matched.size == 1) {
                                matched.first().displayName ?: rawSpan.replaceFirstChar { it.uppercase() }
                            } else {
                                rawSpan.replaceFirstChar { it.uppercase() }
                            }
                            personSlots.add(
                                PersonSlot(
                                    label = label,
                                    matchedPersonIds = matched.map { it.id }.toSet(),
                                    isAmbiguousGroup = matched.size > 1
                                )
                            )
                            matchedSlotKeys.add(slotKey)
                        }
                        for (idx in i until i + spanLen) {
                            consumedIndices.add(idx)
                            personConsumedIndices.add(idx)
                        }
                    }
                    matchedSpanLen = spanLen
                    break
                }
            }
            i += if (matchedSpanLen > 0) matchedSpanLen else 1
        }

        // 2. Match known places strictly on complete word-boundary token spans (F30: "Goa" NEVER matches "goal")
        // AI-NEW-L4: Only break once a place filter is actually applied (not skipped due to droppedFilterKeys)
        var placeFilter: String? = null
        val sortedPlaces = knownPlaces
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .sortedByDescending { tokenize(it).size * 100 + it.length }

        for (place in sortedPlaces) {
            val placeTokens = tokenize(place).map { it.lowercase() }
            if (placeTokens.isEmpty() || placeTokens.size > lowerTokens.size) continue
            val matchStart = findTokenSpan(lowerTokens, placeTokens, consumedIndices)
            if (matchStart >= 0) {
                val key = "place:${place.lowercase()}"
                if (key !in droppedFilterKeys) {
                    placeFilter = place
                    for (idx in matchStart until matchStart + placeTokens.size) {
                        consumedIndices.add(idx)
                    }
                    break
                }
            }
        }

        // 2b. Canonical city aliases (e.g., "delhi" -> "New Delhi", "bangalore" -> "Bengaluru") & unambiguous prefixed suffixes
        if (placeFilter == null && sortedPlaces.isNotEmpty()) {
            val placeByLower = sortedPlaces.associateBy { it.lowercase() }
            for (idx in lowerTokens.indices) {
                if (idx in consumedIndices) continue
                val tok = lowerTokens[idx]
                val canonicalTarget = PLACE_CANONICAL_ALIASES[tok]?.let { placeByLower[it] }
                val candidatePlace = canonicalTarget ?: run {
                    if (tok.length >= 4) {
                        val suffixMatches = sortedPlaces.filter { p ->
                            val pToks = tokenize(p).map { it.lowercase() }
                            pToks.size == 2 && pToks[0] in PLACE_PREFIX_TOKENS && pToks[1] == tok
                        }
                        if (suffixMatches.size == 1) suffixMatches.first() else null
                    } else null
                }
                if (candidatePlace != null) {
                    val key = "place:${candidatePlace.lowercase()}"
                    if (key !in droppedFilterKeys) {
                        placeFilter = candidatePlace
                        consumedIndices.add(idx)
                        break
                    }
                }
            }
        }

        // 3. Match solar phase / time-of-day
        val solarPhases = mutableSetOf<String>()
        var solarLabel: String? = null
        for (idx in tokens.indices) {
            if (idx in consumedIndices) continue
            val tok = lowerTokens[idx]
            if (tok == "golden") {
                if (lowerTokens.getOrNull(idx + 1) == "hour" && (idx + 1) !in consumedIndices) {
                    val key = "solar:golden_hour"
                    if (key !in droppedFilterKeys && "solar" !in droppedFilterKeys) {
                        solarPhases.add("golden_hour")
                        if (solarLabel == null) solarLabel = "Golden hour"
                        consumedIndices.add(idx)
                        consumedIndices.add(idx + 1)
                    }
                }
                continue
            }
            val phases = RelationshipRules.SOLAR_KEYWORDS[tok]
            if (phases != null) {
                val key = "solar:$tok"
                if (key !in droppedFilterKeys && "solar" !in droppedFilterKeys) {
                    solarPhases.addAll(phases)
                    if (solarLabel == null) solarLabel = tok.replaceFirstChar { it.uppercase() }
                    consumedIndices.add(idx)
                }
            }
        }

        // 4. Match media type hints, screenshots, and date hints
        // AI-M10: Conflicting video + photo hints cancel out to null instead of last-token-wins
        var sawVideoHint = false
        var sawPhotoHint = false
        var explicitlyRequestsScreenshots = false
        var yearFilter: Int? = null
        var monthFilter: Int? = null

        for (idx in tokens.indices) {
            if (idx in consumedIndices) continue
            val tok = lowerTokens[idx]
            when {
                tok in RelationshipRules.VIDEO_KEYWORDS -> {
                    if ("media_type" !in droppedFilterKeys) {
                        sawVideoHint = true
                        consumedIndices.add(idx)
                    }
                }
                tok in RelationshipRules.PHOTO_KEYWORDS -> {
                    if ("media_type" !in droppedFilterKeys) {
                        sawPhotoHint = true
                        consumedIndices.add(idx)
                    }
                }
                tok in RelationshipRules.SCREENSHOT_KEYWORDS -> {
                    if ("screenshots" !in droppedFilterKeys) {
                        explicitlyRequestsScreenshots = true
                        consumedIndices.add(idx)
                    }
                }
                tok.matches(Regex("""(19|20)\d{2}""")) -> {
                    if ("year" !in droppedFilterKeys) {
                        yearFilter = tok.toInt()
                        consumedIndices.add(idx)
                    }
                }
                RelationshipRules.MONTHS.containsKey(tok) -> {
                    if ("month" !in droppedFilterKeys) {
                        monthFilter = RelationshipRules.MONTHS[tok]
                        consumedIndices.add(idx)
                    }
                }
            }
        }
        val mediaTypeHint: String? = when {
            sawVideoHint && sawPhotoHint -> null
            sawVideoHint -> "video"
            sawPhotoHint -> "image"
            else -> null
        }

        // 5. Remaining semantic terms + action expansion + non-silent phonetic/edit-distance suggestions
        val semanticTerms = mutableListOf<String>()
        val expandedHints = mutableListOf<String>()
        val suggestions = mutableListOf<QuerySuggestion>()
        val seenSuggestions = mutableSetOf<String>()

        val placeCandidates = sortedPlaces.map { it to it.lowercase() }

        for (idx in tokens.indices) {
            if (idx in consumedIndices) continue
            val rawTok = tokens[idx]
            val lowerTok = lowerTokens[idx]
            if (lowerTok in RelationshipRules.STOP_WORDS || lowerTok.length < 2) continue

            semanticTerms.add(rawTok)
            RelationshipRules.ACTION_SYNONYMS[lowerTok]?.let { expandedHints.addAll(it) }

            suggestFuzzyMatch(rawTok, candidateNamesForFuzzy, "person")?.let { sug ->
                if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                    suggestions.add(sug)
                }
            }
            suggestFuzzyMatch(rawTok, placeCandidates, "place")?.let { sug ->
                if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                    suggestions.add(sug)
                }
            }
        }

        // Also check 2-word phonetic splits (e.g. voice mishearing "Cab here" -> "Kabir", "I owe diya" -> "Ayodhya")
        for (idx in 0 until tokens.size - 1) {
            if (idx in consumedIndices && (idx + 1) in consumedIndices) continue
            val combinedRaw = "${tokens[idx]} ${tokens[idx + 1]}"
            val combinedCompact = "${lowerTokens[idx]}${lowerTokens[idx + 1]}"
            if (combinedCompact.length >= 4) {
                suggestFuzzyMatch(combinedRaw, candidateNamesForFuzzy, "person", compactOverride = combinedCompact)?.let { sug ->
                    if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                        suggestions.add(sug)
                    }
                }
                suggestFuzzyMatch(combinedRaw, placeCandidates, "place", compactOverride = combinedCompact)?.let { sug ->
                    if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                        suggestions.add(sug)
                    }
                }
            }
        }

        return ParsedQuery(
            rawQuery = trimmed,
            personSlots = personSlots,
            placeFilter = placeFilter,
            solarPhases = solarPhases,
            solarLabel = solarLabel,
            mediaTypeHint = mediaTypeHint,
            yearFilter = yearFilter,
            monthFilter = monthFilter,
            explicitlyRequestsScreenshots = explicitlyRequestsScreenshots,
            semanticTerms = semanticTerms.distinct(),
            expandedActionHints = expandedHints.distinct(),
            suggestions = suggestions.take(3)
        )
    }

    private fun findTokenSpan(
        haystack: List<String>,
        needle: List<String>,
        consumedIndices: Set<Int>
    ): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (start in 0..(haystack.size - needle.size)) {
            if ((start until start + needle.size).any { it in consumedIndices }) continue
            var matches = true
            for (k in needle.indices) {
                if (haystack[start + k] != needle[k]) {
                    matches = false
                    break
                }
            }
            if (matches) return start
        }
        return -1
    }

    private fun suggestFuzzyMatch(
        originalText: String,
        candidates: List<Pair<String, String>>,
        category: String,
        compactOverride: String? = null
    ): QuerySuggestion? {
        val probe = compactOverride ?: originalText.lowercase()
        if (probe.length < 3) return null
        val probePhonetic = phoneticSkeleton(probe)

        var bestLabel: String? = null
        var bestDist = Int.MAX_VALUE

        for ((label, lowerLabel) in candidates) {
            if (lowerLabel == probe) return null // exact match already handled
            val compactCand = lowerLabel.replace(" ", "")
            val maxAllowed = if (compactCand.length <= 5) 1 else 2
            if (kotlin.math.abs(probe.length - compactCand.length) > maxAllowed + 2) continue
            val editDist = levenshtein(probe, compactCand)
            val phonDist = levenshtein(probePhonetic, phoneticSkeleton(compactCand))
            val effectiveDist = min(editDist, phonDist)
            if (effectiveDist in 1..maxAllowed && effectiveDist < bestDist) {
                bestDist = effectiveDist
                bestLabel = label
            }
        }
        return bestLabel?.let { QuerySuggestion(originalText, it, category) }
    }

    companion object {
        private val ENGLISH_ME_PRECEDERS = setOf(
            "with", "and", "or", "of", "for", "by", "to", "from", "near", "beside",
            "only", "just", "featuring", "showing", "about", "like", "plus", "not", "without", "behind", "around"
        )

        private val PLACE_PREFIX_TOKENS = setOf(
            "new", "old", "north", "south", "east", "west", "greater", "navi", "san", "los", "las", "st", "saint"
        )

        private val PLACE_CANONICAL_ALIASES = mapOf(
            "delhi" to "new delhi",
            "bangalore" to "bengaluru",
            "bombay" to "mumbai",
            "calcutta" to "kolkata",
            "madras" to "chennai",
            "banaras" to "varanasi",
            "benaras" to "varanasi",
            "kashi" to "varanasi",
            "allahabad" to "prayagraj",
            "baroda" to "vadodara",
            "poona" to "pune",
            "trivandrum" to "thiruvananthapuram",
            "cochin" to "kochi",
            "mysore" to "mysuru",
            "gurgaon" to "gurugram",
            "nyc" to "new york"
        )

        fun tokenize(input: String): List<String> {
            return input.split(Regex("""[^\p{L}\p{M}\p{Nd}]+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        fun parseJsonStringList(json: String?): List<String> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                (0 until arr.length()).mapNotNull { idx -> arr.optString(idx)?.takeIf { it.isNotBlank() } }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun phoneticSkeleton(s: String): String {
            return s.lowercase()
                .replace("ph", "f")
                .replace("kh", "k")
                .replace("gh", "g")
                .replace("bh", "b")
                .replace("dh", "d")
                .replace("th", "t")
                .replace("c", "k")
                .replace("v", "w")
                .replace("z", "s")
                .replace("ee", "i")
                .replace("oo", "u")
                .replace(Regex("[aeiouh]+"), "")
        }

        fun levenshtein(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                }
                val tmp = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }
    }
}
