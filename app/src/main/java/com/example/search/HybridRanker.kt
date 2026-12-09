package com.example.search

import android.os.SystemClock
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.CandidateMediaRow
import com.example.data.db.EmbeddingCacheFingerprint
import com.example.data.db.FaceEntity
import com.example.data.db.FtsHit
import com.example.data.db.FuzzyFtsHit
import com.example.data.db.PersonEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoMomentEntity
import com.example.domain.RelationshipRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min
import kotlin.math.sqrt

data class SearchMatchCard(
    val timelineItem: TimelineMediaItem,
    val score: Double,
    val isExactMatch: Boolean,
    val whyLine: String,
    val matchedTimestampSec: Double? = null,
    val matchedMomentType: String? = null,
    val matchedMomentSnippet: String? = null,
    val technicalDebugSummary: String = ""
)

data class SearchResponse(
    val parsed: ParsedQuery,
    val exactResults: List<SearchMatchCard>,
    val relatedResults: List<SearchMatchCard>,
    val pendingPcCount: Int,
    val elapsedMs: Long,
    val usedFastMetadataPath: Boolean = false,
    val usedVectorRanking: Boolean = false,
    val candidatePoolSize: Int = 0,
    val usedSmartRewrite: Boolean = false,
    val usedRrfFusion: Boolean = true
) {
    val allResults: List<SearchMatchCard>
        get() = exactResults + relatedResults
}

/**
 * High-speed 5,000–20,000-item offline hybrid search engine designed for the PC-only AI Gallery.
 *
 * Key architectural guarantees:
 * 1. Two-speed execution: instant FTS + EmbeddingGemma 2 / SQL fast path while typing, plus optional
 *    on-device [QueryRewriter] JSON expansion on submitted natural-language queries (4+ words).
 * 2. Hard gates apply strictly to access/screenshots, pure metadata queries, and explicit IDs.
 * 3. Descriptive queries fuse 4 lanes (People, EXIF/Geo/Season Metadata, Lexical FTS/Typos, and
 *    EmbeddingGemma 2 Semantic max(img, caption)) using Reciprocal Rank Fusion (RRF), keeping
 *    exact metadata hits in [SearchResponse.exactResults] while soft off-filter matches degrade
 *    gracefully into [SearchResponse.relatedResults] instead of returning 0 results.
 * 4. Shortlist-only hydration loads full Room entities ONLY for the top shortlisted candidates.
 */
