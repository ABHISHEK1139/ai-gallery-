package com.example.search

import com.example.data.db.PersonEntity
import com.example.domain.RelationshipRules
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import kotlin.math.min

data class PersonSlot(
    val label: String,
    val matchedPersonIds: Set<Long>,
    val isAmbiguousGroup: Boolean, // true when e.g. two sisters both match "sister" / "didi"
    val filterKey: String = "",
    val isFuzzyMatch: Boolean = false
)

data class QuerySuggestion(
    val originalToken: String,
    val suggestedText: String,
    val category: String // "person" | "place"
)

data class QueryRewriteResult(
    val peopleHints: List<String> = emptyList(),
    val timeHint: String? = null,
    val placeHint: String? = null,
    val visualQuery: String? = null,
    val exactCodes: List<String> = emptyList()
)

fun interface QueryRewriter {
    suspend fun rewrite(rawQuery: String): QueryRewriteResult?
}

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
    val suggestions: List<QuerySuggestion>,
    val solarKeywords: List<String> = emptyList(),
    val seasonHint: String? = null,
    val seasonMonths: Set<Int> = emptySet(),
    val placeFilterKey: String? = null,
    val rewrittenVisualQuery: String? = null,
    val excludedPersonSlots: List<PersonSlot> = emptyList(),
    val dayDateFilter: String? = null,
    val dayDateLabel: String? = null,
    val explicitlyExcludesScreenshots: Boolean = false,
    val softYearBoost: Int? = null,
    val semanticEmbeddingQuery: String? = null,
    val exactQuotedPhrases: List<String> = emptyList(),
    val isStrictExactMode: Boolean = false,
    val extractedIdentifiers: List<String> = emptyList()
) {
    val hasStructuredFilters: Boolean
        get() = personSlots.isNotEmpty() ||
            excludedPersonSlots.isNotEmpty() ||
            placeFilter != null ||
            solarPhases.isNotEmpty() ||
            mediaTypeHint != null ||
            yearFilter != null ||
            monthFilter != null ||
            dayDateFilter != null ||
            explicitlyRequestsScreenshots ||
            explicitlyExcludesScreenshots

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
        droppedFilterKeys: Set<String> = emptySet(),
        referenceDateYmd: String? = null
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

        val exactQuotedPhrases = QUOTED_PHRASE_RE.findAll(trimmed)
            .mapNotNull { m -> m.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } }
            .distinct()
            .toList()
        val isStrictExactMode = exactQuotedPhrases.isNotEmpty()

        val tokens = tokenize(trimmed)
        val lowerTokens = tokens.map { it.lowercase() }
        val consumedIndices = mutableSetOf<Int>()
        val quotedTokenIndices = mutableSetOf<Int>()
        for (phrase in exactQuotedPhrases) {
            val pToks = tokenize(phrase).map { it.lowercase() }
            if (pToks.isNotEmpty()) {
                val start = findTokenSpan(lowerTokens, pToks, emptySet())
                if (start >= 0) {
                    for (k in start until start + pToks.size) quotedTokenIndices.add(k)
                }
            }
        }

        // Pre-extract structured single/multi-token identifiers (Aadhaar, PAN, Vehicle Plate, Phone, Invoice IDs)
        // so embedded 4-digit chunks like "2024 5678 9012" are NEVER misparsed as yearFilter or dropped.
        val idPreAnalysis = IdentifierQueryClassifier.analyze(trimmed)
        val extractedIdentifiers = idPreAnalysis.identifierTokens
        val protectedIdIndices = mutableSetOf<Int>()
        for (spanText in idPreAnalysis.matchedSpans) {
            val spanToks = tokenize(spanText).map { it.lowercase() }
            if (spanToks.isNotEmpty()) {
                val start = findTokenSpan(lowerTokens, spanToks, protectedIdIndices)
                if (start >= 0) {
                    for (k in start until start + spanToks.size) {
                        protectedIdIndices.add(k)
                        consumedIndices.add(k)
                    }
                }
            }
        }

        val activePeople = people.filter { !it.isIgnored && !it.deleted && it.mergedIntoUuid == null }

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
        val excludedPersonSlots = mutableListOf<PersonSlot>()
        val matchedSlotKeys = mutableSetOf<String>()
        val excludedSlotKeys = mutableSetOf<String>()
        val personConsumedIndices = mutableSetOf<Int>()

        fun isNegatedPersonSpan(startIdx: Int, spanLen: Int): Boolean {
            val prev = lowerTokens.getOrNull(startIdx - 1)
            val after1 = lowerTokens.getOrNull(startIdx + spanLen)
            val after2 = lowerTokens.getOrNull(startIdx + spanLen + 1)
            return prev in NEGATION_PREFIX_WORDS ||
                after1 == "bina" ||
                (after1 == "ke" && after2 == "bina")
        }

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
                // Positional disambiguation for Hinglish "me" / "mai" / "main":
                // "wo thand mai chicken" or "diwali me" means "in/during", NOT Self!
                // Only treat as Self at query start, after English/Hinglish self preceders ("with", "and", "aur"),
                // or right after another person.
                if (spanLen == 1 && spanLower[0] in POSITIONAL_SELF_AMBIGUOUS_WORDS) {
                    val prev = lowerTokens.getOrNull(i - 1)
                    val isSelfContext = i == 0 ||
                        prev in SELF_CONTEXT_PRECEDERS ||
                        (i - 1) in personConsumedIndices
                    if (!isSelfContext) continue
                }
                val matched = aliasTokensToPeople[spanLower]
                if (!matched.isNullOrEmpty()) {
                    val isNegated = isNegatedPersonSpan(i, spanLen)
                    val idsStr = matched.map { it.id }.sorted().joinToString(",")
                    val slotKey = if (isNegated) "exclude_person:$idsStr" else "person:$idsStr"
                    val rawSpan = tokens.subList(i, i + spanLen).joinToString(" ")
                    val label = if (matched.size == 1) {
                        matched.first().displayName ?: rawSpan.replaceFirstChar { it.uppercase() }
                    } else {
                        rawSpan.replaceFirstChar { it.uppercase() }
                    }
                    val labelKey = if (isNegated) "exclude_person:${label.lowercase()}" else "person:${label.lowercase()}"
                    val categoryDropped = if (isNegated) "exclude_person" in droppedFilterKeys else "person" in droppedFilterKeys
                    if (slotKey !in droppedFilterKeys && labelKey !in droppedFilterKeys && !categoryDropped) {
                        val targetList = if (isNegated) excludedPersonSlots else personSlots
                        val seenKeys = if (isNegated) excludedSlotKeys else matchedSlotKeys
                        if (slotKey !in seenKeys) {
                            targetList.add(
                                PersonSlot(
                                    label = label,
                                    matchedPersonIds = matched.map { it.id }.toSet(),
                                    isAmbiguousGroup = matched.size > 1,
                                    filterKey = slotKey,
                                    isFuzzyMatch = false
                                )
                            )
                            seenKeys.add(slotKey)
                        }
                        for (idx in i until i + spanLen) {
                            consumedIndices.add(idx)
                            personConsumedIndices.add(idx)
                        }
                        if (isNegated) {
                            if (lowerTokens.getOrNull(i - 1) in NEGATION_PREFIX_WORDS) consumedIndices.add(i - 1)
                            if (lowerTokens.getOrNull(i + spanLen) == "bina") consumedIndices.add(i + spanLen)
                            if (lowerTokens.getOrNull(i + spanLen) == "ke" && lowerTokens.getOrNull(i + spanLen + 1) == "bina") {
                                consumedIndices.add(i + spanLen)
                                consumedIndices.add(i + spanLen + 1)
                            }
                        }
                    }
                    matchedSpanLen = spanLen
                    break
                }
            }
            i += if (matchedSpanLen > 0) matchedSpanLen else 1
        }

        val fuzzyPersonSuggestions = mutableListOf<QuerySuggestion>()

        // 1b. Dynamic multi-word (2-token) fuzzy Person lookup (e.g. "Bharat Shrma" -> "Bharat Sharma")
        // Skipped for tokens wrapped in strict quotes ("...").
        for (idx in 0 until tokens.size - 1) {
            if (idx in consumedIndices || (idx + 1) in consumedIndices) continue
            if (idx in quotedTokenIndices || (idx + 1) in quotedTokenIndices) continue
            val t0 = lowerTokens[idx]
            val t1 = lowerTokens[idx + 1]
            if (t0.length < 3 || t1.length < 3) continue
            if (isReservedKeywordOrStopWord(t0) || isReservedKeywordOrStopWord(t1)) continue
            val fuzzyMultiMatched = aliasTokensToPeople.entries
                .filter { (seq, _) ->
                    seq.size == 2 &&
                        isFuzzyPersonTokenMatch(t0, seq[0]) &&
                        isFuzzyPersonTokenMatch(t1, seq[1]) &&
                        (t0 != seq[0] || t1 != seq[1])
                }
                .flatMap { it.value }
                .distinctBy { it.id }
            if (fuzzyMultiMatched.size == 1) {
                val matched = fuzzyMultiMatched.first()
                val isNegated = isNegatedPersonSpan(idx, 2)
                val slotKey = if (isNegated) "exclude_person:${matched.id}" else "person:${matched.id}"
                val label = matched.displayName ?: "${tokens[idx]} ${tokens[idx + 1]}"
                val labelKey = if (isNegated) "exclude_person:${label.lowercase()}" else "person:${label.lowercase()}"
                val categoryDropped = if (isNegated) "exclude_person" in droppedFilterKeys else "person" in droppedFilterKeys
                if (slotKey !in droppedFilterKeys && labelKey !in droppedFilterKeys && !categoryDropped) {
                    val targetList = if (isNegated) excludedPersonSlots else personSlots
                    val seenKeys = if (isNegated) excludedSlotKeys else matchedSlotKeys
                    if (slotKey !in seenKeys) {
                        targetList.add(
                            PersonSlot(
                                label = label,
                                matchedPersonIds = setOf(matched.id),
                                isAmbiguousGroup = false,
                                filterKey = slotKey,
                                isFuzzyMatch = true
                            )
                        )
                        seenKeys.add(slotKey)
                    }
                    consumedIndices.add(idx)
                    consumedIndices.add(idx + 1)
                    personConsumedIndices.add(idx)
                    personConsumedIndices.add(idx + 1)
                    fuzzyPersonSuggestions.add(QuerySuggestion("${tokens[idx]} ${tokens[idx + 1]}", label, "person"))
                }
            }
        }

        // 1c. Dynamic single-token fuzzy & Indian phonetic Person lookup against saved People DB
        for (idx in tokens.indices) {
            if (idx in consumedIndices || idx in quotedTokenIndices) continue
            val tok = lowerTokens[idx]
            if (tok.length < 4 || isReservedKeywordOrStopWord(tok)) continue
            val fuzzyMatchedPeople = aliasTokensToPeople.entries
                .filter { (seq, _) ->
                    seq.size == 1 && seq[0].length >= 4 && isFuzzyPersonTokenMatch(tok, seq[0])
                }
                .flatMap { it.value }
                .distinctBy { it.id }
            if (fuzzyMatchedPeople.size == 1) {
                val matched = fuzzyMatchedPeople.first()
                val isNegated = isNegatedPersonSpan(idx, 1)
                val slotKey = if (isNegated) "exclude_person:${matched.id}" else "person:${matched.id}"
                val label = matched.displayName ?: tokens[idx]
                val labelKey = if (isNegated) "exclude_person:${label.lowercase()}" else "person:${label.lowercase()}"
                val categoryDropped = if (isNegated) "exclude_person" in droppedFilterKeys else "person" in droppedFilterKeys
                if (slotKey !in droppedFilterKeys && labelKey !in droppedFilterKeys && !categoryDropped) {
                    val targetList = if (isNegated) excludedPersonSlots else personSlots
                    val seenKeys = if (isNegated) excludedSlotKeys else matchedSlotKeys
                    if (slotKey !in seenKeys) {
                        targetList.add(
                            PersonSlot(
                                label = label,
                                matchedPersonIds = setOf(matched.id),
                                isAmbiguousGroup = false,
                                filterKey = slotKey,
                                isFuzzyMatch = true
                            )
                        )
                        seenKeys.add(slotKey)
                    }
                    consumedIndices.add(idx)
                    personConsumedIndices.add(idx)
                    fuzzyPersonSuggestions.add(QuerySuggestion(tokens[idx], label, "person"))
                }
            }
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
                if (key !in droppedFilterKeys && "place" !in droppedFilterKeys) {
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
                } ?: run {
                    if (tok.length >= 5 && !isReservedKeywordOrStopWord(tok)) {
                        val fuzzyPlaces = sortedPlaces.filter { p ->
                            val cp = p.lowercase().replace(" ", "")
                            cp.length >= 5 && kotlin.math.abs(cp.length - tok.length) <= 1 && levenshtein(tok, cp) == 1
                        }
                        if (fuzzyPlaces.size == 1) fuzzyPlaces.first() else null
                    } else null
                }
                if (candidatePlace != null) {
                    val key = "place:${candidatePlace.lowercase()}"
                    if (key !in droppedFilterKeys && "place" !in droppedFilterKeys) {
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
        val solarKeywords = mutableListOf<String>()
        for (idx in tokens.indices) {
            if (idx in consumedIndices) continue
            val tok = lowerTokens[idx]
            if (tok == "golden") {
                if (lowerTokens.getOrNull(idx + 1) == "hour" && (idx + 1) !in consumedIndices) {
                    val key = "solar:golden_hour"
                    if (key !in droppedFilterKeys && "solar" !in droppedFilterKeys) {
                        solarPhases.add("golden_hour")
                        solarKeywords.add("golden hour")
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
                    solarKeywords.add(tok)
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
        var explicitlyExcludesScreenshots = false
        var yearFilter: Int? = null
        var monthFilter: Int? = null
        var dayDateFilter: String? = null
        var dayDateLabel: String? = null
        var softYearBoost: Int? = null

        val refCal = parseReferenceCalendar(referenceDateYmd)
        for (idx in tokens.indices) {
            if (idx in consumedIndices) continue
            val tok = lowerTokens[idx]
            val nextTok = lowerTokens.getOrNull(idx + 1)
            val next2Tok = lowerTokens.getOrNull(idx + 2)
            val nAgoNum = tok.toIntOrNull() ?: HINDI_SMALL_NUMBERS[tok]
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
                    val prevNeg = lowerTokens.getOrNull(idx - 1) in NEGATION_PREFIX_WORDS ||
                        lowerTokens.getOrNull(idx - 1) == "no"
                    if (prevNeg) {
                        if ("no_screenshots" !in droppedFilterKeys) {
                            explicitlyExcludesScreenshots = true
                        }
                        consumedIndices.add(idx)
                        consumedIndices.add(idx - 1)
                    } else if ("screenshots" !in droppedFilterKeys) {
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
                nAgoNum != null && nAgoNum in 1..20 &&
                    nextTok in setOf("year", "years", "saal", "sal") &&
                    next2Tok in setOf("ago", "pehle", "pahle", "back") -> {
                    if ("year" !in droppedFilterKeys && yearFilter == null) {
                        yearFilter = refCal.get(Calendar.YEAR) - nAgoNum
                    }
                    consumedIndices.add(idx)
                    consumedIndices.add(idx + 1)
                    consumedIndices.add(idx + 2)
                }
                (tok == "last" && nextTok == "year") || ((tok == "pichle" || tok == "pichhle" || tok == "पिछले") && (nextTok == "saal" || nextTok == "sal" || nextTok == "साल")) -> {
                    if ("year" !in droppedFilterKeys && yearFilter == null) {
                        yearFilter = refCal.get(Calendar.YEAR) - 1
                    }
                    consumedIndices.add(idx)
                    consumedIndices.add(idx + 1)
                }
                ((tok == "this" && nextTok == "year") || ((tok == "is" || tok == "iss" || tok == "इस") && (nextTok == "saal" || nextTok == "sal" || nextTok == "साल"))) -> {
                    if ("year" !in droppedFilterKeys && yearFilter == null) {
                        yearFilter = refCal.get(Calendar.YEAR)
                    }
                    consumedIndices.add(idx)
                    consumedIndices.add(idx + 1)
                }
                (tok == "last" && nextTok == "month") || ((tok == "pichle" || tok == "pichhle" || tok == "पिछले") && (nextTok == "mahine" || nextTok == "mahina" || nextTok == "महीने")) -> {
                    val cal = (refCal.clone() as Calendar).apply { add(Calendar.MONTH, -1) }
                    if ("year" !in droppedFilterKeys && yearFilter == null) yearFilter = cal.get(Calendar.YEAR)
                    if ("month" !in droppedFilterKeys && monthFilter == null) monthFilter = cal.get(Calendar.MONTH) + 1
                    consumedIndices.add(idx)
                    consumedIndices.add(idx + 1)
                }
                ((tok == "this" && nextTok == "month") || ((tok == "is" || tok == "iss" || tok == "इस") && (nextTok == "mahine" || nextTok == "mahina" || nextTok == "महीने"))) -> {
                    if ("year" !in droppedFilterKeys && yearFilter == null) yearFilter = refCal.get(Calendar.YEAR)
                    if ("month" !in droppedFilterKeys && monthFilter == null) monthFilter = refCal.get(Calendar.MONTH) + 1
                    consumedIndices.add(idx)
                    consumedIndices.add(idx + 1)
                }
                tok in setOf("last", "pichli", "pichle", "pichhle", "पिछली", "पिछले") && nextTok in setOf("night", "raat", "रात") -> {
                    val cal = (refCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
                    if ("day_date" !in droppedFilterKeys && dayDateFilter == null) {
                        dayDateFilter = formatCalendarYmd(cal)
                        dayDateLabel = "Yesterday"
                    }
                    consumedIndices.add(idx)
                }
                tok in setOf("last", "pichli", "pichle", "pichhle", "पिछली", "पिछले") && nextTok != null -> {
                    if ("year" !in droppedFilterKeys && softYearBoost == null) {
                        softYearBoost = refCal.get(Calendar.YEAR) - 1
                    }
                    consumedIndices.add(idx)
                }
                tok == "today" || tok == "aaj" || tok == "आज" -> {
                    if ("day_date" !in droppedFilterKeys && dayDateFilter == null) {
                        dayDateFilter = formatCalendarYmd(refCal)
                        dayDateLabel = "Today"
                    }
                    consumedIndices.add(idx)
                }
                tok == "yesterday" || tok == "kal" || tok == "कल" -> {
                    val cal = (refCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
                    if ("day_date" !in droppedFilterKeys && dayDateFilter == null) {
                        dayDateFilter = formatCalendarYmd(cal)
                        dayDateLabel = "Yesterday"
                    }
                    consumedIndices.add(idx)
                }
            }
        }
        val mediaTypeHint: String? = when {
            sawVideoHint && sawPhotoHint -> null
            sawVideoHint -> "video"
            sawPhotoHint -> "image"
            else -> null
        }

        // 4b. Soft season hint (e.g., "winter", "thand", "sardi", "summer", "monsoon") — NEVER consumed from semanticTerms
        var seasonHint: String? = null
        var seasonMonths: Set<Int> = emptySet()
        if ("season" !in droppedFilterKeys) {
            for (idx in tokens.indices) {
                if (idx in consumedIndices) continue
                val rule = RelationshipRules.SEASON_KEYWORDS[lowerTokens[idx]]
                if (rule != null) {
                    seasonHint = rule.label
                    seasonMonths = rule.months
                    break
                }
            }
        }

        // 5. Remaining semantic terms + extracted structured IDs + action expansion + non-silent suggestions
        val semanticTerms = mutableListOf<String>()
        val expandedHints = mutableListOf<String>()
        val suggestions = mutableListOf<QuerySuggestion>()
        val seenSuggestions = mutableSetOf<String>()

        for (sug in fuzzyPersonSuggestions) {
            if (seenSuggestions.add("${sug.originalToken}->${sug.suggestedText.lowercase()}")) {
                suggestions.add(sug)
            }
        }
        // Preserve full normalized identifiers cleanly as primary semantic terms
        for (idCode in extractedIdentifiers) {
            semanticTerms.add(idCode)
        }

        val placeCandidates = sortedPlaces.map { it to it.lowercase() }

        for (idx in tokens.indices) {
            if (idx in consumedIndices) continue
            val rawTok = tokens[idx]
            val lowerTok = lowerTokens[idx]
            if (lowerTok in RelationshipRules.STOP_WORDS ||
                lowerTok in RelationshipRules.SELF_PRONOUNS_WHEN_UNLINKED ||
                lowerTok.length < 2
            ) {
                continue
            }

            semanticTerms.add(rawTok)
            if (!isStrictExactMode || idx !in quotedTokenIndices) {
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
        }

        // Also check 2-word phonetic splits (e.g. voice mishearing "Cab here" -> "Kabir", "I owe diya" -> "Ayodhya")
        if (!isStrictExactMode) {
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
        }

        val distinctSemantic = semanticTerms.distinct()
        val semanticEmbQuery = buildSemanticEmbeddingQuery(
            semanticTerms = distinctSemantic,
            solarKeywords = solarKeywords.distinct(),
            placeFilter = placeFilter
        )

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
            semanticTerms = distinctSemantic,
            expandedActionHints = expandedHints.distinct(),
            suggestions = suggestions.take(3),
            solarKeywords = solarKeywords.distinct(),
            seasonHint = seasonHint,
            seasonMonths = seasonMonths,
            placeFilterKey = placeFilter?.let { "place:${it.lowercase()}" },
            excludedPersonSlots = excludedPersonSlots,
            dayDateFilter = dayDateFilter,
            dayDateLabel = dayDateLabel,
            explicitlyExcludesScreenshots = explicitlyExcludesScreenshots,
            softYearBoost = softYearBoost,
            semanticEmbeddingQuery = semanticEmbQuery,
            exactQuotedPhrases = exactQuotedPhrases,
            isStrictExactMode = isStrictExactMode,
            extractedIdentifiers = extractedIdentifiers
        )
    }

    fun applyRewrite(
        base: ParsedQuery,
        rewrite: QueryRewriteResult,
        people: List<PersonEntity>,
        knownPlaces: List<String>,
        droppedFilterKeys: Set<String> = emptySet()
    ): ParsedQuery {
        val activePeople = people.filter { !it.isIgnored && !it.deleted && it.mergedIntoUuid == null }
        val mergedSlots = base.personSlots.toMutableList()
        val existingSlotKeys = mergedSlots.map { it.filterKey }.toMutableSet()

        if ("person" !in droppedFilterKeys) {
            val rawTokensLower = tokenize(base.rawQuery).map { it.lowercase() }
            val hasEnglishSelfToken = rawTokensLower.indices.any { idx ->
                val t = rawTokensLower[idx]
                t == "i" || t == "myself" || (t in POSITIONAL_SELF_AMBIGUOUS_WORDS && (idx == 0 || rawTokensLower.getOrNull(idx - 1) in SELF_CONTEXT_PRECEDERS))
            }
            for (hint in rewrite.peopleHints.map { it.trim() }.filter { it.isNotBlank() }) {
                val hintLower = hint.lowercase()
                val matched = when {
                    hintLower == "self" || hintLower == "me" || hintLower == "i" || hintLower == "myself" -> {
                        if (hasEnglishSelfToken) activePeople.filter { it.isSelf } else emptyList()
                    }
                    else -> activePeople.filter { p ->
                        p.displayName?.equals(hint, ignoreCase = true) == true ||
                            p.relationship?.equals(hint, ignoreCase = true) == true ||
                            parseJsonStringList(p.aliasesJson).any { it.equals(hint, ignoreCase = true) }
                    }
                }
                if (matched.isNotEmpty()) {
                    val key = "person:${matched.map { it.id }.sorted().joinToString(",")}"
                    val label = matched.firstOrNull()?.displayName ?: hint.replaceFirstChar { it.uppercase() }
                    if (key !in droppedFilterKeys && "person:${label.lowercase()}" !in droppedFilterKeys && key !in existingSlotKeys) {
                        mergedSlots.add(
                            PersonSlot(
                                label = label,
                                matchedPersonIds = matched.map { it.id }.toSet(),
                                isAmbiguousGroup = matched.size > 1,
                                filterKey = key
                            )
                        )
                        existingSlotKeys.add(key)
                    }
                }
            }
        }

        var mergedPlace = base.placeFilter
        var mergedPlaceKey = base.placeFilterKey
        val placeHint = rewrite.placeHint?.trim()?.takeIf { it.isNotBlank() }
        if (mergedPlace == null && placeHint != null && "place" !in droppedFilterKeys) {
            val matchedPlace = knownPlaces.firstOrNull { p ->
                p.equals(placeHint, ignoreCase = true) ||
                    p.lowercase().contains(placeHint.lowercase())
            }
            if (matchedPlace != null) {
                val k = "place:${matchedPlace.lowercase()}"
                if (k !in droppedFilterKeys) {
                    mergedPlace = matchedPlace
                    mergedPlaceKey = k
                }
            }
        }

        var mergedSeason = base.seasonHint
        var mergedSeasonMonths = base.seasonMonths
        var mergedYear = base.yearFilter
        var mergedMonth = base.monthFilter
        val timeHint = rewrite.timeHint?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        if (timeHint != null) {
            val timeTokens = tokenize(timeHint).map { it.lowercase() }.toSet()
            Regex("""\b((?:19|20)\d{2})\b""").find(timeHint)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { yr ->
                if (mergedYear == null && "year" !in droppedFilterKeys) mergedYear = yr
            }
            for ((mName, mNum) in RelationshipRules.MONTHS) {
                if (mName in timeTokens && mergedMonth == null && "month" !in droppedFilterKeys) {
                    mergedMonth = mNum
                    break
                }
            }
            if (mergedSeason == null && "season" !in droppedFilterKeys) {
                for ((sKey, sRule) in RelationshipRules.SEASON_KEYWORDS) {
                    val keyParts = sKey.split(' ')
                    val matched = if (keyParts.size == 1) {
                        sKey in timeTokens
                    } else {
                        Regex("""\b${Regex.escape(sKey)}\b""").containsMatchIn(timeHint)
                    }
                    if (matched) {
                        mergedSeason = sRule.label
                        mergedSeasonMonths = sRule.months
                        break
                    }
                }
            }
        }

        val visualTokens = rewrite.visualQuery
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { tokenize(it) }
            ?.map { it.lowercase() }
            ?.filter {
                it.length >= 2 &&
                    it !in RelationshipRules.STOP_WORDS &&
                    it !in RelationshipRules.PHOTO_KEYWORDS &&
                    it !in RelationshipRules.VIDEO_KEYWORDS &&
                    it !in RelationshipRules.SCREENSHOT_KEYWORDS
            }
            .orEmpty()
        val extraActions = visualTokens.flatMap { RelationshipRules.ACTION_SYNONYMS[it].orEmpty() }
        val mergedSemantic = (base.semanticTerms + visualTokens).distinct()
        val mergedExpanded = (base.expandedActionHints + extraActions).distinct()
        val mergedVisualString = mergedSemantic.takeIf { it.isNotEmpty() }?.joinToString(" ")
        val mergedEmbQuery = buildSemanticEmbeddingQuery(
            semanticTerms = mergedSemantic,
            solarKeywords = base.solarKeywords,
            placeFilter = mergedPlace
        ) ?: mergedVisualString

        return base.copy(
            personSlots = mergedSlots,
            placeFilter = mergedPlace,
            placeFilterKey = mergedPlaceKey,
            yearFilter = mergedYear,
            monthFilter = mergedMonth,
            seasonHint = mergedSeason,
            seasonMonths = mergedSeasonMonths,
            semanticTerms = mergedSemantic,
            expandedActionHints = mergedExpanded,
            rewrittenVisualQuery = mergedVisualString,
            semanticEmbeddingQuery = mergedEmbQuery
        )
    }

    private fun buildSemanticEmbeddingQuery(
        semanticTerms: List<String>,
        solarKeywords: List<String>,
        placeFilter: String?
    ): String? {
        if (semanticTerms.isEmpty()) return null
        val out = LinkedHashSet<String>()
        for (term in semanticTerms) {
            val lower = term.lowercase(Locale.US)
            val bridged = RelationshipRules.SEMANTIC_BRIDGE[lower]
            if (bridged != null) {
                for (b in bridged) out.add(b)
            } else {
                out.add(lower)
            }
        }
        for (sk in solarKeywords) {
            val lower = sk.lowercase(Locale.US)
            if (lower in setOf("sunset", "sunrise", "golden hour", "golden")) {
                out.add(lower)
            }
        }
        if (!placeFilter.isNullOrBlank()) {
            out.add(placeFilter)
        }
        return out.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun isReservedKeywordOrStopWord(tok: String): Boolean {
        return tok in RelationshipRules.STOP_WORDS ||
            tok in RelationshipRules.SELF_PRONOUNS_WHEN_UNLINKED ||
            tok in RelationshipRules.ACTION_SYNONYMS ||
            tok in RelationshipRules.SEASON_KEYWORDS ||
            tok in RelationshipRules.SOLAR_KEYWORDS ||
            tok in RelationshipRules.MONTHS ||
            tok in RelationshipRules.VIDEO_KEYWORDS ||
            tok in RelationshipRules.PHOTO_KEYWORDS ||
            tok in RelationshipRules.SCREENSHOT_KEYWORDS ||
            tok in NEGATION_PREFIX_WORDS ||
            tok in RELATIVE_TIME_WORDS
    }

    private fun parseReferenceCalendar(ymd: String?): Calendar {
        val cal = Calendar.getInstance()
        if (!ymd.isNullOrBlank()) {
            val parts = ymd.split("-")
            val y = parts.getOrNull(0)?.toIntOrNull()
            val m = parts.getOrNull(1)?.toIntOrNull()
            val d = parts.getOrNull(2)?.toIntOrNull()
            if (y != null && m != null && d != null) {
                cal.set(y, (m - 1).coerceIn(0, 11), d.coerceIn(1, 31), 12, 0, 0)
            }
        }
        return cal
    }

    private fun formatCalendarYmd(cal: Calendar): String = "%04d-%02d-%02d".format(
        Locale.US,
        cal.get(Calendar.YEAR),
        cal.get(Calendar.MONTH) + 1,
        cal.get(Calendar.DAY_OF_MONTH)
    )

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
        private val QUOTED_PHRASE_RE = Regex(""""([^"]{2,80})"""")

        private val POSITIONAL_SELF_AMBIGUOUS_WORDS = setOf("me", "mai", "main")

        private val SELF_CONTEXT_PRECEDERS = setOf(
            "with", "and", "aur", "और", "or", "of", "for", "by", "to", "from", "near", "beside",
            "only", "just", "sirf", "featuring", "showing", "about", "like", "plus", "not", "without", "behind", "around"
        )

        private val NEGATION_PREFIX_WORDS = setOf(
            "without", "except", "excluding", "minus", "not"
        )

        private val RELATIVE_TIME_WORDS = setOf(
            "last", "this", "year", "years", "month", "months", "today", "yesterday",
            "aaj", "kal", "आज", "कल", "pichle", "pichhle", "pichli", "पिछले", "पिछली",
            "iss", "इस", "saal", "sal", "साल", "mahine", "mahina", "महीने", "ago", "pehle", "pahle"
        )

        private val HINDI_SMALL_NUMBERS = mapOf(
            "ek" to 1, "one" to 1, "एक" to 1,
            "do" to 2, "two" to 2, "दो" to 2,
            "teen" to 3, "three" to 3, "तीन" to 3,
            "chaar" to 4, "char" to 4, "four" to 4, "चार" to 4,
            "paanch" to 5, "panch" to 5, "five" to 5, "पांच" to 5
        )

        /**
         * Indian phonetic canonical key for name matching (handles vowel doubling and aspirated
         * consonant variants like Bhaarat/Bharat, Sweta/Shweta, Abishek/Abhishek, Puja/Pooja,
         * Dipak/Deepak, Kabita/Kavita, Prasant/Prashant, Sorabh/Saurabh).
         */
        fun indianPhoneticKey(raw: String): String {
            val s = raw.lowercase(Locale.US)
                .replace("sh", "s")
                .replace("bh", "b")
                .replace("ph", "f")
                .replace("kh", "k")
                .replace("gh", "g")
                .replace("dh", "d")
                .replace("th", "t")
                .replace("jh", "j")
                .replace("ch", "c")
                .replace("aa", "a")
                .replace("ee", "i")
                .replace("oo", "u")
                .replace("au", "o")
                .replace("ou", "o")
                .replace("v", "w")
                .replace("k", "c")
                .replace("z", "s")
            val sb = StringBuilder(s.length)
            var prev = '\u0000'
            for (ch in s) {
                if (ch != prev) {
                    sb.append(ch)
                    prev = ch
                }
            }
            return sb.toString()
        }

        internal fun isFuzzyPersonTokenMatch(queryTok: String, candidateTok: String): Boolean {
            if (queryTok == candidateTok) return true
            if (queryTok.length < 3 || candidateTok.length < 3) return false
            val ftsScore = FtsFuzzyAlgorithms.scorePersonTokenMatch(
                queryRaw = queryTok,
                candidateRaw = candidateTok,
                strictExact = false
            )
            if (ftsScore.tier != FtsFuzzyAlgorithms.MatchTier.NONE) return true
            val lenDiff = kotlin.math.abs(queryTok.length - candidateTok.length)
            if (lenDiff <= 1 && levenshtein(queryTok, candidateTok) <= 1) return true
            if (queryTok.length >= 4 && candidateTok.length >= 4 && lenDiff <= 2) {
                val dist = levenshtein(queryTok, candidateTok)
                if (dist <= 2 && indianPhoneticKey(queryTok) == indianPhoneticKey(candidateTok)) {
                    return true
                }
            }
            return false
        }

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

        private val SELF_CONTRACTION_RE = Regex(
            """\b(?:i'm|i've|i'll|i'd|i’m|i’ve|i’ll|i’d)\b""",
            RegexOption.IGNORE_CASE
        )
        private val CONTRACTION_DROP_RE = Regex(
            """\b(?:don't|didn't|doesn't|isn't|aren't|wasn't|weren't|won't|wouldn't|can't|couldn't|shouldn't|let's|that's|what's|who's|he's|she's|it's|we're|they're|you're|don’t|didn’t|doesn’t|isn’t|aren’t|wasn’t|weren’t|won’t|wouldn’t|can’t|couldn’t|shouldn’t|let’s|that’s|what’s|who’s|he’s|she’s|it’s|we’re|they’re|you’re)\b""",
            RegexOption.IGNORE_CASE
        )
        private val POSSESSIVE_SUFFIX_RE = Regex("""['’]s\b""", RegexOption.IGNORE_CASE)
        private val ELONGATED_LETTERS_RE = Regex("""([A-Za-z])\1{2,}""")

        fun normalizeTokenText(token: String): String =
            ELONGATED_LETTERS_RE.replace(token, "$1")

        fun tokenize(input: String): List<String> {
            val cleaned = POSSESSIVE_SUFFIX_RE.replace(
                CONTRACTION_DROP_RE.replace(SELF_CONTRACTION_RE.replace(input, " i "), " "),
                ""
            )
            return cleaned.split(Regex("""[^\p{L}\p{M}\p{Nd}]+"""))
                .map { normalizeTokenText(it.trim()) }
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

        /**
         * Optimal String Alignment (Damerau-Levenshtein) edit distance so adjacent character
         * transpositions (e.g. "bakcground" <-> "background", "chikcen" <-> "chicken") count as 1 edit.
         */
        fun levenshtein(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prevPrev = IntArray(b.length + 1)
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    var best = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                    if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                        best = min(best, prevPrev[j - 2] + 1)
                    }
                    curr[j] = best
                }
                val tmp = prevPrev
                prevPrev = prev
                prev = curr
                curr = tmp
            }
            return prev[b.length]
        }
        fun parseStrictRewriteJson(rawJson: String): QueryRewriteResult? {
            if (rawJson.isBlank()) return null
            val start = rawJson.indexOf('{')
            val end = rawJson.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return try {
                val obj = JSONObject(rawJson.substring(start, end + 1))
                fun strList(key: String): List<String> {
                    val arr = obj.optJSONArray(key) ?: return emptyList()
                    return (0 until arr.length()).mapNotNull { i ->
                        arr.optString(i)?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                    }
                }
                fun optNullableStr(key: String): String? {
                    if (obj.isNull(key)) return null
                    return obj.optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                }
                QueryRewriteResult(
                    peopleHints = strList("people_hints"),
                    timeHint = optNullableStr("time_hint"),
                    placeHint = optNullableStr("place_hint"),
                    visualQuery = optNullableStr("visual_query"),
                    exactCodes = strList("exact_codes")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
