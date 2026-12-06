package com.example.search

import com.example.ai.EmbeddingGemmaEngine
import com.example.data.db.FaceEntity
import com.example.data.db.FtsIndexManager
import com.example.data.db.GalleryDao
import com.example.data.db.PersonEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoSegmentEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class SearchEvidence(
    val heardQuote: String? = null,
    val heardAtSec: Double? = null,
    val seenPeopleLabels: List<String> = emptyList(),
    val seenAtSec: Double? = null,
    val matchedPlace: String? = null,
    val matchedSolar: String? = null,
    val matchedVisualOrNote: String? = null,
    val matchConfidencePct: Int? = null
)

data class SearchResultCard(
    val timelineItem: TimelineMediaItem,
    val score: Double,
    val bestTimestampSec: Double?,
    val evidence: SearchEvidence,
    val burstCount: Int = 1,
    val burstSiblings: List<TimelineMediaItem> = emptyList(),
    val isPartialMatch: Boolean = false,
    val partialExplanation: String? = null
)

data class SearchResponse(
    val parsedQuery: ParsedQuery,
    val results: List<SearchResultCard>,
    val partialBanner: String?,
    val weakRemovalSuggestions: List<Pair<String, String>>, // (filterKey, displayLabel)
    val pendingIndexCount: Int
)

/**
 * Multi-signal hybrid search ranker fusing SQLite FTS5 BM25 (sorted ASC, converted to RRF ranks)
 * with exact people/relationship matching, GPS locality, NOAA solar lighting, media type,
 * year/month constraints, screenshot filtering, burst-shot collapsing, and strict separate
 * seen-vs-heard video evidence — using batched SQLite queries to avoid N+1 stalls.
 */