class HybridRanker(
    private val repository: GalleryRepository,
    private val embeddingEngine: EmbeddingGemmaEngine? = null,
    private val queryParser: QueryParser = QueryParser(),
    private val queryVectorProvider: (suspend (String) -> FloatArray?)? = null,
    private val queryRewriter: QueryRewriter? = null
) {

    private data class SearchCacheKey(
        val normalizedQuery: String,
        val includeScreenshots: Boolean,
        val droppedFilters: Set<String>,
        val libraryRevision: Long,
        val allowSmartRewrite: Boolean
    )

    private val queryVectorCache = object : LinkedHashMap<String, FloatArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean = size > 32
    }

    private val resultCache = object : LinkedHashMap<SearchCacheKey, SearchResponse>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SearchCacheKey, SearchResponse>?): Boolean = size > 24
    }

    private val vectorCacheMutex = Mutex()
    @Volatile
    private var packedVectorCache: PackedVectorCache? = null

    fun clearCaches() {
        synchronized(queryVectorCache) { queryVectorCache.clear() }
        synchronized(resultCache) { resultCache.clear() }
        packedVectorCache = null
    }

    internal fun cachedVectorCount(): Int =
        packedVectorCache?.let { it.packedCount + it.nonStandardRows.size } ?: 0

    private fun getCachedResponse(key: SearchCacheKey): SearchResponse? =
        synchronized(resultCache) { resultCache[key] }

    private fun putCachedResponse(key: SearchCacheKey, response: SearchResponse) {
        synchronized(resultCache) { resultCache[key] = response }
    }

    private fun getCachedQueryVector(key: String): FloatArray? =
        synchronized(queryVectorCache) { queryVectorCache[key] }

    private fun putCachedQueryVector(key: String, vector: FloatArray) {
        synchronized(queryVectorCache) { queryVectorCache[key] = vector }
    }

    suspend fun search(
        rawQuery: String,
        includeScreenshots: Boolean = false,
        droppedFilterKeys: Set<String> = emptySet(),
        maxResults: Int = DEFAULT_MAX_RESULTS,
        allowSmartRewrite: Boolean = false
    ): SearchResponse = withContext(Dispatchers.IO) {
        val startMs = SystemClock.elapsedRealtime()
        val trimmed = rawQuery.trim()
        val revision = repository.libraryRevision.value
        val cacheKey = SearchCacheKey(
            normalizedQuery = trimmed.lowercase(Locale.US),
            includeScreenshots = includeScreenshots,
            droppedFilters = droppedFilterKeys,
            libraryRevision = revision,
            allowSmartRewrite = allowSmartRewrite
        )

        if (trimmed.isNotEmpty()) {
            getCachedResponse(cacheKey)?.let { cached ->
                return@withContext cached
            }
        }

        val people = repository.dao.getAllPeople()
        val places = repository.dao.getDistinctPlaces()
        val pendingPcCount = repository.dao.countPendingPcItems()
        var parsed = queryParser.parse(trimmed, people, places, droppedFilterKeys)

        if (trimmed.isEmpty()) {
            val emptyResp = SearchResponse(
                parsed = parsed,
                exactResults = emptyList(),
                relatedResults = emptyList(),
                pendingPcCount = pendingPcCount,
                elapsedMs = SystemClock.elapsedRealtime() - startMs
            )
            return@withContext emptyResp
        }

        coroutineContext.ensureActive()

        val initialTokens = QueryParser.tokenize(trimmed)
        var usedSmartRewrite = false
        var rewriteExactCodes: List<String> = emptyList()
        if (allowSmartRewrite &&
            queryRewriter != null &&
            initialTokens.size >= 4 &&
            !parsed.isPureMetadataQuery &&
            !IdentifierQueryClassifier.analyze(trimmed).isPureIdentifierQuery
        ) {
            val rewritten = withTimeoutOrNull(SMART_REWRITE_TIMEOUT_MS) {
                try {
                    queryRewriter.rewrite(trimmed)
                } catch (_: Exception) {
                    null
                }
            }
            if (rewritten != null) {
                parsed = queryParser.applyRewrite(parsed, rewritten, people, places, droppedFilterKeys)
                val normalizedRaw = IdentifierQueryClassifier.normalizeCode(trimmed)
                rewriteExactCodes = rewritten.exactCodes
                    .map { IdentifierQueryClassifier.normalizeCode(it) }
                    .filter { code ->
                        code.length >= 5 &&
                            normalizedRaw.contains(code) &&
                            IdentifierQueryClassifier.analyze(code).identifierTokens.isNotEmpty()
                    }
                usedSmartRewrite = true
            }
        }

        // 1. Structured SQL candidate retrieval
        val onlyScreenshotsInt = if (parsed.explicitlyRequestsScreenshots && !parsed.explicitlyExcludesScreenshots) 1 else 0
        val includeScreenshotsInt = if (!parsed.explicitlyExcludesScreenshots && (includeScreenshots || parsed.explicitlyRequestsScreenshots)) 1 else 0
        val monthPattern = parsed.monthFilter?.let { "%02d".format(Locale.US, it) }

        val sqlCandidates = repository.dao.queryStructuredCandidates(
            mediaType = parsed.mediaTypeHint,
            onlyScreenshots = onlyScreenshotsInt,
            includeScreenshots = includeScreenshotsInt,
            yearPrefix = parsed.yearFilter?.toString(),
            monthPattern = monthPattern,
            placeLower = parsed.placeFilter?.lowercase(Locale.US)
        )

        val solarTextHints = parsed.solarKeywords.map { it.lowercase(Locale.US) }
        fun matchesSolarRow(row: CandidateMediaRow): Boolean {
            if (parsed.solarPhases.isEmpty()) return true
            if (row.solarPhase in parsed.solarPhases) return true
            if (solarTextHints.isEmpty()) return false
            val txt = "${row.sceneDescription} ${row.visualLabels} ${row.moodTags} ${row.ocrText}".lowercase(Locale.US)
            return solarTextHints.any { kw -> txt.contains(kw) }
        }

        fun localCaptureDateYmd(row: CandidateMediaRow): String? {
            val utc = row.capturedAtUtc?.takeIf { it.isNotBlank() }
            if (utc != null) {
                val epochMs = com.example.data.BackupRestoreManager.parseUtcIsoToEpochMillis(utc)
                if (epochMs != null) {
                    val cal = java.util.Calendar.getInstance()
                    cal.timeInMillis = epochMs
                    return "%04d-%02d-%02d".format(
                        Locale.US,
                        cal.get(java.util.Calendar.YEAR),
                        cal.get(java.util.Calendar.MONTH) + 1,
                        cal.get(java.util.Calendar.DAY_OF_MONTH)
                    )
                }
                if (utc.length >= 10) return utc.take(10)
            }
            return row.captureDateOnly?.takeIf { it.length >= 10 }?.take(10)
        }

        fun matchesDayDateRow(row: CandidateMediaRow): Boolean {
            val targetDay = parsed.dayDateFilter ?: return true
            if (row.captureTimeSource in setOf("album_year", "album_year_approx")) return false
            return localCaptureDateYmd(row) == targetDay
        }

        val strictSqlCandidates = if (parsed.solarPhases.isNotEmpty() || parsed.dayDateFilter != null) {
            sqlCandidates.filter { matchesSolarRow(it) && matchesDayDateRow(it) }
        } else sqlCandidates

        val strictSqlIds = strictSqlCandidates.mapTo(HashSet(strictSqlCandidates.size)) { it.id }
        val sqlCandidateMap = LinkedHashMap<Long, CandidateMediaRow>(strictSqlCandidates.size)
        for (row in strictSqlCandidates) {
            sqlCandidateMap[row.id] = row
        }

        // 2. Person-slot membership lookup (supports strict intersection + soft/partial fallback)
        val mediaIdToMatchedSlotCount = mutableMapOf<Long, Int>()
        val mediaIdToMatchedExactSlotCount = mutableMapOf<Long, Int>()
        var exactCandidateMap: Map<Long, CandidateMediaRow> = sqlCandidateMap
        var partialPersonMap: Map<Long, CandidateMediaRow> = emptyMap()
        var strictPersonIds: Set<Long>? = null
        if (parsed.personSlots.isNotEmpty()) {
            var intersectedIds: Set<Long>? = null
            val unionIds = mutableSetOf<Long>()
            for (slot in parsed.personSlots) {
                val idsForSlot = repository.dao.getMediaIdsForAnyPerson(slot.matchedPersonIds.toList()).toSet()
                unionIds.addAll(idsForSlot)
                for (id in idsForSlot) {
                    mediaIdToMatchedSlotCount[id] = (mediaIdToMatchedSlotCount[id] ?: 0) + 1
                    if (!slot.isFuzzyMatch) {
                        mediaIdToMatchedExactSlotCount[id] = (mediaIdToMatchedExactSlotCount[id] ?: 0) + 1
                    }
                }
                intersectedIds = if (intersectedIds == null) idsForSlot else (intersectedIds intersect idsForSlot)
            }
            val strictIds = intersectedIds.orEmpty()
            strictPersonIds = strictIds
            exactCandidateMap = sqlCandidateMap.filterKeys { it in strictIds }
            val partialIds = unionIds - strictIds
            if (partialIds.isNotEmpty() && sqlCandidateMap.isNotEmpty()) {
                partialPersonMap = sqlCandidateMap.filterKeys { it in partialIds }
            }
        }

        val excludedPersonMediaIds: Set<Long> = if (parsed.excludedPersonSlots.isNotEmpty()) {
            val excluded = HashSet<Long>()
            for (slot in parsed.excludedPersonSlots) {
                excluded.addAll(repository.dao.getMediaIdsForAnyPerson(slot.matchedPersonIds.toList()))
            }
            exactCandidateMap = exactCandidateMap.filterKeys { it !in excluded }
            if (partialPersonMap.isNotEmpty()) {
                partialPersonMap = partialPersonMap.filterKeys { it !in excluded }
            }
            excluded
        } else emptySet()

        coroutineContext.ensureActive()

        // 3. Pure metadata fast path (skips embedding model, vector scans, and broad lexical scans!)
        if (parsed.isPureMetadataQuery) {
            val topExactIds = exactCandidateMap.keys.take(maxResults)
            val topRelatedScored = mutableListOf<ScoredCandidate>()
            val seenFastIds = HashSet<Long>(topExactIds)
            if (topExactIds.size < maxResults && partialPersonMap.isNotEmpty()) {
                partialPersonMap.keys.take((maxResults - topExactIds.size).coerceAtMost(24)).forEachIndexed { idx, id ->
                    if (seenFastIds.add(id)) {
                        topRelatedScored.add(
                            ScoredCandidate(
                                mediaId = id,
                                score = 5.0 - idx * 0.001,
                                isExact = false,
                                vectorSim = 0f,
                                ftsMatchedTerms = 0,
                                totalPrimaryTerms = 0,
                                bestMomentId = null,
                                matchedTranscript = false,
                                matchedOcr = false,
                                matchedNote = false,
                                matchedScene = false,
                                matchedScreenshot = false
                            )
                        )
                    }
                }
            }

            // Also surface non-face OCR / document / note mentions of the searched person(s)
            // via SQLite FTS5 `media_fuzzy_fts` without leaving the fast metadata path.
            if (parsed.personSlots.isNotEmpty() && sqlCandidateMap.isNotEmpty()) {
                val slotNameTokens = parsed.personSlots
                    .flatMap { slot -> slot.label.split(TOKEN_SPLIT_RE) }
                    .map { it.trim().lowercase(Locale.US) }
                    .filter { it.length >= 2 }
                    .distinct()
                if (slotNameTokens.isNotEmpty()) {
                    val personDocHits = repository.ftsManager.searchFuzzyPersonNames(
                        rawNameTerms = slotNameTokens,
                        strictExact = parsed.isStrictExactMode,
                        limit = 24,
                        candidateIds = sqlCandidateMap.keys
                    )
                    for (hit in personDocHits) {
                        if (hit.mediaId in excludedPersonMediaIds) continue
                        if (!seenFastIds.add(hit.mediaId)) continue
                        val tierBonus = when (hit.tier) {
                            FtsFuzzyAlgorithms.MatchTier.EXACT -> 2.0
                            FtsFuzzyAlgorithms.MatchTier.PHONETIC_OR_OCR_NEAR -> 1.2
                            FtsFuzzyAlgorithms.MatchTier.FUZZY_EDIT -> 0.6
                            FtsFuzzyAlgorithms.MatchTier.NONE -> 0.0
                        }
                        topRelatedScored.add(
                            ScoredCandidate(
                                mediaId = hit.mediaId,
                                score = 4.0 + tierBonus + hit.similarity,
                                isExact = false,
                                vectorSim = 0f,
                                ftsMatchedTerms = 1,
                                totalPrimaryTerms = 1,
                                bestMomentId = hit.momentId,
                                matchedTranscript = false,
                                matchedOcr = true,
                                matchedNote = false,
                                matchedScene = false,
                                matchedScreenshot = false
                            )
                        )
                    }
                }
            }

            val elapsed = SystemClock.elapsedRealtime() - startMs
            val response = hydrateAndAssemble(
                parsed = parsed,
                people = people,
                exactScored = topExactIds.mapIndexed { idx, id ->
                    ScoredCandidate(
                        mediaId = id,
                        score = 10.0 - idx * 0.001,
                        isExact = true,
                        vectorSim = 0f,
                        ftsMatchedTerms = 0,
                        totalPrimaryTerms = 0,
                        bestMomentId = null,
                        matchedTranscript = false,
                        matchedOcr = false,
                        matchedNote = false,
                        matchedScene = false,
                        matchedScreenshot = parsed.explicitlyRequestsScreenshots && (exactCandidateMap[id]?.isScreenshot == true)
                    )
                },
                relatedScored = topRelatedScored.sortedByDescending { it.score },
                pendingPcCount = pendingPcCount,
                elapsedMs = elapsed,
                usedFastMetadataPath = true,
                usedVectorRanking = false,
                candidatePoolSize = exactCandidateMap.size,
                usedSmartRewrite = usedSmartRewrite,
                usedRrfFusion = false
            )
            putCachedResponse(cacheKey, response)
            return@withContext response
        }

        // 4. Lexical FTS5/FTS4 + Identifier classification + Soft visible pool for RRF
        val primaryTerms = parsed.semanticTerms
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.length >= 2 }
            .distinct()
        val idAnalysis = IdentifierQueryClassifier.analyze(trimmed).let { baseId ->
            val mergedCodes = (baseId.identifierTokens + parsed.extractedIdentifiers + rewriteExactCodes.map { IdentifierQueryClassifier.normalizeCode(it) })
                .filter { it.isNotBlank() }
                .distinct()
            if (mergedCodes == baseId.identifierTokens) baseId
            else baseId.copy(identifierTokens = mergedCodes)
        }
        val allowVisualVectorFallback = !idAnalysis.isPureIdentifierQuery && !parsed.isStrictExactMode
        val primaryStems = primaryTerms.associateWith { stemSearchTerm(it) }
        val ftsTerms = (parsed.semanticTerms + primaryStems.values + parsed.expandedActionHints)
            .filter { it.length >= 2 }
            .distinct()

        // Hard gates apply ONLY to explicit IDs & access/screenshot visibility; structured metadata
        // acts as an Exact/Soft tier inside descriptive search so off-season/off-place/off-solar
        // queries degrade gracefully instead of returning 0 results.
        val useSoftGlobalDescriptivePool = parsed.hasStructuredFilters &&
            primaryTerms.isNotEmpty() &&
            idAnalysis.identifierTokens.isEmpty()

        val searchCandidateMap: Map<Long, CandidateMediaRow> = if (useSoftGlobalDescriptivePool) {
            val allVisible = repository.dao.queryStructuredCandidates(
                mediaType = null,
                onlyScreenshots = onlyScreenshotsInt,
                includeScreenshots = includeScreenshotsInt,
                yearPrefix = null,
                monthPattern = null,
                placeLower = null
            )
            LinkedHashMap<Long, CandidateMediaRow>(allVisible.size).apply {
                for (row in allVisible) put(row.id, row)
            }
        } else {
            exactCandidateMap
        }

        val scopeCandidateIds = if (parsed.hasStructuredFilters && !useSoftGlobalDescriptivePool) {
            exactCandidateMap.keys
        } else null

        val ftsHitsByMedia = LinkedHashMap<Long, FtsHit>()
        if (ftsTerms.isNotEmpty() && searchCandidateMap.isNotEmpty()) {
            val rawHits = repository.ftsManager.search(
                rawTerms = ftsTerms,
                limit = 400,
                candidateIds = scopeCandidateIds
            )
            for (hit in rawHits) {
                if (hit.mediaId !in searchCandidateMap) continue
                val existing = ftsHitsByMedia[hit.mediaId]
                if (existing == null || hit.bm25Score < existing.bm25Score) {
                    ftsHitsByMedia[hit.mediaId] = hit
                }
            }

            // Zero-LLM O(log N) prefix typo recovery for 5k-20k libraries: when exact/stem FTS returns
            // very few hits on >=4-char terms (e.g. "caek", "chikcen", "birtday"), pull prefix buckets
            // via FTS B-tree and let Kotlin Damerau-Levenshtein verify cleanly.
            if (ftsHitsByMedia.size < 5 && idAnalysis.identifierTokens.isEmpty() && primaryTerms.any { it.length >= 4 }) {
                val typoPrefixProbes = primaryTerms
                    .filter { it.length >= 4 }
                    .flatMap { term ->
                        if (term.length >= 5) {
                            listOf(
                                term.take(3),
                                term.first().toString() + term.drop(2).take(2),
                                "${term[1]}${term[0]}${term[2]}"
                            )
                        } else {
                            listOf(
                                term.take(2),
                                "${term[1]}${term[0]}"
                            )
                        }
                    }
                    .map { it.trim() }
                    .filter { it.length >= 2 }
                    .distinct()
                if (typoPrefixProbes.isNotEmpty()) {
                    val typoBucketHits = repository.ftsManager.search(
                        rawTerms = typoPrefixProbes,
                        limit = 160,
                        candidateIds = scopeCandidateIds
                    )
                    for (hit in typoBucketHits) {
                        if (hit.mediaId !in searchCandidateMap) continue
                        val existing = ftsHitsByMedia[hit.mediaId]
                        if (existing == null || hit.bm25Score < existing.bm25Score) {
                            ftsHitsByMedia[hit.mediaId] = hit
                        }
                    }
                }
            }
        }

        // 4b. Dedicated SQLite FTS5/FTS4 fuzzy inverted-index lookup for ID numbers & person names
        val fuzzyIdHitsByMedia = LinkedHashMap<Long, FuzzyFtsHit>()
        if (idAnalysis.identifierTokens.isNotEmpty() && searchCandidateMap.isNotEmpty()) {
            val idHits = repository.ftsManager.searchFuzzyIdentifiers(
                rawCodes = idAnalysis.identifierTokens,
                strictExact = parsed.isStrictExactMode,
                limit = 250,
                candidateIds = scopeCandidateIds
            )
            for (hit in idHits) {
                if (hit.mediaId !in searchCandidateMap) continue
                val prev = fuzzyIdHitsByMedia[hit.mediaId]
                if (prev == null || hit.tier.ordinal < prev.tier.ordinal || (hit.tier == prev.tier && hit.similarity > prev.similarity)) {
                    fuzzyIdHitsByMedia[hit.mediaId] = hit
                }
            }
        }

        val fuzzyPersonHitsByMedia = LinkedHashMap<Long, FuzzyFtsHit>()
        if (idAnalysis.identifierTokens.isEmpty() && searchCandidateMap.isNotEmpty()) {
            val fuzzyNameTerms = primaryTerms
                .filter { it.length >= 3 && it.any { ch -> ch.isLetter() } }
                .take(8)
            if (fuzzyNameTerms.isNotEmpty()) {
                val personHits = repository.ftsManager.searchFuzzyPersonNames(
                    rawNameTerms = fuzzyNameTerms,
                    strictExact = parsed.isStrictExactMode,
                    limit = 200,
                    candidateIds = scopeCandidateIds
                )
                for (hit in personHits) {
                    if (hit.mediaId !in searchCandidateMap) continue
                    val prev = fuzzyPersonHitsByMedia[hit.mediaId]
                    if (prev == null || hit.tier.ordinal < prev.tier.ordinal || (hit.tier == prev.tier && hit.similarity > prev.similarity)) {
                        fuzzyPersonHitsByMedia[hit.mediaId] = hit
                    }
                }
            }
        }

        coroutineContext.ensureActive()

        // 5. Semantic vector scoring across EmbeddingGemma 2 image + video_frame + text vectors
        val vectorMatches = mutableMapOf<Long, VectorHit>()
        var usedVectorRanking = false
        if ((primaryTerms.isNotEmpty() || !parsed.semanticEmbeddingQuery.isNullOrBlank()) &&
            searchCandidateMap.isNotEmpty() &&
            allowVisualVectorFallback
        ) {
            val semanticQueryText = parsed.semanticEmbeddingQuery
                ?: parsed.rewrittenVisualQuery
                ?: primaryTerms.joinToString(" ")
            val queryVec = resolveQueryVector(semanticQueryText)
            if (queryVec != null && queryVec.isNotEmpty()) {
                usedVectorRanking = true
                scoreVectorsWithinCandidates(
                    queryVec = queryVec,
                    candidateIds = searchCandidateMap.keys,
                    hasStructuredFilters = parsed.hasStructuredFilters && !useSoftGlobalDescriptivePool,
                    outMap = vectorMatches
                )
            }
        }

        coroutineContext.ensureActive()

        // Adaptive noise floor for dense real-world EmbeddingGemma 2 isotropic spaces (where unrelated
        // photos sit around ~0.58-0.63 cosine while true semantic hits score >= ~0.69-0.76).
        val adaptiveVectorFloor: Float = run {
            if (vectorMatches.size < 20) {
                MIN_RELATED_VECTOR_SIM
            } else {
                val sortedSims = vectorMatches.values.map { it.similarity }.sorted()
                val medianSim = sortedSims[sortedSims.size / 2]
                if (medianSim >= 0.45f) maxOf(MIN_RELATED_VECTOR_SIM, medianSim + 0.07f)
                else MIN_RELATED_VECTOR_SIM
            }
        }

        // 6. Build bounded evaluation shortlist (never hydrating all 20,000 items!)
        val shortlistIds = LinkedHashSet<Long>()
        shortlistIds.addAll(exactCandidateMap.keys.take(120))
        shortlistIds.addAll(ftsHitsByMedia.keys)
        shortlistIds.addAll(fuzzyIdHitsByMedia.keys)
        shortlistIds.addAll(fuzzyPersonHitsByMedia.keys)
        if (idAnalysis.identifierTokens.isNotEmpty()) {
            for (row in searchCandidateMap.values) {
                val rawHay = "${row.ocrText} ${row.sceneDescription} ${row.visualLabels} ${row.placeName.orEmpty()} ${row.fileHash}"
                val hay = IdentifierQueryClassifier.normalizeCode(rawHay)
                val exactAll = idAnalysis.identifierTokens.all { hay.contains(it) }
                val nearAll = !exactAll && !parsed.isStrictExactMode &&
                    idAnalysis.identifierTokens.all { code ->
                        hay.contains(code) || IdentifierQueryClassifier.matchesOcrFuzzyCode(rawHay, code)
                    }
                if (exactAll || nearAll) {
                    shortlistIds.add(row.id)
                }
            }
        }
        vectorMatches.entries
            .sortedByDescending { it.value.similarity }
            .take(VECTOR_SHORTLIST_LIMIT)
            .forEach { shortlistIds.add(it.key) }

        if (searchCandidateMap.size <= 200) {
            shortlistIds.addAll(searchCandidateMap.keys)
        }

        val shortlistList = shortlistIds.take(EVALUATION_SHORTLIST_CAP)

        // Batch-load moments & memory notes ONLY for the shortlist
        val momentsByMedia = if (shortlistList.isNotEmpty()) {
            shortlistList.chunked(500).flatMap { repository.dao.getMomentsForMediaIds(it) }.groupBy { it.mediaId }
        } else emptyMap()

        val shortlistHashes = shortlistList.mapNotNull { searchCandidateMap[it]?.fileHash }.distinct()
        val notesByHash = if (shortlistHashes.isNotEmpty()) {
            shortlistHashes.chunked(500).flatMap { repository.dao.getMemoryNotesForHashes(it) }.associateBy { it.fileHash }
        } else emptyMap()

        // 7. Evaluate 4 signals per shortlisted candidate and prepare for 4-lane RRF
        data class CandidateEval(
            val mediaId: Long,
            val isExact: Boolean,
            val vecSim: Float,
            val matchedPrimaryCount: Int,
            val matchedSynonymCount: Int,
            val fuzzyMatchedTerms: Int,
            val bestMomentId: Long?,
            val matchedTranscript: Boolean,
            val matchedOcr: Boolean,
            val matchedNote: Boolean,
            val matchedScene: Boolean,
            val matchedScreenshot: Boolean,
            val matchedExactId: Boolean,
            val matchedNearId: Boolean,
            val peopleSignal: Double,
            val metadataSignal: Double,
            val lexicalSignal: Double,
            val ftsBm25Abs: Double
        )

        val evals = ArrayList<CandidateEval>(shortlistList.size)
        val expectedMonthSuffix = parsed.monthFilter?.let { "-%02d".format(Locale.US, it) }

        for (mediaId in shortlistList) {
            if (mediaId in excludedPersonMediaIds) continue
            val row = searchCandidateMap[mediaId] ?: continue
            val fts = ftsHitsByMedia[mediaId]
            val fuzzyIdHit = fuzzyIdHitsByMedia[mediaId]
            val fuzzyPersonHit = fuzzyPersonHitsByMedia[mediaId]
            val vec = vectorMatches[mediaId]
            val moments = momentsByMedia[mediaId].orEmpty()
            val noteBody = notesByHash[row.fileHash]?.body.orEmpty()

            val sceneLower = row.sceneDescription.lowercase(Locale.US)
            val labelsLower = row.visualLabels.lowercase(Locale.US)
            val ocrLower = row.ocrText.lowercase(Locale.US)
            val moodLower = row.moodTags.lowercase(Locale.US)
            val placeLower = row.placeName.orEmpty().lowercase(Locale.US)
            val noteLower = noteBody.lowercase(Locale.US)

            val allMomentsText = buildString {
                for (m in moments) {
                    if (!m.transcript.isNullOrBlank()) append(' ').append(m.transcript.lowercase(Locale.US))
                    if (!m.sceneCaption.isNullOrBlank()) append(' ').append(m.sceneCaption.lowercase(Locale.US))
                    if (!m.visualLabels.isNullOrBlank()) append(' ').append(m.visualLabels.lowercase(Locale.US))
                }
            }
            val fullSearchableText = "$sceneLower $labelsLower $ocrLower $moodLower $placeLower $noteLower $allMomentsText"

            var matchedExactId = false
            var matchedNearId = false
            val matchedPrimaryCount = if (idAnalysis.identifierTokens.isEmpty()) {
                primaryTerms.count { term ->
                    val stem = primaryStems[term] ?: term
                    if (parsed.isStrictExactMode) {
                        matchesLexicalTerm(fullSearchableText, term, term)
                    } else {
                        matchesLexicalTermOrSynonym(fullSearchableText, term, stem)
                    }
                }
            } else {
                val rawWithHash = "$fullSearchableText ${row.fileHash}"
                val fullNorm = IdentifierQueryClassifier.normalizeCode(rawWithHash)
                val allExactIds = idAnalysis.identifierTokens.all { fullNorm.contains(it) } ||
                    (idAnalysis.identifierTokens.size == 1 && fuzzyIdHit?.tier == FtsFuzzyAlgorithms.MatchTier.EXACT)
                val allNearIds = !allExactIds && !parsed.isStrictExactMode && (
                    idAnalysis.identifierTokens.all { code ->
                        fullNorm.contains(code) || IdentifierQueryClassifier.matchesOcrFuzzyCode(rawWithHash, code)
                    } || (idAnalysis.identifierTokens.size == 1 && fuzzyIdHit != null && fuzzyIdHit.tier != FtsFuzzyAlgorithms.MatchTier.NONE)
                )
                if (!allExactIds && !allNearIds) continue
                matchedExactId = allExactIds
                matchedNearId = allNearIds
                primaryTerms.count { term ->
                    val stem = primaryStems[term] ?: term
                    val termCode = IdentifierQueryClassifier.normalizeCode(term)
                    matchesLexicalTermOrSynonym(fullSearchableText, term, stem) ||
                        fullNorm.contains(termCode) ||
                        (matchedNearId && termCode in idAnalysis.identifierTokens)
                }
            }
            val matchedSynonymCount = if (parsed.isStrictExactMode) {
                0
            } else {
                parsed.expandedActionHints.count { hint ->
                    fullSearchableText.contains(hint.lowercase(Locale.US))
                }
            }
            val baseFuzzyMatchedTerms = if (
                !parsed.isStrictExactMode &&
                matchedPrimaryCount < primaryTerms.size &&
                idAnalysis.identifierTokens.isEmpty() &&
                primaryTerms.any { it.length >= 4 }
            ) {
                val candidateWords = TOKEN_SPLIT_RE.split(fullSearchableText).filter { it.length >= 4 }.distinct()
                primaryTerms.count { term ->
                    val stem = primaryStems[term] ?: term
                    term.length >= 4 &&
                        !matchesLexicalTermOrSynonym(fullSearchableText, term, stem) &&
                        candidateWords.any { w -> isSafeTypoMatch(term, w) }
                }
            } else 0
            val ftsFuzzyPersonBonusCount = if (
                !parsed.isStrictExactMode &&
                idAnalysis.identifierTokens.isEmpty() &&
                fuzzyPersonHit != null &&
                fuzzyPersonHit.tier != FtsFuzzyAlgorithms.MatchTier.NONE &&
                matchedPrimaryCount < primaryTerms.size
            ) 1 else 0
            val fuzzyMatchedTerms = maxOf(baseFuzzyMatchedTerms, ftsFuzzyPersonBonusCount)

            val vecSim = if (allowVisualVectorFallback) {
                val rawSim = vec?.similarity ?: 0f
                if (rawSim >= adaptiveVectorFloor) rawSim else 0f
            } else 0f
            val matchedTranscript = (fts?.matchedTranscript == true) ||
                moments.any { m ->
                    val t = m.transcript.orEmpty().lowercase(Locale.US)
                    t.isNotBlank() && primaryTerms.any { matchesLexicalTerm(t, it, primaryStems[it] ?: it) }
                }
            val ocrNorm = if (idAnalysis.identifierTokens.isNotEmpty()) IdentifierQueryClassifier.normalizeCode(ocrLower) else ""
            val noteNorm = if (idAnalysis.identifierTokens.isNotEmpty()) IdentifierQueryClassifier.normalizeCode(noteLower) else ""
            val sceneNorm = if (idAnalysis.identifierTokens.isNotEmpty()) IdentifierQueryClassifier.normalizeCode("$sceneLower $labelsLower") else ""
            val matchedOcr = (fts?.matchedOcr == true) ||
                ((fuzzyIdHit != null || fuzzyPersonHit != null) && ocrLower.isNotBlank()) ||
                primaryTerms.any { term ->
                    val stem = primaryStems[term] ?: term
                    matchesLexicalTerm(ocrLower, term, stem) || (ocrNorm.isNotEmpty() && ocrNorm.contains(IdentifierQueryClassifier.normalizeCode(term)))
                }
            val matchedNote = (fts?.matchedNote == true) || primaryTerms.any { term ->
                val stem = primaryStems[term] ?: term
                matchesLexicalTerm(noteLower, term, stem) || (noteNorm.isNotEmpty() && noteNorm.contains(IdentifierQueryClassifier.normalizeCode(term)))
            }
            val matchedScene = (fts?.matchedSceneOrLabels == true) ||
                primaryTerms.any { term ->
                    val stem = primaryStems[term] ?: term
                    matchesLexicalTerm(sceneLower, term, stem) || matchesLexicalTerm(labelsLower, term, stem) ||
                        (sceneNorm.isNotEmpty() && sceneNorm.contains(IdentifierQueryClassifier.normalizeCode(term)))
                }
            val matchedScreenshot = parsed.explicitlyRequestsScreenshots && row.isScreenshot

            val personMatchedSlots = mediaIdToMatchedSlotCount[mediaId] ?: 0
            val exactPersonSlots = mediaIdToMatchedExactSlotCount[mediaId] ?: 0
            val matchesAllPeople = parsed.personSlots.isEmpty() || (strictPersonIds != null && mediaId in strictPersonIds)

            val bestDate = (row.capturedAtUtc ?: row.captureDateOnly).orEmpty()
            val matchesYear = parsed.yearFilter == null || bestDate.startsWith(parsed.yearFilter.toString())
            val isRealCaptureDate = row.captureTimeSource !in setOf("album_year", "album_year_approx")
            val itemMonth = if (isRealCaptureDate && bestDate.length >= 7) {
                bestDate.substring(5, 7).toIntOrNull()
            } else null
            val matchesMonth = parsed.monthFilter == null || (isRealCaptureDate && expectedMonthSuffix != null && bestDate.length >= 7 && bestDate.substring(4, 7) == expectedMonthSuffix)
            val matchesDayDate = matchesDayDateRow(row)
            val hasMatchedDayDate = parsed.dayDateFilter != null && matchesDayDate
            val matchesSeasonExif = parsed.seasonMonths.isNotEmpty() && itemMonth != null && itemMonth in parsed.seasonMonths
            val parsedPlaceLower = parsed.placeFilter?.lowercase(Locale.US)
            val matchesPlace = parsedPlaceLower == null ||
                (mediaId in strictSqlIds) ||
                placeLower.contains(parsedPlaceLower)
            val matchesMediaType = parsed.mediaTypeHint == null || row.mediaType == parsed.mediaTypeHint
            val matchesSolar = matchesSolarRow(row)

            // Skip completely unrelated candidates
            val hasDescriptiveSignal = matchedPrimaryCount > 0 ||
                matchedSynonymCount > 0 ||
                fuzzyMatchedTerms > 0 ||
                vecSim > 0f
            val hasAnySignal = hasDescriptiveSignal ||
                matchedScreenshot ||
                (primaryTerms.isEmpty() && parsed.hasStructuredFilters)
            if (!hasAnySignal) continue

            // Off-filter descriptive hits remain in Related when explicit Year/Month/Day/Place/Person/Solar
            // doesn't match (so zero-result bugs are eliminated while exactResults stays high-precision).
            val matchesStrictFilters = matchesAllPeople && matchesYear && matchesMonth && matchesDayDate && matchesPlace && matchesMediaType && matchesSolar
            val matchesQuotedLiterals = !parsed.isStrictExactMode || parsed.exactQuotedPhrases.all { phrase ->
                val pLower = phrase.lowercase(Locale.US)
                val pCode = IdentifierQueryClassifier.normalizeCode(pLower)
                val matchesExactPersonLabel = parsed.personSlots.any { slot ->
                    !slot.isFuzzyMatch && (
                        slot.label.equals(phrase, ignoreCase = true) ||
                            people.any { p ->
                                p.id in slot.matchedPersonIds && (
                                    p.displayName.equals(phrase, ignoreCase = true) ||
                                        QueryParser.parseJsonStringList(p.aliasesJson).any { it.equals(phrase, ignoreCase = true) }
                                    )
                            }
                        )
                }
                matchesExactPersonLabel ||
                    fullSearchableText.contains(pLower) ||
                    (pCode.length >= 5 && IdentifierQueryClassifier.normalizeCode("$fullSearchableText ${row.fileHash}").contains(pCode))
            }
            val lexicalIsExact = when {
                matchedNearId && !matchedExactId -> false
                !matchesQuotedLiterals -> false
                primaryTerms.isEmpty() -> true
                parsed.isStrictExactMode -> matchedPrimaryCount == primaryTerms.size
                primaryTerms.size == 1 ->
                    matchedPrimaryCount == 1 || vecSim >= SINGLE_TERM_VECTOR_EXACT_SIM
                primaryTerms.size >= 4 ->
                    matchedPrimaryCount == primaryTerms.size ||
                        (matchedPrimaryCount >= 3 && matchedPrimaryCount.toDouble() / primaryTerms.size.toDouble() >= 0.65) ||
                        (vecSim >= MULTI_TERM_VECTOR_EXACT_SIM && (matchedPrimaryCount >= 1 || fullSearchableText.isBlank()))
                else ->
                    matchedPrimaryCount == primaryTerms.size ||
                        (vecSim >= MULTI_TERM_VECTOR_EXACT_SIM && (matchedPrimaryCount >= 1 || fullSearchableText.isBlank()))
            }
            val isExact = matchesStrictFilters && lexicalIsExact

            val bestMomentId: Long? = run {
                val lexicalBest = moments
                    .mapNotNull { m ->
                        val text = "${m.transcript.orEmpty()} ${m.sceneCaption.orEmpty()} ${m.visualLabels.orEmpty()}".lowercase(Locale.US)
                        val hits = primaryTerms.count { text.contains(it) }
                        if (hits > 0) m to hits else null
                    }
                    .maxByOrNull { it.second }
                    ?.first
                    ?.id
                lexicalBest ?: fts?.momentId ?: vec?.momentId
            }

            val peopleSignal = if (personMatchedSlots > 0) {
                (exactPersonSlots * 2.0) + (personMatchedSlots * 1.0) + if (matchesAllPeople) 3.0 else 0.0
            } else 0.0

            var metadataSignal = 0.0
            if (parsed.yearFilter != null && matchesYear) metadataSignal += 2.0
            if (parsed.softYearBoost != null && bestDate.startsWith(parsed.softYearBoost.toString())) metadataSignal += 2.0
            if (parsed.monthFilter != null && matchesMonth) metadataSignal += 2.2
            if (hasMatchedDayDate) metadataSignal += 2.6
            if (parsed.placeFilter != null && matchesPlace) metadataSignal += 2.5
            if (parsed.mediaTypeHint != null && matchesMediaType) metadataSignal += 1.5
            if (parsed.solarPhases.isNotEmpty() && matchesSolar) metadataSignal += 1.2
            if (matchesSeasonExif) metadataSignal += 1.8
            if (matchedScreenshot) metadataSignal += 1.5

            val coverageRatio = if (primaryTerms.isEmpty()) 0.0 else matchedPrimaryCount.toDouble() / primaryTerms.size.toDouble()
            val ftsBm25Abs = if (fts != null) kotlin.math.abs(fts.bm25Score).coerceAtMost(30.0) else 0.0
            val fieldWeight = (if (matchedTranscript) 2.2 else 0.0) +
                (if (matchedNote) 1.8 else 0.0) +
                (if (matchedScene) 1.5 else 0.0) +
                (if (matchedOcr) 1.2 else 0.0) +
                (if (matchedSynonymCount > 0) 0.6 else 0.0) +
                (fuzzyMatchedTerms * 0.9)
            val fuzzyFtsSignalBonus = run {
                var bonus = 0.0
                if (fuzzyIdHit != null) {
                    bonus += when (fuzzyIdHit.tier) {
                        FtsFuzzyAlgorithms.MatchTier.EXACT -> 18.0 * fuzzyIdHit.similarity
                        FtsFuzzyAlgorithms.MatchTier.PHONETIC_OR_OCR_NEAR -> 14.0 * fuzzyIdHit.similarity
                        FtsFuzzyAlgorithms.MatchTier.FUZZY_EDIT -> 8.0 * fuzzyIdHit.similarity
                        FtsFuzzyAlgorithms.MatchTier.NONE -> 0.0
                    }
                }
                if (fuzzyPersonHit != null) {
                    bonus += when (fuzzyPersonHit.tier) {
                        FtsFuzzyAlgorithms.MatchTier.EXACT -> 18.0 * fuzzyPersonHit.similarity
                        FtsFuzzyAlgorithms.MatchTier.PHONETIC_OR_OCR_NEAR -> 14.0 * fuzzyPersonHit.similarity
                        FtsFuzzyAlgorithms.MatchTier.FUZZY_EDIT -> 9.0 * fuzzyPersonHit.similarity
                        FtsFuzzyAlgorithms.MatchTier.NONE -> 0.0
                    }
                }
                bonus
            }
            val lexicalSignal = if (matchedPrimaryCount > 0 || fts != null || fuzzyIdHit != null || fuzzyPersonHit != null || fuzzyMatchedTerms > 0 || matchedSynonymCount > 0 || matchedExactId || matchedNearId) {
                (coverageRatio * 100.0) +
                    (if (primaryTerms.isNotEmpty() && matchedPrimaryCount == primaryTerms.size) 50.0 else 0.0) +
                    (if (matchedExactId) 80.0 else if (matchedNearId) 25.0 else 0.0) +
                    fieldWeight +
                    fuzzyFtsSignalBonus +
                    (if (fts != null) 1.5 / (1.0 + ftsBm25Abs * 0.1) else 0.0)
            } else 0.0

            evals.add(
                CandidateEval(
                    mediaId = mediaId,
                    isExact = isExact,
                    vecSim = vecSim,
                    matchedPrimaryCount = matchedPrimaryCount,
                    matchedSynonymCount = matchedSynonymCount,
                    fuzzyMatchedTerms = fuzzyMatchedTerms,
                    bestMomentId = bestMomentId,
                    matchedTranscript = matchedTranscript,
                    matchedOcr = matchedOcr,
                    matchedNote = matchedNote,
                    matchedScene = matchedScene,
                    matchedScreenshot = matchedScreenshot,
                    matchedExactId = matchedExactId,
                    matchedNearId = matchedNearId,
                    peopleSignal = peopleSignal,
                    metadataSignal = metadataSignal,
                    lexicalSignal = lexicalSignal,
                    ftsBm25Abs = ftsBm25Abs
                )
            )
        }

        // Compute 4-lane Reciprocal Rank Fusion (RRF, k = 60)
        fun assignRrfRanks(items: List<CandidateEval>, scoreFn: (CandidateEval) -> Double): Map<Long, Int> {
            val filtered = items.filter { scoreFn(it) > 0.0 }.sortedByDescending(scoreFn)
            val map = HashMap<Long, Int>(filtered.size)
            filtered.forEachIndexed { idx, c -> map[c.mediaId] = idx + 1 }
            return map
        }

        val peopleRanks = assignRrfRanks(evals) { it.peopleSignal }
        val metadataRanks = assignRrfRanks(evals) { it.metadataSignal }
        val lexicalRanks = assignRrfRanks(evals) { it.lexicalSignal }
        val semanticRanks = assignRrfRanks(evals) {
            if (it.vecSim >= adaptiveVectorFloor) it.vecSim.toDouble() else 0.0
        }

        val exactScored = mutableListOf<ScoredCandidate>()
        val relatedScored = mutableListOf<ScoredCandidate>()
        for (ev in evals) {
            fun rrf(rankMap: Map<Long, Int>, weight: Double): Double {
                val r = rankMap[ev.mediaId] ?: return 0.0
                return weight * (RRF_SCORE_SCALE / (RRF_K + r))
            }
            // Monotonic term-coverage tie-break guarantees all-term lexical hits always outrank partial hits
            val coverageFloorBonus = if (primaryTerms.isNotEmpty() && ev.matchedPrimaryCount > 0) {
                (ev.matchedPrimaryCount.toDouble() / primaryTerms.size.toDouble()) * 2.0
            } else 0.0
            val rrfTotal = rrf(peopleRanks, RRF_WEIGHT_PEOPLE) +
                rrf(metadataRanks, RRF_WEIGHT_METADATA) +
                rrf(lexicalRanks, RRF_WEIGHT_LEXICAL) +
                rrf(semanticRanks, RRF_WEIGHT_SEMANTIC) +
                coverageFloorBonus

            val scored = ScoredCandidate(
                mediaId = ev.mediaId,
                score = rrfTotal,
                isExact = ev.isExact,
                vectorSim = ev.vecSim,
                ftsMatchedTerms = ev.matchedPrimaryCount,
                totalPrimaryTerms = primaryTerms.size,
                bestMomentId = ev.bestMomentId,
                matchedTranscript = ev.matchedTranscript,
                matchedOcr = ev.matchedOcr,
                matchedNote = ev.matchedNote,
                matchedScene = ev.matchedScene,
                matchedScreenshot = ev.matchedScreenshot,
                matchedExactId = ev.matchedExactId,
                matchedNearId = ev.matchedNearId
            )
            if (ev.isExact) exactScored.add(scored) else relatedScored.add(scored)
        }

        // If multi-person query had 0 exact intersection and wasn't already represented, add partial-person items as Related
        val alreadyScoredIds = evals.mapTo(HashSet(evals.size)) { it.mediaId }
        if (exactScored.isEmpty() && partialPersonMap.isNotEmpty()) {
            partialPersonMap.keys.filter { it !in alreadyScoredIds }.take(16).forEachIndexed { idx, id ->
                relatedScored.add(
                    ScoredCandidate(
                        mediaId = id,
                        score = RRF_WEIGHT_PEOPLE * (RRF_SCORE_SCALE / (RRF_K + idx + 1)),
                        isExact = false,
                        vectorSim = 0f,
                        ftsMatchedTerms = 0,
                        totalPrimaryTerms = primaryTerms.size,
                        bestMomentId = null,
                        matchedTranscript = false,
                        matchedOcr = false,
                        matchedNote = false,
                        matchedScene = false,
                        matchedScreenshot = false
                    )
                )
            }
        }

        exactScored.sortByDescending { it.score }
        relatedScored.sortByDescending { it.score }

        val elapsed = SystemClock.elapsedRealtime() - startMs
        val response = hydrateAndAssemble(
            parsed = parsed,
            people = people,
            exactScored = exactScored.take(maxResults),
            relatedScored = relatedScored.take((maxResults / 2).coerceAtLeast(20)),
            pendingPcCount = pendingPcCount,
            elapsedMs = elapsed,
            usedFastMetadataPath = false,
            usedVectorRanking = usedVectorRanking,
            candidatePoolSize = searchCandidateMap.size,
            usedSmartRewrite = usedSmartRewrite,
            usedRrfFusion = true
        )

        putCachedResponse(cacheKey, response)
        response
    }

    private suspend fun resolveQueryVector(semanticQuery: String): FloatArray? {
        val key = semanticQuery.lowercase(Locale.US)
        getCachedQueryVector(key)?.let { return it }
        val computed = when {
            queryVectorProvider != null -> queryVectorProvider.invoke(semanticQuery)
            embeddingEngine != null && embeddingEngine.isModelReady() ->
                embeddingEngine.embedSearchQuery(semanticQuery, mrlDims = EmbeddingGemmaEngine.FULL_DIMS)
            else -> null
        }
        if (computed != null && computed.isNotEmpty()) {
            putCachedQueryVector(key, computed)
        }
        return computed
    }

    private suspend fun getOrBuildPackedVectorCache(): PackedVectorCache? {
        val fingerprint = repository.dao.getEmbeddingCacheFingerprint(
            modelId = EmbeddingGemmaEngine.MODEL_ID,
            modelRevisions = EmbeddingGemmaEngine.COMPATIBLE_REVISIONS
        )
        if (fingerprint.rowCount <= 0) {
            packedVectorCache = null
            return null
        }

        val existing = packedVectorCache
        if (existing != null && existing.fingerprint == fingerprint) {
            return existing
        }

        val maxHeapBytes = Runtime.getRuntime().maxMemory().coerceAtLeast(128L * 1024L * 1024L)
        val estimatedBytes = fingerprint.rowCount.toLong() * EmbeddingGemmaEngine.FULL_DIMS.toLong() * 4L
        if (fingerprint.rowCount > MAX_PACKED_VECTORS || estimatedBytes > (maxHeapBytes * 35L) / 100L) {
            // Very large library or tight heap: use zero-allocation keyset streaming fallback
            packedVectorCache = null
            return null
        }

        return vectorCacheMutex.withLock {
            val recheck = packedVectorCache
            if (recheck != null && recheck.fingerprint == fingerprint) {
                return@withLock recheck
            }

            val dim = EmbeddingGemmaEngine.FULL_DIMS
            val capacity = fingerprint.rowCount
            val packed = FloatArray(capacity * dim)
            val mediaIds = LongArray(capacity)
            val momentIds = LongArray(capacity)
            val nonStandard = ArrayList<NonStandardVectorRow>()
            val packedIndexBuckets = HashMap<Long, ArrayList<Int>>()
            val nonStandardByMedia = HashMap<Long, ArrayList<NonStandardVectorRow>>()

            var packedCount = 0
            var lastId = 0L
            while (true) {
                coroutineContext.ensureActive()
                val page = repository.dao.getAllEmbeddingsAfterIdCompatible(
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevisions = EmbeddingGemmaEngine.COMPATIBLE_REVISIONS,
                    lastSeenId = lastId,
                    limit = 500
                )
                if (page.isEmpty()) break
                for (emb in page) {
                    lastId = emb.id
                    val blobDims = emb.vectorBlob.size / 4
                    if (blobDims <= 0) continue
                    if (blobDims == dim && packedCount < capacity) {
                        val rowIdx = packedCount
                        val base = rowIdx * dim
                        EmbeddingGemmaEngine.unpackLittleEndianInto(emb.vectorBlob, packed, base, dim)
                        // Pre-normalize full 768D rows in place so 768D queries reduce to pure dot products
                        var normSq = 0f
                        var hasNonFinite = false
                        var i = 0
                        while (i < dim) {
                            val v = packed[base + i]
                            if (!v.isFinite()) {
                                hasNonFinite = true
                                break
                            }
                            normSq += v * v
                            i++
                        }
                        if (hasNonFinite || !normSq.isFinite()) {
                            continue
                        }
                        if (normSq > 1e-12f) {
                            val invNorm = 1f / sqrt(normSq)
                            var j = 0
                            while (j < dim) {
                                packed[base + j] *= invNorm
                                j++
                            }
                        }
                        mediaIds[rowIdx] = emb.mediaId
                        momentIds[rowIdx] = emb.momentId ?: -1L
                        packedIndexBuckets.getOrPut(emb.mediaId) { ArrayList(2) }.add(rowIdx)
                        packedCount++
                    } else {
                        val rawVec = EmbeddingGemmaEngine.bytesToFloatArray(emb.vectorBlob)
                        if (rawVec.isNotEmpty() && rawVec.all { it.isFinite() }) {
                            val row = NonStandardVectorRow(
                                mediaId = emb.mediaId,
                                momentId = emb.momentId,
                                vector = rawVec
                            )
                            nonStandard.add(row)
                            nonStandardByMedia.getOrPut(emb.mediaId) { ArrayList(2) }.add(row)
                        }
                    }
                }
                if (page.size < 500) break
            }

            val rowsByMediaId = HashMap<Long, IntArray>(packedIndexBuckets.size * 4 / 3 + 1)
            for ((mid, list) in packedIndexBuckets) {
                val arr = IntArray(list.size)
                for (k in list.indices) arr[k] = list[k]
                rowsByMediaId[mid] = arr
            }

            val built = PackedVectorCache(
                fingerprint = fingerprint,
                dim = dim,
                packedCount = packedCount,
                packedVectors = if (packedCount == capacity) packed else packed.copyOf(packedCount * dim),
                mediaIds = if (packedCount == capacity) mediaIds else mediaIds.copyOf(packedCount),
                momentIds = if (packedCount == capacity) momentIds else momentIds.copyOf(packedCount),
                rowsByMediaId = rowsByMediaId,
                nonStandardRows = nonStandard,
                nonStandardByMediaId = nonStandardByMedia
            )
            packedVectorCache = built
            built
        }
    }

    private suspend fun scoreVectorsWithinCandidates(
        queryVec: FloatArray,
        candidateIds: Set<Long>,
        hasStructuredFilters: Boolean,
        outMap: MutableMap<Long, VectorHit>
    ) {
        val cache = getOrBuildPackedVectorCache()
        if (cache != null) {
            scoreAgainstPackedCache(
                cache = cache,
                queryVec = queryVec,
                candidateIds = candidateIds,
                hasStructuredFilters = hasStructuredFilters,
                outMap = outMap
            )
            return
        }

        // Streaming fallback when library exceeds packed memory budget (zero FloatArray allocations)
        if (hasStructuredFilters || candidateIds.size <= CANDIDATE_DIRECT_VECTOR_LIMIT) {
            for (chunk in candidateIds.chunked(500)) {
                coroutineContext.ensureActive()
                val embeddings = repository.dao.getEmbeddingsForMediaIdsCompatible(
                    mediaIds = chunk,
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevisions = EmbeddingGemmaEngine.COMPATIBLE_REVISIONS
                )
                for (emb in embeddings) {
                    val sim = EmbeddingGemmaEngine.cosineSimilarityLittleEndianBytes(queryVec, emb.vectorBlob)
                    if (sim < MIN_RELATED_VECTOR_SIM) continue
                    val prev = outMap[emb.mediaId]
                    if (prev == null || sim > prev.similarity) {
                        outMap[emb.mediaId] = VectorHit(sim, emb.momentId)
                    }
                }
            }
        } else {
            var lastId = 0L
            while (true) {
                coroutineContext.ensureActive()
                val page = repository.dao.getEligibleEmbeddingsAfterIdCompatible(
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevisions = EmbeddingGemmaEngine.COMPATIBLE_REVISIONS,
                    lastSeenId = lastId,
                    limit = 500
                )
                if (page.isEmpty()) break
                for (emb in page) {
                    lastId = emb.id
                    if (emb.mediaId !in candidateIds) continue
                    val sim = EmbeddingGemmaEngine.cosineSimilarityLittleEndianBytes(queryVec, emb.vectorBlob)
                    if (sim < MIN_RELATED_VECTOR_SIM) continue
                    val prev = outMap[emb.mediaId]
                    if (prev == null || sim > prev.similarity) {
                        outMap[emb.mediaId] = VectorHit(sim, emb.momentId)
                    }
                }
                if (page.size < 500) break
            }
        }
    }

    private fun scoreAgainstPackedCache(
        cache: PackedVectorCache,
        queryVec: FloatArray,
        candidateIds: Set<Long>,
        hasStructuredFilters: Boolean,
        outMap: MutableMap<Long, VectorHit>
    ) {
        if (queryVec.isEmpty() || queryVec.any { !it.isFinite() }) return
        val dim = cache.dim
        val isFullDimQuery = queryVec.size == dim
        val normalizedQuery: FloatArray = if (isFullDimQuery) {
            val out = FloatArray(dim)
            var sumSq = 0f
            for (i in 0 until dim) {
                val v = queryVec[i]
                out[i] = v
                sumSq += v * v
            }
            if (sumSq > 1e-12f) {
                val inv = 1f / sqrt(sumSq)
                for (i in 0 until dim) out[i] *= inv
            }
            out
        } else {
            queryVec
        }

        val packed = cache.packedVectors
        val mediaIds = cache.mediaIds
        val momentIds = cache.momentIds

        fun scorePackedRow(rowIdx: Int): Float {
            val base = rowIdx * dim
            return if (isFullDimQuery) {
                var dot = 0f
                var i = 0
                while (i < dim) {
                    dot += normalizedQuery[i] * packed[base + i]
                    i++
                }
                dot
            } else {
                val n = min(queryVec.size, dim)
                if (n <= 0) return 0f
                var dot = 0f
                var na = 0f
                var nb = 0f
                var i = 0
                while (i < n) {
                    val a = queryVec[i]
                    val b = packed[base + i]
                    dot += a * b
                    na += a * a
                    nb += b * b
                    i++
                }
                val denom = sqrt(na) * sqrt(nb)
                if (denom <= 1e-6f) 0f else dot / denom
            }
        }

        // Candidate-indexed scan when filtered pool is smaller than scanning the whole flat matrix
        if (hasStructuredFilters || candidateIds.size * 2 < cache.packedCount) {
            for (mid in candidateIds) {
                val rows = cache.rowsByMediaId[mid]
                if (rows != null) {
                    var bestSim = outMap[mid]?.similarity ?: Float.NEGATIVE_INFINITY
                    var bestMomentId = outMap[mid]?.momentId
                    var updated = false
                    for (rowIdx in rows) {
                        val sim = scorePackedRow(rowIdx)
                        if (sim.isFinite() && sim >= MIN_RELATED_VECTOR_SIM && sim > bestSim) {
                            bestSim = sim
                            val mId = momentIds[rowIdx]
                            bestMomentId = if (mId >= 0L) mId else null
                            updated = true
                        }
                    }
                    if (updated) {
                        outMap[mid] = VectorHit(bestSim, bestMomentId)
                    }
                }
                val extra = cache.nonStandardByMediaId[mid]
                if (extra != null) {
                    for (row in extra) {
                        val sim = EmbeddingGemmaEngine.cosineSimilarityMrl(queryVec, row.vector)
                        if (sim < MIN_RELATED_VECTOR_SIM) continue
                        val prev = outMap[mid]
                        if (prev == null || sim > prev.similarity) {
                            outMap[mid] = VectorHit(sim, row.momentId)
                        }
                    }
                }
            }
        } else {
            // Sequential flat scan over contiguous 768D memory (cache-line optimal for 20,000+ vectors)
            val count = cache.packedCount
            for (rowIdx in 0 until count) {
                val mid = mediaIds[rowIdx]
                if (mid !in candidateIds) continue
                val sim = scorePackedRow(rowIdx)
                if (!sim.isFinite() || sim < MIN_RELATED_VECTOR_SIM) continue
                val prev = outMap[mid]
                if (prev == null || sim > prev.similarity) {
                    val mId = momentIds[rowIdx]
                    outMap[mid] = VectorHit(sim, if (mId >= 0L) mId else null)
                }
            }
            for (row in cache.nonStandardRows) {
                if (row.mediaId !in candidateIds) continue
                val sim = EmbeddingGemmaEngine.cosineSimilarityMrl(queryVec, row.vector)
                if (sim < MIN_RELATED_VECTOR_SIM) continue
                val prev = outMap[row.mediaId]
                if (prev == null || sim > prev.similarity) {
                    outMap[row.mediaId] = VectorHit(sim, row.momentId)
                }
            }
        }
    }

    private suspend fun hydrateAndAssemble(
        parsed: ParsedQuery,
        people: List<PersonEntity>,
        exactScored: List<ScoredCandidate>,
        relatedScored: List<ScoredCandidate>,
        pendingPcCount: Int,
        elapsedMs: Long,
        usedFastMetadataPath: Boolean,
        usedVectorRanking: Boolean,
        candidatePoolSize: Int,
        usedSmartRewrite: Boolean = false,
        usedRrfFusion: Boolean = true
    ): SearchResponse {
        val allIds = (exactScored.map { it.mediaId } + relatedScored.map { it.mediaId }).distinct()
        if (allIds.isEmpty()) {
            return SearchResponse(
                parsed = parsed,
                exactResults = emptyList(),
                relatedResults = emptyList(),
                pendingPcCount = pendingPcCount,
                elapsedMs = elapsedMs,
                usedFastMetadataPath = usedFastMetadataPath,
                usedVectorRanking = usedVectorRanking,
                candidatePoolSize = candidatePoolSize,
                usedSmartRewrite = usedSmartRewrite,
                usedRrfFusion = usedRrfFusion
            )
        }

        // Hydrate ONLY the shortlisted winners in bulk
        val timelineItems = allIds.chunked(500).flatMap { repository.dao.getTimelineItemsForMediaIds(it) }
        val timelineByMediaId = LinkedHashMap<Long, TimelineMediaItem>()
        for (ti in timelineItems) {
            val mid = ti.copy.mediaId ?: continue
            timelineByMediaId.putIfAbsent(mid, ti)
        }

        val facesByMedia = allIds.chunked(500)
            .flatMap { repository.dao.getFacesForMediaIds(it) }
            .groupBy { it.mediaId }
        val momentsByMedia = allIds.chunked(500)
            .flatMap { repository.dao.getMomentsForMediaIds(it) }
            .groupBy { it.mediaId }
        val peopleById = people.associateBy { it.id }

        fun toCard(sc: ScoredCandidate): SearchMatchCard? {
            val ti = timelineByMediaId[sc.mediaId] ?: return null
            val item = ti.item
            val faces = facesByMedia[sc.mediaId].orEmpty()
            val moments = momentsByMedia[sc.mediaId].orEmpty()
            val isVideo = item?.mediaType == "video"

            // Resolve best timestamped evidence for videos
            var matchedSec: Double? = null
            var matchedType: String? = null
            var snippet: String? = null

            if (isVideo) {
                val chosenMoment = sc.bestMomentId?.let { mid -> moments.firstOrNull { it.id == mid } }
                    ?: moments.firstOrNull { m ->
                        !m.transcript.isNullOrBlank() && parsed.semanticTerms.any {
                            m.transcript.contains(it, ignoreCase = true)
                        }
                    }
                    ?: moments.firstOrNull { it.momentType == "person_appearance" }

                if (chosenMoment != null) {
                    matchedSec = chosenMoment.startSec
                    matchedType = chosenMoment.momentType
                    val ts = formatTimestamp(chosenMoment.startSec)
                    snippet = when (chosenMoment.momentType) {
                        "speech_utterance", "manual_caption" -> {
                            val quote = chosenMoment.transcript.orEmpty().trim().take(48)
                            "\"$quote\" heard at $ts"
                        }
                        "person_appearance" -> {
                            val actorName = people.firstOrNull { it.personUuid == chosenMoment.actorPersonUuid }?.displayName
                                ?: parsed.personSlots.firstOrNull()?.label
                                ?: "Person"
                            "$actorName appears at $ts"
                        }
                        else -> {
                            val desc = chosenMoment.sceneCaption.orEmpty().ifBlank { chosenMoment.visualLabels.orEmpty() }.take(44)
                            if (desc.isNotBlank()) "$desc at $ts" else "Matched moment at $ts"
                        }
                    }
                } else if (parsed.personSlots.isNotEmpty()) {
                    val requestedPersonIds = parsed.personSlots.flatMap { it.matchedPersonIds }.toSet()
                    val personFace = faces.firstOrNull { it.personId in requestedPersonIds }
                    if (personFace != null) {
                        matchedSec = personFace.startSec
                        matchedType = "person_appearance"
                        val pName = personFace.personId?.let { peopleById[it]?.displayName }
                            ?: parsed.personSlots.first().label
                        snippet = "$pName appears at ${formatTimestamp(personFace.startSec)}"
                    }
                }
            }

            // Build concise plain-language Why line
            val reasons = mutableListOf<String>()
            if (parsed.personSlots.isNotEmpty()) {
                val matchedNames = parsed.personSlots.take(2).map { slot ->
                    if (slot.isFuzzyMatch) "${slot.label} (similar name)" else slot.label
                }
                reasons.add(matchedNames.joinToString(" & "))
            }
            if (sc.matchedExactId) reasons.add("Exact ID match")
            else if (sc.matchedNearId) reasons.add("Near ID match (OCR)")
            if (sc.matchedScreenshot) reasons.add("Screenshot")
            if (snippet != null) {
                reasons.add(snippet)
            } else {
                if (sc.matchedTranscript) reasons.add("Spoken quote")
                if (sc.matchedNote) reasons.add("Memory note")
                if (sc.matchedOcr && !sc.matchedExactId && !sc.matchedNearId) reasons.add("Text in photo")
                if (sc.matchedScene) reasons.add("Scene match")
                else if (sc.vectorSim >= MIN_RELATED_VECTOR_SIM) reasons.add("Visual match")
            }
            if (parsed.placeFilter != null) {
                item?.placeName?.takeIf { it.isNotBlank() }?.let { reasons.add(it) }
            }
            if (parsed.yearFilter != null) {
                reasons.add(parsed.yearFilter.toString())
            } else if (parsed.solarLabel != null) {
                reasons.add(parsed.solarLabel)
            }
            val whyLine = if (reasons.isEmpty()) {
                if (sc.isExact) "Exact match" else "Related memory"
            } else {
                reasons.distinct().take(3).joinToString(" · ")
            }

            val debugSummary = buildString {
                append(if (sc.isExact) "Exact" else "Related")
                append(" · score ").append("%.2f".format(Locale.US, sc.score))
                if (sc.totalPrimaryTerms > 0) {
                    append(" · terms ").append(sc.ftsMatchedTerms).append('/').append(sc.totalPrimaryTerms)
                }
                if (sc.vectorSim > 0f) {
                    append(" · vector ").append("%.2f".format(Locale.US, sc.vectorSim))
                }
                if (usedFastMetadataPath) append(" · SQL fast path")
                else if (usedRrfFusion) append(" · RRF")
                if (usedSmartRewrite) append(" · Smart rewrite")
                append(" · ").append(elapsedMs).append(" ms")
            }

            return SearchMatchCard(
                timelineItem = ti,
                score = sc.score,
                isExactMatch = sc.isExact,
                whyLine = whyLine,
                matchedTimestampSec = matchedSec,
                matchedMomentType = matchedType,
                matchedMomentSnippet = snippet,
                technicalDebugSummary = debugSummary
            )
        }

        return SearchResponse(
            parsed = parsed,
            exactResults = exactScored.mapNotNull { toCard(it) },
            relatedResults = relatedScored.mapNotNull { toCard(it) },
            pendingPcCount = pendingPcCount,
            elapsedMs = elapsedMs,
            usedFastMetadataPath = usedFastMetadataPath,
            usedVectorRanking = usedVectorRanking,
            candidatePoolSize = candidatePoolSize,
            usedSmartRewrite = usedSmartRewrite,
            usedRrfFusion = usedRrfFusion
        )
    }

    private data class NonStandardVectorRow(
        val mediaId: Long,
        val momentId: Long?,
        val vector: FloatArray
    )

    private class PackedVectorCache(
        val fingerprint: EmbeddingCacheFingerprint,
        val dim: Int,
        val packedCount: Int,
        val packedVectors: FloatArray,
        val mediaIds: LongArray,
        val momentIds: LongArray,
        val rowsByMediaId: HashMap<Long, IntArray>,
        val nonStandardRows: List<NonStandardVectorRow>,
        val nonStandardByMediaId: HashMap<Long, ArrayList<NonStandardVectorRow>>
    )

    private data class VectorHit(
        val similarity: Float,
        val momentId: Long?
    )

    private data class ScoredCandidate(
        val mediaId: Long,
        val score: Double,
        val isExact: Boolean,
        val vectorSim: Float,
        val ftsMatchedTerms: Int,
        val totalPrimaryTerms: Int,
        val bestMomentId: Long?,
        val matchedTranscript: Boolean,
        val matchedOcr: Boolean,
        val matchedNote: Boolean,
        val matchedScene: Boolean,
        val matchedScreenshot: Boolean,
        val matchedExactId: Boolean = false,
        val matchedNearId: Boolean = false
    )

    companion object {
        const val DEFAULT_MAX_RESULTS = 60
        private const val SMART_REWRITE_TIMEOUT_MS = 1800L
        private const val RRF_K = 60.0
        private const val RRF_SCORE_SCALE = 100.0
        private const val RRF_WEIGHT_PEOPLE = 1.35
        private const val RRF_WEIGHT_METADATA = 1.10
        private const val RRF_WEIGHT_LEXICAL = 1.50
        private const val RRF_WEIGHT_SEMANTIC = 1.25
        private const val MAX_PACKED_VECTORS = 25_000
        private const val CANDIDATE_DIRECT_VECTOR_LIMIT = 4000
        private const val VECTOR_SHORTLIST_LIMIT = 120
        private const val EVALUATION_SHORTLIST_CAP = 260
        private const val MIN_RELATED_VECTOR_SIM = 0.22f
        private const val SINGLE_TERM_VECTOR_EXACT_SIM = 0.30f
        private const val MULTI_TERM_VECTOR_EXACT_SIM = 0.36f
        private val TOKEN_SPLIT_RE = Regex("""[^\p{L}\p{M}\p{Nd}]+""")

        internal fun stemSearchTerm(rawTerm: String): String {
            val t = rawTerm.lowercase(Locale.US)
            if (t.length < 4 || t.any { it.isDigit() }) return t
            return when {
                t.endsWith("ies") && t.length > 4 -> t.dropLast(3) + "y"
                t.endsWith("ied") && t.length > 4 -> t.dropLast(3) + "y"
                t.endsWith("ing") && t.length > 5 -> {
                    val base = t.dropLast(3)
                    if (base.length >= 4 && base[base.length - 1] == base[base.length - 2]) base.dropLast(1) else base
                }
                t.endsWith("ches") || t.endsWith("shes") || t.endsWith("xes") || t.endsWith("zes") || t.endsWith("ses") ->
                    if (t.length > 4) t.dropLast(2) else t
                t.endsWith("ed") && t.length > 4 -> {
                    val base = t.dropLast(2)
                    if (base.length >= 4 && base[base.length - 1] == base[base.length - 2]) base.dropLast(1) else base
                }
                t.endsWith("s") && !t.endsWith("ss") -> t.dropLast(1)
                else -> t
            }
        }

        private fun matchesLexicalTerm(textLower: String, termLower: String, stemLower: String): Boolean {
            if (textLower.isEmpty()) return false
            if (termLower.length >= 4 && textLower.contains(termLower)) return true
            if (Regex("""\b${Regex.escape(termLower)}""").containsMatchIn(textLower)) return true
            if (stemLower != termLower && stemLower.length >= 3 &&
                Regex("""\b${Regex.escape(stemLower)}""").containsMatchIn(textLower)
            ) {
                return true
            }
            return false
        }

        private fun matchesLexicalTermOrSynonym(textLower: String, termLower: String, stemLower: String): Boolean {
            if (matchesLexicalTerm(textLower, termLower, stemLower)) return true
            val syns = RelationshipRules.ACTION_SYNONYMS[termLower] ?: return false
            return syns.any { syn ->
                val sl = syn.lowercase(Locale.US)
                Regex("""\b${Regex.escape(sl)}""").containsMatchIn(textLower)
            }
        }

        private fun isSafeTypoMatch(termLower: String, candidateLower: String): Boolean {
            if (termLower == candidateLower) return false
            return when {
                termLower.length >= 5 ->
                    kotlin.math.abs(candidateLower.length - termLower.length) <= 1 &&
                        QueryParser.levenshtein(termLower, candidateLower) <= 1
                termLower.length == 4 && candidateLower.length == 4 -> {
                    if (QueryParser.levenshtein(termLower, candidateLower) != 1) return false
                    val a = termLower.toCharArray().apply { sort() }
                    val b = candidateLower.toCharArray().apply { sort() }
                    a.contentEquals(b)
                }
                else -> false
            }
        }

        fun formatTimestamp(seconds: Double): String {
            val totalSec = seconds.toInt().coerceAtLeast(0)
            val mins = totalSec / 60
            val secs = totalSec % 60
            return "%02d:%02d".format(Locale.US, mins, secs)
        }
    }
}

