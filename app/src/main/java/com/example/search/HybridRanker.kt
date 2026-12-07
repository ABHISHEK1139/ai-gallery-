package com.example.search

import android.os.SystemClock
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.CandidateMediaRow
import com.example.data.db.FaceEntity
import com.example.data.db.FtsHit
import com.example.data.db.PersonEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoMomentEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.min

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
    val candidatePoolSize: Int = 0
) {
    val allResults: List<SearchMatchCard>
        get() = exactResults + relatedResults
}

/**
 * High-speed 5,000–20,000-item offline hybrid search engine designed for the PC-only AI Gallery.
 *
 * Key architectural guarantees:
 * 1. Structured SQL + Person-slot pre-filtering ALWAYS runs BEFORE FTS and vector Top-K ranking so
 *    matching items inside a filtered slice (e.g. "Mom in 2024") are never truncated by global Top-K.
 * 2. Pure metadata queries ("2024", "screenshots", "videos", "Mom in 2024") take an instant SQL
 *    fast path that skips query embedding inference, vector scans, and FTS entirely.
 * 3. Multi-word queries strictly split full-query matches into [SearchResponse.exactResults] and
 *    partial single-word overlaps into [SearchResponse.relatedResults].
 * 4. Shortlist-only hydration loads full Room entities (copies, faces, moments, notes) ONLY for the
 *    top shortlisted items rather than allocating 20,000 objects in memory.
 * 5. LRU query-vector and result caches invalidate automatically via [GalleryRepository.libraryRevision].
 */