class HybridRanker(
    private val dao: GalleryDao,
    private val ftsManager: FtsIndexManager,
    private val queryParser: QueryParser = QueryParser(),
    private val embeddingEngine: EmbeddingGemmaEngine? = null
) {
    private val rrfK = 60.0
    private val minVectorCosine = 0.24f

    companion object {
        private const val VECTOR_PAGE_SIZE = 500
        private const val TOP_VECTOR_RESULTS = 80
    }

    suspend fun search(
        rawQuery: String,
        activeTimeline: List<TimelineMediaItem>,
        includeScreenshots: Boolean,
        droppedFilterKeys: Set<String> = emptySet(),
        queryVectorOverride: FloatArray? = null
    ): SearchResponse = withContext(Dispatchers.IO) {
        val people = dao.getAllPeople()
        val places = dao.getDistinctPlaces()
        val parsed = queryParser.parse(rawQuery, people, places, droppedFilterKeys)
        val pendingCount = activeTimeline.count { it.item?.indexTier == "pending_pc_sync" }

        if (parsed.rawQuery.isBlank()) {
            return@withContext SearchResponse(parsed, emptyList(), null, emptyList(), pendingCount)
        }

        val activeByMediaId = activeTimeline
            .filter { it.item != null }
            .groupBy { it.item!!.id }
        if (activeByMediaId.isEmpty()) {
            return@withContext SearchResponse(parsed, emptyList(), null, emptyList(), pendingCount)
        }

        val peopleById = people.associateBy { it.id }

        // 1. FTS search (exact semantic terms first, plus weaker expanded action hints)
        val primaryFtsHits = ftsManager.search(parsed.semanticTerms, limit = 500)
        val expandedFtsHits = if (parsed.expandedActionHints.isNotEmpty()) {
            ftsManager.search(parsed.expandedActionHints, limit = 250)
        } else {
            emptyList()
        }

        val ftsRankByMedia = mutableMapOf<Long, Double>()
        val bestTranscriptSegmentByMedia = mutableMapOf<Long, Long>()
        val ftsMatchedNote = mutableSetOf<Long>()
        val ftsMatchedVisual = mutableSetOf<Long>()

        primaryFtsHits.forEachIndexed { index, hit ->
            if (hit.mediaId !in activeByMediaId) return@forEachIndexed
            val rrf = 1.0 / (rrfK + index + 1)
            val boost = if (hit.matchedTranscript) 1.35 else 1.0
            val existing = ftsRankByMedia[hit.mediaId] ?: 0.0
            ftsRankByMedia[hit.mediaId] = maxOf(existing, rrf * boost)
            if (hit.matchedTranscript && hit.segmentId != null && hit.mediaId !in bestTranscriptSegmentByMedia) {
                bestTranscriptSegmentByMedia[hit.mediaId] = hit.segmentId
            }
            if (hit.matchedNote) ftsMatchedNote.add(hit.mediaId)
            if (hit.matchedCaptionOrLabels) ftsMatchedVisual.add(hit.mediaId)
        }

        expandedFtsHits.forEachIndexed { index, hit ->
            if (hit.mediaId !in activeByMediaId) return@forEachIndexed
            val rrf = 0.55 / (rrfK + index + 1)
            val existing = ftsRankByMedia[hit.mediaId] ?: 0.0
            ftsRankByMedia[hit.mediaId] = maxOf(existing, rrf)
            if (hit.matchedCaptionOrLabels) ftsMatchedVisual.add(hit.mediaId)
        }

        val effectiveIncludeScreenshots = includeScreenshots || parsed.explicitlyRequestsScreenshots

        // 2. Multimodal Vector Search (keyset-paginated, filtering hidden screenshots BEFORE Top-K truncation)
        val vectorRrfByMedia = mutableMapOf<Long, Double>()
        val vectorBestCosineByMedia = mutableMapOf<Long, Float>()
        val vectorBestSegmentByMedia = mutableMapOf<Long, Long>()

        val queryVec = queryVectorOverride ?: if (embeddingEngine?.isModelReady() == true) {
            try {
                embeddingEngine.embedSearchQuery(parsed.rawQuery)
            } catch (_: Throwable) {
                null
            }
        } else null

        if (queryVec != null && queryVec.isNotEmpty()) {
            val bestPerMedia = mutableMapOf<Long, Pair<Long?, Float>>()
            var dynamicCutoff = minVectorCosine
            var lastSeenId = 0L
            while (true) {
                val page = dao.getEligibleEmbeddingsAfterId(
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                    lastSeenId = lastSeenId,
                    limit = VECTOR_PAGE_SIZE
                )
                if (page.isEmpty()) break
                lastSeenId = page.last().id
                for (emb in page) {
                    val mediaCopies = activeByMediaId[emb.mediaId] ?: continue
                    val mediaItem = mediaCopies.firstOrNull()?.item ?: continue
                    // Filter out hidden screenshots BEFORE Top-K truncation so screenshots never crowd out real photos
                    if (mediaItem.isScreenshot && !effectiveIncludeScreenshots) continue
                    if (!EmbeddingGemmaEngine.isCompatibleModel(emb.modelId, emb.modelRevision)) continue
                    val vec = EmbeddingGemmaEngine.bytesToFloatArray(emb.vectorBlob)
                    val sim = EmbeddingGemmaEngine.cosineSimilarityMrl(queryVec, vec)
                    if (sim >= dynamicCutoff) {
                        val prev = bestPerMedia[emb.mediaId]
                        if (prev == null || sim > prev.second) {
                            bestPerMedia[emb.mediaId] = emb.segmentId to sim
                        }
                    }
                }
                // Keep memory strictly bounded while remaining mathematically exact for Top-K
                if (bestPerMedia.size > TOP_VECTOR_RESULTS * 3) {
                    val topK = bestPerMedia.entries
                        .sortedByDescending { it.value.second }
                        .take(TOP_VECTOR_RESULTS)
                    bestPerMedia.clear()
                    topK.forEach { bestPerMedia[it.key] = it.value }
                    val floor = topK.lastOrNull()?.value?.second ?: minVectorCosine
                    if (floor > dynamicCutoff) dynamicCutoff = floor
                }
                if (page.size < VECTOR_PAGE_SIZE) break
            }
            bestPerMedia.entries
                .sortedByDescending { it.value.second }
                .take(TOP_VECTOR_RESULTS)
                .forEachIndexed { index, (mediaId, pair) ->
                    val (segId, sim) = pair
                    vectorRrfByMedia[mediaId] = 1.0 / (rrfK + index + 1)
                    vectorBestCosineByMedia[mediaId] = sim
                    if (segId != null) vectorBestSegmentByMedia[mediaId] = segId
                }
        }

        // 3. Batch-load faces & video segments in chunks of 900 to eliminate N+1 DB round trips (Audit1 #17)
        val allMediaIds = activeByMediaId.keys.toList()
        val facesByMedia = mutableMapOf<Long, MutableList<FaceEntity>>()
        val segmentsByMedia = mutableMapOf<Long, MutableList<VideoSegmentEntity>>()
        for (chunk in allMediaIds.chunked(900)) {
            dao.getFacesForMediaIds(chunk).forEach { face ->
                facesByMedia.getOrPut(face.mediaId) { mutableListOf() }.add(face)
            }
            dao.getSegmentsForMediaIds(chunk).forEach { seg ->
                segmentsByMedia.getOrPut(seg.mediaId) { mutableListOf() }.add(seg)
            }
        }

        val scored = mutableListOf<SearchResultCard>()

        for ((mediaId, copies) in activeByMediaId) {
            val representative = copies.first()
            val item = representative.item ?: continue
            // Honor screenshot exclusion consistently across ALL query shapes (including person-only queries)
            if (item.isScreenshot && !effectiveIncludeScreenshots) {
                continue
            }

            val faces = facesByMedia[mediaId].orEmpty()
            val segments = segmentsByMedia[mediaId].orEmpty()
            val mediaPersonIds = faces.mapNotNull { it.personId }.toSet()

            // Evaluate each signal
            val ftsScore = ftsRankByMedia[mediaId] ?: 0.0
            val vectorRrfScore = vectorRrfByMedia[mediaId] ?: 0.0
            val vectorCosine = vectorBestCosineByMedia[mediaId] ?: 0f
            val matchedSlots = parsed.personSlots.count { slot ->
                slot.matchedPersonIds.any { it in mediaPersonIds }
            }
            val allPeopleMatched = parsed.personSlots.isEmpty() || matchedSlots == parsed.personSlots.size

            val placeMatches = parsed.placeFilter == null ||
                matchesPlaceField(item.placeName, parsed.placeFilter) ||
                matchesPlaceField(item.placeAdmin, parsed.placeFilter) ||
                matchesPlaceField(item.placeCountry, parsed.placeFilter)

            val solarMatches = parsed.solarPhases.isEmpty() || item.solarPhase in parsed.solarPhases
            val mediaTypeMatches = parsed.mediaTypeHint == null || item.mediaType == parsed.mediaTypeHint

            val dateRef = item.capturedAtUtc ?: item.captureDateOnly ?: ""
            val yearMatches = parsed.yearFilter == null || dateRef.startsWith("${parsed.yearFilter}")
            // Synthetic album_year dates ("YYYY-01-01") do not carry a real month — never falsely match January!
            val hasReliableMonth = item.captureTimeSource != "album_year" &&
                item.captureTimeSource != "album_year_approx" &&
                dateRef.length >= 7
            val monthMatches = parsed.monthFilter == null ||
                (hasReliableMonth && dateRef.substring(5, 7).toIntOrNull() == parsed.monthFilter)

            // Compute direct word-boundary overlap across ALL active copies (albums, filenames, OCR, notes, transcripts)
            val combinedText = buildString {
                append(item.visualLabels).append(' ')
                append(item.moodTags).append(' ')
                append(item.ocrText).append(' ')
                append(item.caption.orEmpty()).append(' ')
                append(representative.noteBody.orEmpty()).append(' ')
                append(item.placeName.orEmpty()).append(' ')
                copies.forEach { c ->
                    append(c.copy.album).append(' ')
                    append(c.copy.displayName).append(' ')
                }
                segments.forEach { append(it.transcript.orEmpty()).append(' ') }
            }.lowercase()
            val combinedTokens = QueryParser.tokenize(combinedText).toSet()
            val directTermHits = parsed.semanticTerms.count { matchesSemanticTerm(combinedText, combinedTokens, it) }
            val hasSemanticMatch = ftsScore > 0.0 || directTermHits > 0 || vectorRrfScore > 0.0

            // Require at least one concrete positive signal so unrelated photos NEVER flood results
            val hasAnyPositiveEvidence = (parsed.personSlots.isNotEmpty() && matchedSlots > 0) ||
                (parsed.placeFilter != null && placeMatches) ||
                (parsed.solarPhases.isNotEmpty() && solarMatches) ||
                (parsed.semanticTerms.isNotEmpty() && hasSemanticMatch) ||
                (vectorRrfScore > 0.0) ||
                (parsed.yearFilter != null && yearMatches) ||
                (parsed.monthFilter != null && monthMatches) ||
                (parsed.mediaTypeHint != null && mediaTypeMatches && parsed.semanticTerms.isEmpty() && parsed.personSlots.isEmpty())

            if (!hasAnyPositiveEvidence) continue

            // Reject items that match ONLY a generic filter when user asked for specific semantic terms or people
            val namedEvidenceCount = (if (matchedSlots > 0) 1 else 0) +
                (if (hasSemanticMatch) 1 else 0) +
                (if (parsed.placeFilter != null && placeMatches) 1 else 0)
            if ((parsed.semanticTerms.isNotEmpty() || parsed.personSlots.isNotEmpty()) && namedEvidenceCount == 0) {
                continue
            }

            // Weighted hybrid RRF score (fusing SQLite FTS BM25 + EmbeddingGemma 2 740M vector similarity)
            var totalScore = 0.0
            totalScore += ftsScore * 55.0
            totalScore += vectorRrfScore * 52.0 + (if (vectorCosine >= 0.35f) vectorCosine * 0.45 else 0.0)
            if (directTermHits > 0) totalScore += (directTermHits.toDouble() / parsed.semanticTerms.size.coerceAtLeast(1)) * 0.45
            if (parsed.personSlots.isNotEmpty()) {
                totalScore += if (allPeopleMatched) 0.90 else (matchedSlots.toDouble() / parsed.personSlots.size) * 0.45
            }
            if (parsed.placeFilter != null && placeMatches) totalScore += 0.55
            if (parsed.solarPhases.isNotEmpty() && solarMatches) totalScore += 0.35
            if (parsed.mediaTypeHint != null && mediaTypeMatches) totalScore += 0.25
            if (parsed.yearFilter != null && yearMatches) totalScore += 0.25
            if (parsed.monthFilter != null && monthMatches) totalScore += 0.20
            if (item.isScreenshot && !parsed.explicitlyRequestsScreenshots) totalScore -= 0.40

            // Enforce ALL explicit user constraints so mismatches are NEVER labeled exact matches (F28)
            val missingConstraints = mutableListOf<String>()
            if (!allPeopleMatched) missingConstraints.add("some people")
            if (parsed.placeFilter != null && !placeMatches) {
                missingConstraints.add(if (item.placeName.isNullOrBlank()) "location unknown" else "different place")
            }
            if (parsed.solarPhases.isNotEmpty() && !solarMatches) {
                missingConstraints.add(if (item.solarPhase == "unknown") "lighting unknown" else "different lighting")
            }
            if (parsed.mediaTypeHint != null && !mediaTypeMatches) {
                missingConstraints.add(if (parsed.mediaTypeHint == "video") "photo, not video" else "video, not photo")
                totalScore -= 0.35
            }
            if (parsed.yearFilter != null && !yearMatches) {
                missingConstraints.add(if (dateRef.isBlank()) "year unknown" else "different year")
                totalScore -= 0.30
            }
            if (parsed.monthFilter != null && !monthMatches) {
                missingConstraints.add(if (!hasReliableMonth) "month unknown" else "different month")
                totalScore -= 0.25
            }
            if (parsed.semanticTerms.isNotEmpty() && !hasSemanticMatch) {
                missingConstraints.add("scene wording")
            }

            val isPartial = missingConstraints.isNotEmpty()
            // Anti-junk rule: suppress weak partials that don't have at least 1 strong named match
            if (isPartial && totalScore < 0.45) continue

            // Build separate SEEN vs HEARD evidence for videos (never fabricating speaker identity!)
            val matchedSegment = selectBestTranscriptSegment(
                segments = segments,
                ftsSegmentId = bestTranscriptSegmentByMedia[mediaId],
                semanticTerms = parsed.semanticTerms
            )
            val vectorMatchedSegment = vectorBestSegmentByMedia[mediaId]?.let { segId ->
                segments.firstOrNull { it.id == segId }
            }
            val seenFaceInfo = findBestSeenFaceInfo(faces, segments, peopleById, parsed)

            val seenNames = faces.mapNotNull { f ->
                f.personId?.let { peopleById[it] }?.takeIf { !it.isIgnored }?.displayName
            }.distinct()

            val bestTimestampSec = matchedSegment?.startSec
                ?: vectorMatchedSegment?.startSec
                ?: seenFaceInfo.second

            val visualSnippet = when {
                mediaId in ftsMatchedNote && !representative.noteBody.isNullOrBlank() ->
                    "Note: ${representative.noteBody.take(48)}"
                item.ocrText.isNotBlank() && parsed.semanticTerms.any { matchesTextField(item.ocrText, it) } ->
                    "Text in photo: ${item.ocrText.take(48)}"
                item.moodTags.isNotBlank() && parsed.semanticTerms.any { matchesTextField(item.moodTags, it) } ->
                    "Expression: ${item.moodTags}"
                !item.caption.isNullOrBlank() && parsed.semanticTerms.any { matchesTextField(item.caption, it) } ->
                    item.caption.take(52)
                item.visualLabels.isNotBlank() && parsed.semanticTerms.any { matchesTextField(item.visualLabels, it) } ->
                    "Visual: ${item.visualLabels.split(",").take(3).joinToString(", ")}"
                vectorCosine >= minVectorCosine ->
                    "Smart match (${(vectorCosine * 100).toInt()}%)"
                else -> null
            }

            val evidence = SearchEvidence(
                heardQuote = matchedSegment?.transcript,
                heardAtSec = matchedSegment?.startSec,
                seenPeopleLabels = seenNames,
                seenAtSec = seenFaceInfo.second,
                matchedPlace = item.placeName?.takeIf { it.isNotBlank() },
                matchedSolar = item.solarPhase.takeIf { it != "unknown" },
                matchedVisualOrNote = visualSnippet,
                matchConfidencePct = if (vectorCosine >= minVectorCosine) (vectorCosine * 100).toInt() else null
            )

            val partialExplanation = if (isPartial) {
                val positives = buildList {
                    if (seenNames.isNotEmpty()) add(seenNames.joinToString(", "))
                    if (visualSnippet != null) add(visualSnippet)
                    if (matchedSegment?.transcript != null) add("\"${matchedSegment.transcript.take(28)}\"")
                }.joinToString(" · ")
                val missing = missingConstraints.joinToString(", ")
                if (positives.isNotBlank()) "Showing: $positives ($missing)" else "Partial match ($missing)"
            } else null

            scored.add(
                SearchResultCard(
                    timelineItem = representative,
                    score = totalScore,
                    bestTimestampSec = bestTimestampSec,
                    evidence = evidence,
                    isPartialMatch = isPartial,
                    partialExplanation = partialExplanation
                )
            )
        }

        // Sort highest score first (exact matches naturally outrank partials)
        val sorted = scored.sortedWith(
            compareBy<SearchResultCard> { it.isPartialMatch }
                .thenByDescending { it.score }
        )

        // Collapse burst shots sharing a burst_group_id into 1 representative card with burstCount
        val collapsed = collapseBursts(sorted)

        val exactCount = collapsed.count { !it.isPartialMatch }
        val partialBanner = if (exactCount == 0 && collapsed.isNotEmpty()) {
            collapsed.first().partialExplanation
        } else null

        val weakRemovals = if (exactCount == 0) {
            buildList {
                parsed.placeFilter?.let { add("place:${it.lowercase()}" to "Try removing \"$it\"") }
                parsed.solarLabel?.let { add("solar" to "Try removing \"$it\"") }
                parsed.yearFilter?.let { add("year" to "Try removing \"$it\"") }
                parsed.monthFilter?.let { add("month" to "Try removing month filter") }
                parsed.mediaTypeHint?.let { add("media_type" to "Include photos & videos") }
            }
        } else emptyList()

        return@withContext SearchResponse(
            parsedQuery = parsed,
            results = collapsed,
            partialBanner = partialBanner,
            weakRemovalSuggestions = weakRemovals,
            pendingIndexCount = pendingCount
        )
    }

    private fun matchesPlaceField(field: String?, filter: String): Boolean {
        if (field.isNullOrBlank()) return false
        if (field.equals(filter, ignoreCase = true)) return true
        val fieldTokens = QueryParser.tokenize(field).map { it.lowercase() }
        val filterTokens = QueryParser.tokenize(filter).map { it.lowercase() }
        if (filterTokens.isEmpty() || filterTokens.size > fieldTokens.size) return false
        for (start in 0..(fieldTokens.size - filterTokens.size)) {
            if ((filterTokens.indices).all { k -> fieldTokens[start + k] == filterTokens[k] }) {
                return true
            }
        }
        return false
    }

    private fun matchesTextField(field: String, term: String): Boolean {
        val lowerField = field.lowercase()
        val tokens = QueryParser.tokenize(lowerField).toSet()
        return matchesSemanticTerm(lowerField, tokens, term)
    }

    /**
     * Word-boundary semantic matcher so short ASCII words like "art" NEVER falsely match "party",
     * while preserving exact tokens, multi-word phrases, Devanagari/non-ASCII inflections, and >= 5-char prefixes.
     */
    private fun matchesSemanticTerm(combinedText: String, combinedTokens: Set<String>, term: String): Boolean {
        val lower = term.lowercase().trim()
        if (lower.isEmpty()) return false
        if (lower in combinedTokens) return true
        val termTokens = QueryParser.tokenize(lower)
        if (termTokens.size > 1) {
            return termTokens.all { it in combinedTokens } && combinedText.contains(lower)
        }
        val isAscii = lower.all { it.code < 128 }
        return if (!isAscii) {
            combinedTokens.any { it.contains(lower) }
        } else if (lower.length >= 5) {
            combinedTokens.any { it.startsWith(lower) }
        } else {
            false
        }
    }

    private fun selectBestTranscriptSegment(
        segments: List<VideoSegmentEntity>,
        ftsSegmentId: Long?,
        semanticTerms: List<String>
    ): VideoSegmentEntity? {
        if (ftsSegmentId != null) {
            segments.firstOrNull { it.id == ftsSegmentId && !it.transcript.isNullOrBlank() }?.let { return it }
        }
        if (semanticTerms.isEmpty()) return null
        val utterances = segments.filter { it.segmentType == "utterance" && !it.transcript.isNullOrBlank() }
        return utterances.maxByOrNull { seg ->
            val lower = seg.transcript.orEmpty().lowercase()
            val tokens = QueryParser.tokenize(lower).toSet()
            semanticTerms.count { matchesSemanticTerm(lower, tokens, it) }
        }?.takeIf { seg ->
            val lower = seg.transcript.orEmpty().lowercase()
            val tokens = QueryParser.tokenize(lower).toSet()
            semanticTerms.any { matchesSemanticTerm(lower, tokens, it) }
        }
    }

    private fun findBestSeenFaceInfo(
        faces: List<FaceEntity>,
        segments: List<VideoSegmentEntity>,
        peopleById: Map<Long, PersonEntity>,
        parsed: ParsedQuery
    ): Pair<String?, Double?> {
        val requestedIds = parsed.personSlots.flatMap { it.matchedPersonIds }.toSet()
        val visibleFaces = faces.filter { f ->
            val pid = f.personId ?: return@filter false
            val person = peopleById[pid] ?: return@filter false
            !person.isIgnored
        }
        val relevantFaces = if (requestedIds.isNotEmpty()) {
            visibleFaces.filter { it.personId in requestedIds }
        } else {
            visibleFaces
        }
        val segById = segments.associateBy { it.id }
        val timedFace = relevantFaces.firstOrNull { it.segmentId != null && segById[it.segmentId] != null }
        if (timedFace != null) {
            val name = timedFace.personId?.let { peopleById[it]?.displayName }
            val start = segById[timedFace.segmentId]?.startSec
            return name to start
        }
        val anyName = relevantFaces.firstOrNull()?.personId?.let { peopleById[it]?.displayName }
        return anyName to null
    }

    private fun collapseBursts(cards: List<SearchResultCard>): List<SearchResultCard> {
        val result = mutableListOf<SearchResultCard>()
        val burstBuckets = mutableMapOf<String, MutableList<SearchResultCard>>()
        val burstOrder = mutableListOf<Any>()

        for (card in cards) {
            val burstId = card.timelineItem.item?.burstGroupId
            if (burstId.isNullOrBlank()) {
                burstOrder.add(card)
            } else {
                if (burstId !in burstBuckets) {
                    burstBuckets[burstId] = mutableListOf()
                    burstOrder.add(burstId)
                }
                burstBuckets[burstId]!!.add(card)
            }
        }

        for (entry in burstOrder) {
            when (entry) {
                is SearchResultCard -> result.add(entry)
                is String -> {
                    val members = burstBuckets[entry].orEmpty()
                    if (members.isNotEmpty()) {
                        val top = members.first()
                        result.add(
                            top.copy(
                                burstCount = members.size,
                                burstSiblings = members.drop(1).map { it.timelineItem }
                            )
                        )
                    }
                }
            }
        }
        return result
    }
}