object IdentifierQueryClassifier {

    // Pure numeric IDs with >= 5 digits (leaves 4-digit years like "2025" untouched)
    private val PURE_NUMERIC_ID = Regex("""^\d{5,}$""")

    // Formatted numeric IDs/phones/accounts (e.g. "2300-030-504", "98765 43210", "1234 5678 9012")
    private val FORMATTED_NUMERIC_ID = Regex("""^[\d\s\-/._#+]{6,}$""")

    // Embedded multi-token formatted numeric IDs inside natural queries (Aadhaar 4-4-4, phones, bank/order IDs)
    private val EMBEDDED_GROUPED_NUMERIC_ID = Regex("""(?<!\d)(?:\+?\d{1,4}[\s\-])?\d{3,5}(?:[\s\-]\d{3,5}){1,3}(?!\d)""")

    // Embedded Indian vehicle registration plates (e.g. "MH 12 DE 1433", "DL-01-AB-1234", "KA05MJ9981",
    // including OCR lookalike digits like "MH 12 DE I433" or "DL 01 AB O432" guarded by minDigits >= 4)
    private val EMBEDDED_VEHICLE_PLATE = Regex(
        """\b(?:AN|AP|AR|AS|BR|CG|CH|DD|DL|DN|GA|GJ|HP|HR|JH|JK|KA|KL|LA|LD|MH|ML|MN|MP|MZ|NL|OD|OR|PB|PY|RJ|SK|TN|TR|TS|UK|UP|UT|WB|BH)[\s\-]?[0-9OoIiLl]{1,2}[\s\-]?[A-Za-z]{1,3}[\s\-]?[0-9OoIiLl]{3,4}\b""",
        RegexOption.IGNORE_CASE
    )
    private val ADJACENT_YEARS_RE = Regex("""^(?:19|20)\d{2}\s+(?:19|20)\d{2}$""")