class HybridRanker(
    private val repository: GalleryRepository,
    private val embeddingEngine: EmbeddingGemmaEngine? = null,
    private val queryParser: QueryParser = QueryParser(),
    private val queryVectorProvider: (suspend (String) -> FloatArray?)? = null
) {

    private data class SearchCacheKey(
        val normalizedQuery: String,
        val includeScreenshots: Boolean,
        val droppedFilters: Set<String>,
        val libraryRevision: Long
    )

    private val queryVectorCache = object : LinkedHashMap<String, FloatArray>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?): Boolean = size > 32
    }

    private val resultCache = object : LinkedHashMap<SearchCacheKey, SearchResponse>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SearchCacheKey, SearchResponse>?): Boolean = size > 24
    }

    fun clearCaches() {
        synchronized(queryVectorCache) { queryVectorCache.clear() }
        synchronized(resultCache) { resultCache.clear() }
    }

    suspend fun search(
        rawQuery: String,
        includeScreenshots: Boolean = false,
        droppedFilterKeys: Set<String> = emptySet(),
        maxResults: Int = DEFAULT_MAX_RESULTS
    ): SearchResponse = withContext(Dispatchers.IO) {
        val startMs = SystemClock.elapsedRealtime()
        val trimmed = rawQuery.trim()
        val revision = repository.libraryRevision.value
        val cacheKey = SearchCacheKey(
            normalizedQuery = trimmed.lowercase(Locale.US),
            includeScreenshots = includeScreenshots,
            droppedFilters = droppedFilterKeys,
            libraryRevision = revision
        )

        if (trimmed.isNotEmpty()) {
            synchronized(resultCache) {
                resultCache[cacheKey]?.let { cached ->
                    return@withContext cached
                }
            }
        }

        val people = repository.dao.getAllPeople()
        val places = repository.dao.getDistinctPlaces()
        val pendingPcCount = repository.dao.countPendingPcItems()
        val parsed = queryParser.parse(trimmed, people, places, droppedFilterKeys)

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

        // 1. Structured SQL candidate pre-filter (runs BEFORE FTS & vector Top-K)
        val onlyScreenshotsInt = if (parsed.explicitlyRequestsScreenshots) 1 else 0
        val includeScreenshotsInt = if (includeScreenshots || parsed.explicitlyRequestsScreenshots) 1 else 0
        val monthPattern = parsed.monthFilter?.let { "%02d".format(Locale.US, it) }

        var sqlCandidates = repository.dao.queryStructuredCandidates(
            mediaType = parsed.mediaTypeHint,
            onlyScreenshots = onlyScreenshotsInt,
            includeScreenshots = includeScreenshotsInt,
            yearPrefix = parsed.yearFilter?.toString(),
            monthPattern = monthPattern,
            placeLower = parsed.placeFilter?.lowercase(Locale.US)
        )

        if (parsed.solarPhases.isNotEmpty()) {
            sqlCandidates = sqlCandidates.filter { it.solarPhase in parsed.solarPhases }
        }

        val sqlCandidateMap = LinkedHashMap<Long, CandidateMediaRow>(sqlCandidates.size)
        for (row in sqlCandidates) {
            sqlCandidateMap[row.id] = row
        }

        // 2. Person-slot pre-filter intersection (and partial union fallback for Related results)
        var exactCandidateMap: Map<Long, CandidateMediaRow> = sqlCandidateMap
        var partialPersonMap: Map<Long, CandidateMediaRow> = emptyMap()
        if (parsed.personSlots.isNotEmpty() && sqlCandidateMap.isNotEmpty()) {
            var intersectedIds: Set<Long>? = null
            val unionIds = mutableSetOf<Long>()
            for (slot in parsed.personSlots) {
                val idsForSlot = repository.dao.getMediaIdsForAnyPerson(slot.matchedPersonIds.toList()).toSet()
                unionIds.addAll(idsForSlot)
                intersectedIds = if (intersectedIds == null) idsForSlot else (intersectedIds intersect idsForSlot)
            }
            val strictIds = intersectedIds.orEmpty()
            exactCandidateMap = sqlCandidateMap.filterKeys { it in strictIds }
            if (parsed.personSlots.size > 1) {
                val partialIds = unionIds - strictIds
                if (partialIds.isNotEmpty()) {
                    partialPersonMap = sqlCandidateMap.filterKeys { it in partialIds }
                }
            }
        }

        coroutineContext.ensureActive()

        // 3. Pure metadata fast path (skips embedding model, vector scans, and FTS entirely!)
        if (parsed.isPureMetadataQuery) {
            val topExactIds = exactCandidateMap.keys.take(maxResults)
            val topRelatedIds = if (topExactIds.size < maxResults && partialPersonMap.isNotEmpty()) {
                partialPersonMap.keys.take((maxResults - topExactIds.size).coerceAtMost(24))
            } else emptyList()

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
                relatedScored = topRelatedIds.mapIndexed { idx, id ->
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
                },
                pendingPcCount = pendingPcCount,
                elapsedMs = elapsed,
                usedFastMetadataPath = true,
                usedVectorRanking = false,
                candidatePoolSize = exactCandidateMap.size
            )
            synchronized(resultCache) { resultCache[cacheKey] = response }
            return@withContext response
        }

        // 4. Candidate-scoped FTS5/FTS4 lexical search
        val primaryTerms = parsed.semanticTerms
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.length >= 2 }
            .distinct()
        val ftsTerms = (parsed.semanticTerms + parsed.expandedActionHints).distinct()
        val scopeCandidateIds = if (parsed.hasStructuredFilters) exactCandidateMap.keys else null

        val ftsHitsByMedia = LinkedHashMap<Long, FtsHit>()
        if (ftsTerms.isNotEmpty() && exactCandidateMap.isNotEmpty()) {
            val rawHits = repository.ftsManager.search(
                rawTerms = ftsTerms,
                limit = 400,
                candidateIds = scopeCandidateIds
            )
            for (hit in rawHits) {
                if (hit.mediaId !in exactCandidateMap) continue
                val existing = ftsHitsByMedia[hit.mediaId]
                if (existing == null || hit.bm25Score < existing.bm25Score) {
                    ftsHitsByMedia[hit.mediaId] = hit
                }
            }
        }

        coroutineContext.ensureActive()

        // 5. Candidate-scoped semantic vector scoring (runs ONLY inside exactCandidateMap)
        val vectorMatches = mutableMapOf<Long, VectorHit>()
        var usedVectorRanking = false
        if (primaryTerms.isNotEmpty() && exactCandidateMap.isNotEmpty()) {
            val semanticQueryText = primaryTerms.joinToString(" ")
            val queryVec = resolveQueryVector(semanticQueryText)
            if (queryVec != null && queryVec.isNotEmpty()) {
                usedVectorRanking = true
                scoreVectorsWithinCandidates(
                    queryVec = queryVec,
                    candidateIds = exactCandidateMap.keys,
                    hasStructuredFilters = parsed.hasStructuredFilters,
                    outMap = vectorMatches
                )
            }
        }

        coroutineContext.ensureActive()

        // 6. Build bounded evaluation shortlist (never hydrating all 20,000 items!)
        val shortlistIds = LinkedHashSet<Long>()
        shortlistIds.addAll(ftsHitsByMedia.keys)
        vectorMatches.entries
            .sortedByDescending { it.value.similarity }
            .take(VECTOR_SHORTLIST_LIMIT)
            .forEach { shortlistIds.add(it.key) }

        // If structured filters narrowed pool tightly (<= 200 items), also inspect remaining candidates
        // for substring/label/note coverage (handles hyphenated or short words FTS might miss)
        if (exactCandidateMap.size <= 200) {
            shortlistIds.addAll(exactCandidateMap.keys)
        }

        val shortlistList = shortlistIds.take(EVALUATION_SHORTLIST_CAP)

        // Batch-load moments & memory notes ONLY for the shortlist
        val momentsByMedia = if (shortlistList.isNotEmpty()) {
            shortlistList.chunked(500).flatMap { repository.dao.getMomentsForMediaIds(it) }.groupBy { it.mediaId }
        } else emptyMap()

        val shortlistHashes = shortlistList.mapNotNull { exactCandidateMap[it]?.fileHash }.distinct()
        val notesByHash = if (shortlistHashes.isNotEmpty()) {
            shortlistHashes.chunked(500).flatMap { repository.dao.getMemoryNotesForHashes(it) }.associateBy { it.fileHash }
        } else emptyMap()

        // 7. Score every shortlisted candidate and enforce strict Exact vs Related separation
        val exactScored = mutableListOf<ScoredCandidate>()
        val relatedScored = mutableListOf<ScoredCandidate>()

        for (mediaId in shortlistList) {
            val row = exactCandidateMap[mediaId] ?: continue
            val fts = ftsHitsByMedia[mediaId]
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

            val matchedPrimaryCount = primaryTerms.count { term -> fullSearchableText.contains(term) }
            val matchedSynonymCount = parsed.expandedActionHints.count { hint ->
                fullSearchableText.contains(hint.lowercase(Locale.US))
            }

            val vecSim = vec?.similarity ?: 0f
            val matchedTranscript = (fts?.matchedTranscript == true) ||
                moments.any { m ->
                    val t = m.transcript.orEmpty().lowercase(Locale.US)
                    t.isNotBlank() && primaryTerms.any { t.contains(it) }
                }
            val matchedOcr = (fts?.matchedOcr == true) || primaryTerms.any { ocrLower.contains(it) }
            val matchedNote = (fts?.matchedNote == true) || primaryTerms.any { noteLower.contains(it) }
            val matchedScene = (fts?.matchedSceneOrLabels == true) ||
                primaryTerms.any { sceneLower.contains(it) || labelsLower.contains(it) }
            val matchedScreenshot = parsed.explicitlyRequestsScreenshots && row.isScreenshot

            // Skip completely unrelated candidates
            val hasAnySignal = matchedPrimaryCount > 0 ||
                matchedSynonymCount > 0 ||
                vecSim >= MIN_RELATED_VECTOR_SIM ||
                matchedScreenshot ||
                (primaryTerms.isEmpty() && parsed.hasStructuredFilters)
            if (!hasAnySignal) continue

            // Strict Exact vs Related rule (fixes Bug 2: partial single-word match never pollutes Exact results)
            val isExact = when {
                primaryTerms.isEmpty() -> true
                primaryTerms.size == 1 ->
                    matchedPrimaryCount == 1 || vecSim >= SINGLE_TERM_VECTOR_EXACT_SIM
                else ->
                    matchedPrimaryCount == primaryTerms.size ||
                        (vecSim >= MULTI_TERM_VECTOR_EXACT_SIM && (matchedPrimaryCount >= 1 || fullSearchableText.isBlank()))
            }

            // Pick best video moment ID if any moment specifically matched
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

            // Composite ranking score: prioritize lexical term coverage over pure vector-only noise
            val coverageRatio = if (primaryTerms.isEmpty()) 1.0 else matchedPrimaryCount.toDouble() / primaryTerms.size.toDouble()
            val ftsBonus = if (fts != null) 2.5 / (1.0 + kotlin.math.abs(fts.bm25Score).coerceAtMost(20.0) * 0.1) else 0.0
            val vectorWeight = if (primaryTerms.isNotEmpty() && matchedPrimaryCount == 0 && fullSearchableText.isNotBlank()) {
                5.5
            } else {
                7.0
            }
            val vectorBonus = if (vecSim > 0f) vecSim * vectorWeight else 0.0
            val fieldBonus = (if (matchedTranscript) 2.2 else 0.0) +
                (if (matchedNote) 1.8 else 0.0) +
                (if (matchedScene) 1.5 else 0.0) +
                (if (matchedOcr) 1.2 else 0.0) +
                (if (matchedScreenshot) 1.5 else 0.0) +
                (if (matchedSynonymCount > 0) 0.8 else 0.0)
            val structuredBonus = (parsed.personSlots.size * 1.5) +
                (if (parsed.placeFilter != null) 1.0 else 0.0) +
                (if (parsed.yearFilter != null) 0.5 else 0.0)
            val totalScore = (coverageRatio * 10.0) + ftsBonus + vectorBonus + fieldBonus + structuredBonus

            val scored = ScoredCandidate(
                mediaId = mediaId,
                score = totalScore,
                isExact = isExact,
                vectorSim = vecSim,
                ftsMatchedTerms = matchedPrimaryCount,
                totalPrimaryTerms = primaryTerms.size,
                bestMomentId = bestMomentId,
                matchedTranscript = matchedTranscript,
                matchedOcr = matchedOcr,
                matchedNote = matchedNote,
                matchedScene = matchedScene,
                matchedScreenshot = matchedScreenshot
            )
            if (isExact) exactScored.add(scored) else relatedScored.add(scored)
        }

        // If multi-person query had 0 exact intersection, add partial-person items as Related
        if (exactScored.isEmpty() && partialPersonMap.isNotEmpty()) {
            partialPersonMap.keys.take(16).forEachIndexed { idx, id ->
                relatedScored.add(
                    ScoredCandidate(
                        mediaId = id,
                        score = 3.0 - idx * 0.01,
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
            candidatePoolSize = exactCandidateMap.size
        )

        synchronized(resultCache) { resultCache[cacheKey] = response }
        response
    }

    private suspend fun resolveQueryVector(semanticQuery: String): FloatArray? {
        val key = semanticQuery.lowercase(Locale.US)
        synchronized(queryVectorCache) {
            queryVectorCache[key]?.let { return it }
        }
        val computed = when {
            queryVectorProvider != null -> queryVectorProvider.invoke(semanticQuery)
            embeddingEngine != null && embeddingEngine.isModelReady() -> embeddingEngine.embedSearchQuery(semanticQuery)
            else -> null
        }
        if (computed != null && computed.isNotEmpty()) {
            synchronized(queryVectorCache) { queryVectorCache[key] = computed }
        }
        return computed
    }

    private suspend fun scoreVectorsWithinCandidates(
        queryVec: FloatArray,
        candidateIds: Set<Long>,
        hasStructuredFilters: Boolean,
        outMap: MutableMap<Long, VectorHit>
    ) {
        if (hasStructuredFilters || candidateIds.size <= CANDIDATE_DIRECT_VECTOR_LIMIT) {
            // Direct candidate-scoped vector fetch (guarantees zero global Top-K truncation!)
            for (chunk in candidateIds.chunked(500)) {
                coroutineContext.ensureActive()
                val embeddings = repository.dao.getEmbeddingsForMediaIds(
                    mediaIds = chunk,
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION
                )
                for (emb in embeddings) {
                    val vec = EmbeddingGemmaEngine.bytesToFloatArray(emb.vectorBlob)
                    if (vec.isEmpty()) continue
                    val sim = EmbeddingGemmaEngine.cosineSimilarityMrl(queryVec, vec)
                    if (sim < MIN_RELATED_VECTOR_SIM) continue
                    val prev = outMap[emb.mediaId]
                    if (prev == null || sim > prev.similarity) {
                        outMap[emb.mediaId] = VectorHit(sim, emb.momentId)
                    }
                }
            }
        } else {
            // Keyset-paged scan for huge unfiltered 5,000–20,000 libraries (bounded memory)
            var lastId = 0L
            while (true) {
                coroutineContext.ensureActive()
                val page = repository.dao.getEligibleEmbeddingsAfterId(
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                    lastSeenId = lastId,
                    limit = 500
                )
                if (page.isEmpty()) break
                for (emb in page) {
                    lastId = emb.id
                    if (emb.mediaId !in candidateIds) continue
                    val vec = EmbeddingGemmaEngine.bytesToFloatArray(emb.vectorBlob)
                    if (vec.isEmpty()) continue
                    val sim = EmbeddingGemmaEngine.cosineSimilarityMrl(queryVec, vec)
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

    private suspend fun hydrateAndAssemble(
        parsed: ParsedQuery,
        people: List<PersonEntity>,
        exactScored: List<ScoredCandidate>,
        relatedScored: List<ScoredCandidate>,
        pendingPcCount: Int,
        elapsedMs: Long,
        usedFastMetadataPath: Boolean,
        usedVectorRanking: Boolean,
        candidatePoolSize: Int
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
                candidatePoolSize = candidatePoolSize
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
                val matchedNames = parsed.personSlots.map { it.label }.take(2)
                reasons.add(matchedNames.joinToString(" & "))
            }
            if (sc.matchedScreenshot) reasons.add("Screenshot")
            if (snippet != null) {
                reasons.add(snippet)
            } else {
                if (sc.matchedTranscript) reasons.add("Spoken quote")
                if (sc.matchedNote) reasons.add("Memory note")
                if (sc.matchedOcr) reasons.add("Text in photo")
                if (sc.matchedScene) reasons.add("Scene match")
                else if (sc.vectorSim >= MIN_RELATED_VECTOR_SIM) reasons.add("Visual match")
            }
            if (parsed.placeFilter != null && !item?.placeName.isNullOrBlank()) {
                reasons.add(item!!.placeName!!)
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
            candidatePoolSize = candidatePoolSize
        )
    }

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
        val matchedScreenshot: Boolean
    )

    companion object {
        const val DEFAULT_MAX_RESULTS = 60
        private const val CANDIDATE_DIRECT_VECTOR_LIMIT = 4000
        private const val VECTOR_SHORTLIST_LIMIT = 120
        private const val EVALUATION_SHORTLIST_CAP = 260
        private const val MIN_RELATED_VECTOR_SIM = 0.22f
        private const val SINGLE_TERM_VECTOR_EXACT_SIM = 0.30f
        private const val MULTI_TERM_VECTOR_EXACT_SIM = 0.36f

        fun formatTimestamp(seconds: Double): String {
            val totalSec = seconds.toInt().coerceAtLeast(0)
            val mins = totalSec / 60
            val secs = totalSec % 60
            return "%02d:%02d".format(Locale.US, mins, secs)
        }
    }
}
