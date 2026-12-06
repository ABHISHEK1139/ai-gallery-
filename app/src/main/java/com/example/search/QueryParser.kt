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
)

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
        val consumedIndices = mutableSetOf<Int>()
        val activePeople = people.filter { !it.isIgnored }

        // Build alias -> list of matching PersonEntity (supports multiple sisters sharing "sister"/"didi")
        val aliasToPeople = mutableMapOf<String, MutableList<PersonEntity>>()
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
            for (n in names.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()) {
                aliasToPeople.getOrPut(n) { mutableListOf() }.add(person)
            }
        }

        val personSlots = mutableListOf<PersonSlot>()
        val matchedSlotKeys = mutableSetOf<String>()

        // 1. Match people & relationship aliases (exact match first; special care for Hinglish "me" vs "mein")
        for (i in tokens.indices) {
            val tok = tokens[i].lowercase()
            // Avoid matching "me" when preceded by place preposition? Actually "me with my sister" has "me" at start!
            // In Hinglish "ayodhya me" ("in ayodhya") means "in", whereas leading "me" or "with me" means Self.
            if (tok == "me") {
                val prev = tokens.getOrNull(i - 1)?.lowercase()
                val looksLikeHindiIn = prev != null && knownPlaces.any { it.equals(prev, ignoreCase = true) }
                if (looksLikeHindiIn) continue
            }
            val matched = aliasToPeople[tok]
            if (!matched.isNullOrEmpty()) {
                val slotKey = "person:${matched.map { it.id }.sorted().joinToString(",")}"
                if (slotKey !in droppedFilterKeys && slotKey !in matchedSlotKeys) {
                    val label = if (matched.size == 1) {
                        matched.first().displayName ?: tok.replaceFirstChar { it.uppercase() }
                    } else {
                        tok.replaceFirstChar { it.uppercase() }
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
                consumedIndices.add(i)
            }
        }

        // 2. Match known places (exact or multi-word prefix)
        var placeFilter: String? = null
        val sortedPlaces = knownPlaces.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        val lowerQuery = trimmed.lowercase()
        for (place in sortedPlaces) {
            val lowerPlace = place.lowercase()
            if (lowerQuery.contains(lowerPlace)) {
                val key = "place:$lowerPlace"
                if (key !in droppedFilterKeys) {
                    placeFilter = place
                }
                val placeTokens = tokenize(lowerPlace).toSet()
                tokens.forEachIndexed { idx, t ->
                    if (t.lowercase() in placeTokens) consumedIndices.add(idx)
                }
                break
            }
        }

        // 3. Match solar phase / time-of-day
        val solarPhases = mutableSetOf<String>()
        var solarLabel: String? = null
        for (i in tokens.indices) {
            if (i in consumedIndices) continue
            val tok = tokens[i].lowercase()
            val phases = RelationshipRules.SOLAR_KEYWORDS[tok]
            if (phases != null) {
                val key = "solar:$tok"
                if (key !in droppedFilterKeys && "solar" !in droppedFilterKeys) {
                    solarPhases.addAll(phases)
                    if (solarLabel == null) solarLabel = tok.replaceFirstChar { it.uppercase() }
                }
                consumedIndices.add(i)
            }
        }

        // 4. Match media type hints, screenshots, and date hints
        var mediaTypeHint: String? = null
        var explicitlyRequestsScreenshots = false
        var yearFilter: Int? = null
        var monthFilter: Int? = null

        for (i in tokens.indices) {
            if (i in consumedIndices) continue
            val tok = tokens[i].lowercase()
            when {
                tok in RelationshipRules.VIDEO_KEYWORDS -> {
                    if ("media_type" !in droppedFilterKeys) mediaTypeHint = "video"
                    consumedIndices.add(i)
                }
                tok in RelationshipRules.PHOTO_KEYWORDS -> {
                    if ("media_type" !in droppedFilterKeys) mediaTypeHint = "image"
                    consumedIndices.add(i)
                }
                tok in RelationshipRules.SCREENSHOT_KEYWORDS -> {
                    explicitlyRequestsScreenshots = true
                }
                tok.matches(Regex("""(19|20)\d{2}""")) -> {
                    if ("year" !in droppedFilterKeys) yearFilter = tok.toInt()
                    consumedIndices.add(i)
                }
                RelationshipRules.MONTHS.containsKey(tok) -> {
                    if ("month" !in droppedFilterKeys) monthFilter = RelationshipRules.MONTHS[tok]
                    consumedIndices.add(i)
                }
            }
        }

        // 5. Remaining semantic terms + action expansion + non-silent phonetic/edit-distance suggestions
        val semanticTerms = mutableListOf<String>()
        val expandedHints = mutableListOf<String>()
        val suggestions = mutableListOf<QuerySuggestion>()
        val seenSuggestions = mutableSetOf<String>()

        for (i in tokens.indices) {
            if (i in consumedIndices) continue
            val rawTok = tokens[i]
            val lowerTok = rawTok.lowercase()
            if (lowerTok in RelationshipRules.STOP_WORDS || lowerTok.length < 2) continue

            semanticTerms.add(rawTok)
            RelationshipRules.ACTION_SYNONYMS[lowerTok]?.let { expandedHints.addAll(it) }

            // Check single-token fuzzy suggestions against people & places
            suggestFuzzyMatch(rawTok, candidateNamesForFuzzy, "person")?.let { sug ->
                if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                    suggestions.add(sug)
                }
            }
            val placeCandidates = sortedPlaces.map { it to it.lowercase() }
            suggestFuzzyMatch(rawTok, placeCandidates, "place")?.let { sug ->
                if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                    suggestions.add(sug)
                }
            }
        }

        // Also check 2-word phonetic splits (e.g. voice mishearing "Cab here" -> "Kabir", "I owe diya" -> "Ayodhya")
        for (i in 0 until tokens.size - 1) {
            if (i in consumedIndices && (i + 1) in consumedIndices) continue
            val combinedRaw = "${tokens[i]} ${tokens[i + 1]}"
            val combinedCompact = "${tokens[i]}${tokens[i + 1]}".lowercase()
            if (combinedCompact.length >= 4) {
                suggestFuzzyMatch(combinedRaw, candidateNamesForFuzzy, "person", compactOverride = combinedCompact)?.let { sug ->
                    if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                        suggestions.add(sug)
                    }
                }
                val placeCandidates = sortedPlaces.map { it to it.lowercase() }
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
            val editDist = levenshtein(probe, compactCand)
            val phonDist = levenshtein(probePhonetic, phoneticSkeleton(compactCand))
            val effectiveDist = min(editDist, phonDist)
            val maxAllowed = if (compactCand.length <= 5) 1 else 2
            if (effectiveDist in 1..maxAllowed && effectiveDist < bestDist) {
                bestDist = effectiveDist
                bestLabel = label
            }
        }
        return bestLabel?.let { QuerySuggestion(originalText, it, category) }
    }

    companion object {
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