    // Embedded Indian PAN (e.g. "ABCDE1234F")
    private val EMBEDDED_PAN = Regex("""\b[A-Za-z]{5}\d{4}[A-Za-z]\b""")

    // Alphanumeric codes >= 5 chars containing BOTH a letter and a digit (e.g. "KL230003", "INV-9042", "OD-2024-8841")
    private val ALPHANUMERIC_CODE = Regex("""^(?=.*[A-Za-z])(?=.*\d)[A-Za-z0-9\-_/#]{5,}$""")

    // Natural-language exceptions that contain letters + digits (avoid false positives)
    private val NATURAL_ALPHANUM_EXCEPTIONS = Regex(
        """^(\d+(st|nd|rd|th|px|mp|gb|mb|tb|kb|kg|km|cm|mm|hr|hrs|min|sec|am|pm|fps|hz|p|k|d|x|s))$""",
        RegexOption.IGNORE_CASE
    )

    // Haystack code-like chunks for OCR-near fuzzy matching
    private val HAYSTACK_CODE_CHUNK_RE = Regex("""[A-Za-z0-9][A-Za-z0-9\s\-_/.:#]{3,28}[A-Za-z0-9]""")

    data class QueryAnalysis(
        val isPureIdentifierQuery: Boolean,
        val identifierTokens: List<String>,
        val matchedSpans: List<String> = emptyList()
    )

    fun analyze(rawQuery: String): QueryAnalysis {
        val trimmed = rawQuery.trim().trim('"', '\'')
        if (trimmed.isEmpty()) return QueryAnalysis(false, emptyList(), emptyList())

        if (PURE_NUMERIC_ID.matches(trimmed) ||
            (FORMATTED_NUMERIC_ID.matches(trimmed) && trimmed.count { it.isDigit() } >= 5)
        ) {
            return QueryAnalysis(true, listOf(normalizeCode(trimmed)), listOf(trimmed))
        }

        val extractedCodes = LinkedHashSet<String>()
        val matchedSpans = mutableListOf<String>()
        val maskedBuilder = StringBuilder(trimmed)

        fun collectRegexMatches(regex: Regex, minDigits: Int, minNormLen: Int) {
            for (m in regex.findAll(maskedBuilder.toString())) {
                val rawSpan = m.value.trim()
                val norm = normalizeCode(rawSpan)
                if (norm.length >= minNormLen && norm.count { it.isDigit() } >= minDigits && !NATURAL_ALPHANUM_EXCEPTIONS.matches(norm)) {
                    extractedCodes.add(norm)
                    matchedSpans.add(rawSpan)
                    for (idx in m.range) maskedBuilder.setCharAt(idx, ' ')
                }
            }
        }

        // Order matters: specific alphanumeric plates/PAN before generic grouped numbers
        collectRegexMatches(EMBEDDED_VEHICLE_PLATE, minDigits = 4, minNormLen = 7)
        collectRegexMatches(EMBEDDED_PAN, minDigits = 4, minNormLen = 10)
        for (m in EMBEDDED_GROUPED_NUMERIC_ID.findAll(maskedBuilder.toString())) {
            val rawSpan = m.value.trim()
            if (ADJACENT_YEARS_RE.matches(rawSpan)) continue
            val norm = normalizeCode(rawSpan)
            if (norm.length >= 7 && norm.count { it.isDigit() } >= 7 && !NATURAL_ALPHANUM_EXCEPTIONS.matches(norm)) {
                extractedCodes.add(norm)
                matchedSpans.add(rawSpan)
                for (idx in m.range) maskedBuilder.setCharAt(idx, ' ')
            }
        }

        val remainingTokens = maskedBuilder.toString().split(Regex("""\s+""")).filter { it.isNotBlank() }
        var remainingNonIdTokens = 0
        for (rawTok in remainingTokens) {
            val tok = rawTok.trim('"', '\'', ',', ';', '(', ')')
            if (tok.isEmpty()) continue
            if (!NATURAL_ALPHANUM_EXCEPTIONS.matches(tok) &&
                (PURE_NUMERIC_ID.matches(tok) || ALPHANUMERIC_CODE.matches(tok))
            ) {
                extractedCodes.add(normalizeCode(tok))
                matchedSpans.add(tok)
            } else {
                remainingNonIdTokens++
            }
        }

        val isPureId = extractedCodes.isNotEmpty() && remainingNonIdTokens == 0
        return QueryAnalysis(isPureId, extractedCodes.toList(), matchedSpans)
    }

    /** Strips separators so OCR "23000 30504", "2300-030-504", or "MH 12 DE 1433" normalizes cleanly. */
    fun normalizeCode(value: String): String =
        value.lowercase(Locale.US).replace(Regex("""[\s\-_/.:#+]"""), "")

    /** Maps common OCR look-alike characters (0/O/Q, 1/I/L, 5/S, 8/B, 2/Z, 6/G) to a canonical key. */
    fun ocrConfusableKey(normalizedCode: String): String {
        val sb = StringBuilder(normalizedCode.length)
        for (ch in normalizedCode.lowercase(Locale.US)) {
            sb.append(
                when (ch) {
                    'o', 'q' -> '0'
                    'i', 'l', '|' -> '1'
                    's' -> '5'
                    'b' -> '8'
                    'z' -> '2'
                    'g' -> '6'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    /**
     * Checks whether [rawHaystack] contains a near-exact OCR match for [normalizedCode]:
     * 1. Exact substring match after OCR look-alike canonicalization (e.g. MH12DEI433 <-> MH12DE1433)
     * 2. OCR-weighted Damerau-Levenshtein tolerance via [FtsFuzzyAlgorithms.scoreIdentifierMatch]
     *    (supports adjacent digit transpositions like 123456789021 <-> 123456789012 and up to 2 edits on 10+ char IDs).
     */
    fun matchesOcrFuzzyCode(rawHaystack: String, normalizedCode: String): Boolean {
        if (normalizedCode.length < 5 || rawHaystack.isBlank()) return false
        val hayNorm = normalizeCode(rawHaystack)
        if (hayNorm.contains(normalizedCode)) return true

        val targetConfusable = ocrConfusableKey(normalizedCode)
        val hayConfusable = ocrConfusableKey(hayNorm)
        if (hayConfusable.contains(targetConfusable)) return true

        if (normalizedCode.length < 6) return false
        val targetLen = normalizedCode.length
        val targetDigits = normalizedCode.count { it.isDigit() }
        for (match in HAYSTACK_CODE_CHUNK_RE.findAll(rawHaystack)) {
            val chunkNorm = normalizeCode(match.value)
            if (chunkNorm.length < targetLen - 2) continue
            if (chunkNorm.count { it.isDigit() } >= (targetDigits - 2).coerceAtLeast(2)) {
                val idScore = FtsFuzzyAlgorithms.scoreIdentifierMatch(
                    queryNormalizedRaw = normalizedCode,
                    candidateNormalizedRaw = chunkNorm,
                    strictExact = false
                )
                if (idScore.tier != FtsFuzzyAlgorithms.MatchTier.NONE) {
                    return true
                }
            }
        }
        return false
    }
}
