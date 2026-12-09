package com.example.data.db

import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.search.FtsFuzzyAlgorithms
import com.example.search.IdentifierQueryClassifier

data class FtsHit(
    val mediaId: Long,
    val momentId: Long?,
    val bm25Score: Double,
    val matchedTranscript: Boolean,
    val matchedSceneOrLabels: Boolean,
    val matchedOcr: Boolean,
    val matchedNote: Boolean,
    val matchedPeople: Boolean,
    val matchedPlace: Boolean,
    val matchedAlbum: Boolean
)

data class FuzzyFtsHit(
    val mediaId: Long,
    val momentId: Long?,
    val tier: FtsFuzzyAlgorithms.MatchTier,
    val similarity: Double,
    val bm25Score: Double,
    val matchedKind: String, // "person" | "id"
    val matchedValue: String
)

/**
 * Atomic transactional FTS5/FTS4 index manager for fast 5,000–20,000-item offline lookup.
 * Maintains two synchronized virtual tables:
 * 1. `media_fts`: lexical BM25 index across scene descriptions, visual labels, OCR text, spoken quotes,
 *    manual captions, memory notes, people names/aliases, places, and album/file metadata.
 * 2. `media_fuzzy_fts`: specialized fuzzy inverted index storing exact person tokens, Indic phonetic
 *    keys, boundary-padded person trigrams, normalized ID codes, OCR-confusable canonical ID keys,
 *    and ID trigrams for O(log N) fuzzy person name and ID number retrieval.
 */
class FtsIndexManager(private val database: GalleryDatabase) {

    private fun isMissingFtsTableError(e: Exception): Boolean {
        val msg = e.message.orEmpty().lowercase()
        return msg.contains("no such table") && (msg.contains("media_fts") || msg.contains("media_fuzzy_fts"))
    }

    fun deleteAllForMedia(db: SupportSQLiteDatabase, mediaId: Long) {
        try {
            db.execSQL("DELETE FROM media_fts WHERE media_id = ?", arrayOf(mediaId))
        } catch (e: Exception) {
            if (!isMissingFtsTableError(e)) throw e
            GalleryDatabase.ensureFtsTable(db, database)
            db.execSQL("DELETE FROM media_fts WHERE media_id = ?", arrayOf(mediaId))
        }
        try {
            db.execSQL("DELETE FROM media_fuzzy_fts WHERE media_id = ?", arrayOf(mediaId))
        } catch (e: Exception) {
            if (!isMissingFtsTableError(e)) throw e
            GalleryDatabase.ensureFtsTable(db, database)
            db.execSQL("DELETE FROM media_fuzzy_fts WHERE media_id = ?", arrayOf(mediaId))
        }
    }

    fun replaceForMedia(
        db: SupportSQLiteDatabase,
        mediaId: Long,
        placeText: String,
        sceneText: String,
        visualLabelsText: String,
        ocrText: String,
        peopleText: String,
        memoryNoteText: String,
        albumText: String,
        moments: List<VideoMomentEntity>
    ) {
        val startedTx = !db.inTransaction()
        if (startedTx) db.beginTransaction()
        try {
            deleteAllForMedia(db, mediaId)
            db.execSQL(
                """
                INSERT INTO media_fts (
                    media_id, moment_id, place_text, scene_text, visual_labels_text,
                    ocr_text, transcript_text, people_text, memory_note_text, album_text
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    mediaId,
                    0L,
                    placeText,
                    sceneText,
                    visualLabelsText,
                    ocrText,
                    "",
                    peopleText,
                    memoryNoteText,
                    albumText
                )
            )
            val transcriptCombined = moments
                .mapNotNull { it.transcript?.takeIf { t -> t.isNotBlank() } }
                .joinToString(" ")
            val fuzzyDoc = FtsFuzzyAlgorithms.buildFuzzyIndexDocument(
                peopleText = peopleText,
                ocrText = ocrText,
                sceneText = sceneText,
                memoryNoteText = memoryNoteText,
                albumText = albumText,
                transcriptText = transcriptCombined
            )
            // Always store a 1:1 marker row in media_fuzzy_fts (even when token columns are empty)
            // so findMissingMediaIds() accurately distinguishes unindexed items from plain photos.
            db.execSQL(
                """
                INSERT INTO media_fuzzy_fts (
                    media_id, moment_id,
                    person_exact_tokens, person_phonetic_tokens, person_ngram_tokens,
                    id_exact_tokens, id_confusable_tokens, id_ngram_tokens
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    mediaId,
                    0L,
                    fuzzyDoc.personExactTokens,
                    fuzzyDoc.personPhoneticTokens,
                    fuzzyDoc.personNgramTokens,
                    fuzzyDoc.idExactTokens,
                    fuzzyDoc.idConfusableTokens,
                    fuzzyDoc.idNgramTokens
                )
            )
            for (moment in moments) {
                val mTranscript = moment.transcript.orEmpty()
                val mScene = moment.sceneCaption.orEmpty()
                val mLabels = moment.visualLabels.orEmpty()
                if (mTranscript.isBlank() && mScene.isBlank() && mLabels.isBlank()) continue
                db.execSQL(
                    """
                    INSERT INTO media_fts (
                        media_id, moment_id, place_text, scene_text, visual_labels_text,
                        ocr_text, transcript_text, people_text, memory_note_text, album_text
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    arrayOf<Any>(
                        mediaId,
                        moment.id,
                        placeText,
                        mScene.ifBlank { sceneText },
                        mLabels.ifBlank { visualLabelsText },
                        ocrText,
                        mTranscript,
                        peopleText,
                        memoryNoteText,
                        albumText
                    )
                )
            }
            if (startedTx) db.setTransactionSuccessful()
        } finally {
            if (startedTx) db.endTransaction()
        }
    }

    /**
     * Queries `media_fts` using BM25 ordering (most relevant first).
     * When [candidateIds] is non-null and small enough, restricts hits to that candidate set cleanly.
     */
    fun search(
        rawTerms: List<String>,
        limit: Int = 400,
        candidateIds: Set<Long>? = null
    ): List<FtsHit> {
        val safeLimit = limit.coerceIn(1, 1000)
        val sanitizedTokens = rawTerms
            .map { sanitizeFtsToken(it) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(24)
        if (sanitizedTokens.isEmpty()) return emptyList()

        val matchExpression = sanitizedTokens.joinToString(" OR ") { "$it*" }
        val db = database.openHelper.readableDatabase

        val sqlCandidateFilter = if (candidateIds != null && candidateIds.isNotEmpty() && candidateIds.size <= 400) {
            "AND media_id IN (${candidateIds.joinToString(",")})"
        } else ""
        val sqlFetchLimit = if (candidateIds != null && sqlCandidateFilter.isEmpty()) (safeLimit * 4).coerceAtMost(2500) else safeLimit

        val fts5Sql = """
            SELECT media_id, moment_id, bm25(media_fts) AS rank_score,
                   transcript_text, scene_text, visual_labels_text,
                   ocr_text, memory_note_text, people_text, place_text, album_text
            FROM media_fts
            WHERE media_fts MATCH ? $sqlCandidateFilter
            ORDER BY bm25(media_fts) ASC
            LIMIT ?
        """.trimIndent()

        val fts4Sql = """
            SELECT media_id, moment_id, -1.0 AS rank_score,
                   transcript_text, scene_text, visual_labels_text,
                   ocr_text, memory_note_text, people_text, place_text, album_text
            FROM media_fts
            WHERE media_fts MATCH ? $sqlCandidateFilter
            LIMIT ?
        """.trimIndent()

        fun executeQuery(sql: String, fetchLimit: Int, computeFallbackScore: Boolean): List<FtsHit> {
            val hits = mutableListOf<FtsHit>()
            val lowerTokens = sanitizedTokens.map { it.lowercase() }
            db.query(sql, arrayOf<Any>(matchExpression, fetchLimit)).use { cursor ->
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(0)
                    if (candidateIds != null && mediaId !in candidateIds) continue
                    val momentIdRaw = cursor.getLong(1)
                    val rawScore = cursor.getDouble(2)
                    val transcript = cursor.getString(3).orEmpty().lowercase()
                    val scene = cursor.getString(4).orEmpty().lowercase()
                    val labels = cursor.getString(5).orEmpty().lowercase()
                    val ocr = cursor.getString(6).orEmpty().lowercase()
                    val note = cursor.getString(7).orEmpty().lowercase()
                    val people = cursor.getString(8).orEmpty().lowercase()
                    val place = cursor.getString(9).orEmpty().lowercase()
                    val album = cursor.getString(10).orEmpty().lowercase()

                    val matchedTranscript = lowerTokens.any { transcript.contains(it) }
                    val matchedSceneOrLabels = lowerTokens.any { scene.contains(it) || labels.contains(it) }
                    val matchedOcr = lowerTokens.any { ocr.contains(it) }
                    val matchedNote = lowerTokens.any { note.contains(it) }
                    val matchedPeople = lowerTokens.any { people.contains(it) }
                    val matchedPlace = lowerTokens.any { place.contains(it) }
                    val matchedAlbum = lowerTokens.any { album.contains(it) }

                    val score = if (computeFallbackScore) {
                        val combined = "$transcript $scene $labels $ocr $note $people $place $album"
                        val coverage = lowerTokens.count { combined.contains(it) }
                        val fieldBonus = (if (matchedTranscript) 2.0 else 0.0) +
                            (if (matchedNote) 1.6 else 0.0) +
                            (if (matchedSceneOrLabels) 1.4 else 0.0) +
                            (if (matchedOcr) 1.2 else 0.0) +
                            (if (matchedPeople) 1.1 else 0.0) +
                            (if (matchedPlace) 1.1 else 0.0)
                        -(coverage * 2.5 + fieldBonus)
                    } else {
                        rawScore
                    }

                    hits.add(
                        FtsHit(
                            mediaId = mediaId,
                            momentId = if (momentIdRaw > 0L) momentIdRaw else null,
                            bm25Score = score,
                            matchedTranscript = matchedTranscript,
                            matchedSceneOrLabels = matchedSceneOrLabels,
                            matchedOcr = matchedOcr,
                            matchedNote = matchedNote,
                            matchedPeople = matchedPeople,
                            matchedPlace = matchedPlace,
                            matchedAlbum = matchedAlbum
                        )
                    )
                    if (!computeFallbackScore && hits.size >= safeLimit) break
                }
            }
            return if (computeFallbackScore) hits.sortedBy { it.bm25Score }.take(safeLimit) else hits
        }

        return try {
            if (database.isFts5Supported) {
                executeQuery(fts5Sql, sqlFetchLimit, computeFallbackScore = false)
            } else {
                executeQuery(fts4Sql, maxOf(sqlFetchLimit, 2000), computeFallbackScore = true)
            }
        } catch (e: Exception) {
            if (isMissingFtsTableError(e)) {
                try {
                    GalleryDatabase.ensureFtsTable(database.openHelper.writableDatabase, database)
                    return if (database.isFts5Supported) {
                        executeQuery(fts5Sql, sqlFetchLimit, computeFallbackScore = false)
                    } else {
                        executeQuery(fts4Sql, maxOf(sqlFetchLimit, 2000), computeFallbackScore = true)
                    }
                } catch (healErr: Exception) {
                    Log.w("FtsIndexManager", "FTS table self-heal retry failed", healErr)
                }
            }
            val msg = e.message.orEmpty().lowercase()
            if (database.isFts5Supported && (msg.contains("bm25") || msg.contains("fts5") || msg.contains("no such function"))) {
                database.isFts5Supported = false
                try {
                    return executeQuery(fts4Sql, maxOf(sqlFetchLimit, 2000), computeFallbackScore = true)
                } catch (fallbackErr: Exception) {
                    Log.w("FtsIndexManager", "FTS4 fallback failed", fallbackErr)
                }
            }
            emptyList()
        }
    }

    /**
     * Advanced SQLite FTS5/FTS4 fuzzy search for exact & fuzzy person names across faces, OCR,
     * captions, and notes.
     *
     * Stage 1 (SQLite FTS5 inverted index): column-targeted weighted BM25 query over
     * `person_exact_tokens`, `person_phonetic_tokens`, and `person_ngram_tokens` (`n3_*`).
     * Stage 2 (Exact-vs-Fuzzy verifier): scores candidates via Exact match, Indic phonetic key,
     * Damerau-Levenshtein (transpositions = cost 1), and Jaro-Winkler similarity.
     */
    fun searchFuzzyPersonNames(
        rawNameTerms: List<String>,
        strictExact: Boolean = false,
        limit: Int = 200,
        candidateIds: Set<Long>? = null
    ): List<FuzzyFtsHit> {
        val cleanTerms = rawNameTerms
            .map { sanitizeFtsToken(it).lowercase() }
            .filter { it.length >= 2 && it.any { ch -> ch.isLetter() } }
            .distinct()
            .take(8)
        if (cleanTerms.isEmpty()) return emptyList()

        val joinedTerms = if (cleanTerms.size in 2..3) {
            listOf(cleanTerms.joinToString(""))
        } else emptyList()
        val queryTokens = (cleanTerms + joinedTerms).distinct()

        val exactClauses = queryTokens.map { it }
        val phoneticClauses = if (strictExact) emptyList() else queryTokens
            .map { FtsFuzzyAlgorithms.indicPhoneticKey(it) }
            .filter { it.length >= 2 }
            .distinct()
            .map { "px$it" }
        val ngramClauses = if (strictExact) emptyList() else queryTokens
            .flatMap { FtsFuzzyAlgorithms.personNgramTokens(it) }
            .distinct()
            .take(28)

        val fts5Match = buildList {
            if (exactClauses.isNotEmpty()) add("person_exact_tokens : (${exactClauses.joinToString(" OR ")})")
            if (phoneticClauses.isNotEmpty()) add("person_phonetic_tokens : (${phoneticClauses.joinToString(" OR ")})")
            if (ngramClauses.isNotEmpty()) add("person_ngram_tokens : (${ngramClauses.joinToString(" OR ")})")
        }.joinToString(" OR ")
        val fts4Match = (exactClauses + phoneticClauses + ngramClauses).distinct().take(48).joinToString(" OR ")
        if (fts5Match.isBlank() || fts4Match.isBlank()) return emptyList()

        val safeLimit = limit.coerceIn(1, 500)
        val sqlCandidateFilter = if (candidateIds != null && candidateIds.isNotEmpty() && candidateIds.size <= 400) {
            "AND media_id IN (${candidateIds.joinToString(",")})"
        } else ""
        val fetchLimit = (safeLimit * 3).coerceAtMost(1200)

        val fts5Sql = """
            SELECT media_id, moment_id,
                   bm25(media_fuzzy_fts, 0.0, 0.0, 6.0, 4.0, 2.5, 0.0, 0.0, 0.0) AS rank_score,
                   person_exact_tokens
            FROM media_fuzzy_fts
            WHERE media_fuzzy_fts MATCH ? $sqlCandidateFilter
            ORDER BY rank_score ASC
            LIMIT ?
        """.trimIndent()

        val fts4Sql = """
            SELECT media_id, moment_id, -1.0 AS rank_score,
                   person_exact_tokens
            FROM media_fuzzy_fts
            WHERE media_fuzzy_fts MATCH ? $sqlCandidateFilter
            LIMIT ?
        """.trimIndent()

        fun execute(sql: String, matchExpr: String): List<FuzzyFtsHit> {
            val db = database.openHelper.readableDatabase
            val bestByMedia = LinkedHashMap<Long, FuzzyFtsHit>()
            db.query(sql, arrayOf<Any>(matchExpr, fetchLimit)).use { cursor ->
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(0)
                    if (candidateIds != null && mediaId !in candidateIds) continue
                    val momentIdRaw = cursor.getLong(1)
                    val bm25 = cursor.getDouble(2)
                    val exactTokensStr = cursor.getString(3).orEmpty()
                    if (exactTokensStr.isBlank()) continue
                    val indexedTokens = exactTokensStr.split(' ').filter { it.isNotBlank() }

                    var bestTier = FtsFuzzyAlgorithms.MatchTier.NONE
                    var bestSim = 0.0
                    var bestMatchedToken = ""
                    var matchedCount = 0

                    for (qTok in cleanTerms) {
                        var tokBestTier = FtsFuzzyAlgorithms.MatchTier.NONE
                        var tokBestSim = 0.0
                        var tokBestWord = ""
                        for (cand in indexedTokens) {
                            val score = FtsFuzzyAlgorithms.scorePersonTokenMatch(qTok, cand, strictExact)
                            if (score.tier != FtsFuzzyAlgorithms.MatchTier.NONE && score.similarity > tokBestSim) {
                                tokBestSim = score.similarity
                                tokBestTier = score.tier
                                tokBestWord = score.matchedToken
                            }
                        }
                        if (tokBestTier != FtsFuzzyAlgorithms.MatchTier.NONE) {
                            matchedCount++
                            if (tokBestSim > bestSim) {
                                bestSim = tokBestSim
                                bestTier = tokBestTier
                                bestMatchedToken = tokBestWord
                            }
                        }
                    }

                    // For multi-word person queries (e.g. "Bharat Sharma"), also verify joined full name
                    if (joinedTerms.isNotEmpty()) {
                        val joinedQ = joinedTerms.first()
                        for (cand in indexedTokens) {
                            val score = FtsFuzzyAlgorithms.scorePersonTokenMatch(joinedQ, cand, strictExact)
                            if (score.tier != FtsFuzzyAlgorithms.MatchTier.NONE && score.similarity > bestSim) {
                                bestSim = score.similarity
                                bestTier = score.tier
                                bestMatchedToken = score.matchedToken
                                matchedCount = cleanTerms.size
                            }
                        }
                    }

                    if (bestTier == FtsFuzzyAlgorithms.MatchTier.NONE) continue
                    // Reward multi-token coverage (e.g. both "Bharat" AND "Sharma" matching)
                    val coverageRatio = matchedCount.toDouble() / cleanTerms.size.toDouble()
                    val finalSim = (bestSim * (0.78 + 0.22 * coverageRatio)).coerceIn(0.0, 1.0)
                    val effectiveTier = if (cleanTerms.size > 1 && matchedCount < cleanTerms.size && bestTier == FtsFuzzyAlgorithms.MatchTier.EXACT) {
                        FtsFuzzyAlgorithms.MatchTier.PHONETIC_OR_OCR_NEAR
                    } else {
                        bestTier
                    }

                    val hit = FuzzyFtsHit(
                        mediaId = mediaId,
                        momentId = if (momentIdRaw > 0L) momentIdRaw else null,
                        tier = effectiveTier,
                        similarity = finalSim,
                        bm25Score = bm25,
                        matchedKind = "person",
                        matchedValue = bestMatchedToken
                    )
                    val prev = bestByMedia[mediaId]
                    if (prev == null || hit.tier.ordinal < prev.tier.ordinal || (hit.tier == prev.tier && hit.similarity > prev.similarity)) {
                        bestByMedia[mediaId] = hit
                    }
                }
            }
            return bestByMedia.values
                .sortedWith(compareBy<FuzzyFtsHit> { it.tier.ordinal }.thenByDescending { it.similarity }.thenBy { it.bm25Score })
                .take(safeLimit)
        }

        return runFuzzyQueryWithSelfHeal(
            useFts5 = database.isFuzzyFts5Supported,
            fts5Block = { execute(fts5Sql, fts5Match) },
            fts4Block = { execute(fts4Sql, fts4Match) }
        )
    }

    /**
     * Advanced SQLite FTS5/FTS4 fuzzy search for exact & near-match ID numbers (Aadhaar, PAN,
     * vehicle registration plates, phone/account numbers, invoice/order IDs).
     *
     * Stage 1 (SQLite FTS5 inverted index): column-targeted weighted BM25 query over
     * `id_exact_tokens` (`idx_*`), `id_confusable_tokens` (`idc_*`), and `id_ngram_tokens` (`id3_*`, `ids4_*`).
     * Stage 2 (Verifier): scores candidates via exact normalized match, OCR-confusable equality,
     * and OCR-weighted Damerau-Levenshtein distance (lookalike pairs cost 0.25, adjacent transpositions cost 0.85).
     */
    fun searchFuzzyIdentifiers(
        rawCodes: List<String>,
        strictExact: Boolean = false,
        limit: Int = 200,
        candidateIds: Set<Long>? = null
    ): List<FuzzyFtsHit> {
        val normCodes = rawCodes
            .map { IdentifierQueryClassifier.normalizeCode(it) }
            .filter { it.length >= 4 }
            .distinct()
            .take(6)
        if (normCodes.isEmpty()) return emptyList()

        val exactClauses = normCodes.map { "ix$it" }
        val confusableClauses = if (strictExact) emptyList() else normCodes
            .map { "ic${IdentifierQueryClassifier.ocrConfusableKey(it)}" }
            .distinct()
        val ngramClauses = normCodes
            .flatMap { code ->
                // Even in strictExact mode, emit trigrams for substring matching (e.g. searching last 6 digits)
                // while Stage 2 enforces strictExact = true!
                FtsFuzzyAlgorithms.idNgramTokens(code)
            }
            .distinct()
            .take(36)

        val fts5Match = buildList {
            if (exactClauses.isNotEmpty()) add("id_exact_tokens : (${exactClauses.joinToString(" OR ")})")
            if (confusableClauses.isNotEmpty()) add("id_confusable_tokens : (${confusableClauses.joinToString(" OR ")})")
            if (ngramClauses.isNotEmpty()) add("id_ngram_tokens : (${ngramClauses.joinToString(" OR ")})")
        }.joinToString(" OR ")
        val fts4Match = (exactClauses + confusableClauses + ngramClauses).distinct().take(48).joinToString(" OR ")
        if (fts5Match.isBlank() || fts4Match.isBlank()) return emptyList()

        val safeLimit = limit.coerceIn(1, 500)
        val sqlCandidateFilter = if (candidateIds != null && candidateIds.isNotEmpty() && candidateIds.size <= 400) {
            "AND media_id IN (${candidateIds.joinToString(",")})"
        } else ""
        val fetchLimit = (safeLimit * 3).coerceAtMost(1200)

        val fts5Sql = """
            SELECT media_id, moment_id,
                   bm25(media_fuzzy_fts, 0.0, 0.0, 0.0, 0.0, 0.0, 8.0, 5.0, 2.5) AS rank_score,
                   id_exact_tokens
            FROM media_fuzzy_fts
            WHERE media_fuzzy_fts MATCH ? $sqlCandidateFilter
            ORDER BY rank_score ASC
            LIMIT ?
        """.trimIndent()

        val fts4Sql = """
            SELECT media_id, moment_id, -1.0 AS rank_score,
                   id_exact_tokens
            FROM media_fuzzy_fts
            WHERE media_fuzzy_fts MATCH ? $sqlCandidateFilter
            LIMIT ?
        """.trimIndent()

        fun execute(sql: String, matchExpr: String): List<FuzzyFtsHit> {
            val db = database.openHelper.readableDatabase
            val bestByMedia = LinkedHashMap<Long, FuzzyFtsHit>()
            db.query(sql, arrayOf<Any>(matchExpr, fetchLimit)).use { cursor ->
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(0)
                    if (candidateIds != null && mediaId !in candidateIds) continue
                    val momentIdRaw = cursor.getLong(1)
                    val bm25 = cursor.getDouble(2)
                    val idExactStr = cursor.getString(3).orEmpty()
                    if (idExactStr.isBlank()) continue
                    val indexedCodes = idExactStr
                        .split(' ')
                        .mapNotNull { tok -> tok.removePrefix("ix").takeIf { it.length >= 4 } }

                    var bestScore: FtsFuzzyAlgorithms.IdMatchScore? = null
                    for (qCode in normCodes) {
                        for (candCode in indexedCodes) {
                            val sc = FtsFuzzyAlgorithms.scoreIdentifierMatch(qCode, candCode, strictExact)
                            if (sc.tier == FtsFuzzyAlgorithms.MatchTier.NONE) continue
                            val cur = bestScore
                            if (cur == null ||
                                sc.tier.ordinal < cur.tier.ordinal ||
                                (sc.tier == cur.tier && sc.similarity > cur.similarity)
                            ) {
                                bestScore = sc
                            }
                        }
                    }

                    val winner = bestScore ?: continue
                    val hit = FuzzyFtsHit(
                        mediaId = mediaId,
                        momentId = if (momentIdRaw > 0L) momentIdRaw else null,
                        tier = winner.tier,
                        similarity = winner.similarity,
                        bm25Score = bm25,
                        matchedKind = "id",
                        matchedValue = winner.matchedCode
                    )
                    val prev = bestByMedia[mediaId]
                    if (prev == null || hit.tier.ordinal < prev.tier.ordinal || (hit.tier == prev.tier && hit.similarity > prev.similarity)) {
                        bestByMedia[mediaId] = hit
                    }
                }
            }
            return bestByMedia.values
                .sortedWith(compareBy<FuzzyFtsHit> { it.tier.ordinal }.thenByDescending { it.similarity }.thenBy { it.bm25Score })
                .take(safeLimit)
        }

        return runFuzzyQueryWithSelfHeal(
            useFts5 = database.isFuzzyFts5Supported,
            fts5Block = { execute(fts5Sql, fts5Match) },
            fts4Block = { execute(fts4Sql, fts4Match) }
        )
    }

    private fun runFuzzyQueryWithSelfHeal(
        useFts5: Boolean,
        fts5Block: () -> List<FuzzyFtsHit>,
        fts4Block: () -> List<FuzzyFtsHit>
    ): List<FuzzyFtsHit> {
        return try {
            if (useFts5) fts5Block() else fts4Block()
        } catch (e: Exception) {
            if (isMissingFtsTableError(e)) {
                try {
                    GalleryDatabase.ensureFtsTable(database.openHelper.writableDatabase, database)
                    return if (database.isFuzzyFts5Supported) fts5Block() else fts4Block()
                } catch (healErr: Exception) {
                    Log.w("FtsIndexManager", "Fuzzy FTS self-heal retry failed", healErr)
                }
            }
            val msg = e.message.orEmpty().lowercase()
            if (useFts5 && (msg.contains("bm25") || msg.contains("fts5") || msg.contains("no such function") || msg.contains("syntax"))) {
                database.isFuzzyFts5Supported = false
                try {
                    return fts4Block()
                } catch (fallbackErr: Exception) {
                    Log.w("FtsIndexManager", "Fuzzy FTS4 fallback failed", fallbackErr)
                }
            }
            emptyList()
        }
    }

    fun countRowsForMedia(mediaId: Long): Int {
        val db = database.openHelper.readableDatabase
        return try {
            db.query("SELECT COUNT(*) FROM media_fts WHERE media_id = ?", arrayOf(mediaId)).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } catch (e: Exception) {
            if (!isMissingFtsTableError(e)) throw e
            GalleryDatabase.ensureFtsTable(database.openHelper.writableDatabase, database)
            db.query("SELECT COUNT(*) FROM media_fts WHERE media_id = ?", arrayOf(mediaId)).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    }

    fun countFuzzyRowsForMedia(mediaId: Long): Int {
        val db = database.openHelper.readableDatabase
        return try {
            db.query("SELECT COUNT(*) FROM media_fuzzy_fts WHERE media_id = ?", arrayOf(mediaId)).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } catch (e: Exception) {
            if (!isMissingFtsTableError(e)) throw e
            GalleryDatabase.ensureFtsTable(database.openHelper.writableDatabase, database)
            db.query("SELECT COUNT(*) FROM media_fuzzy_fts WHERE media_id = ?", arrayOf(mediaId)).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    }

    /**
     * Detects active media items missing from `media_fts` or `media_fuzzy_fts` (e.g., after an
     * interrupted migration, upgrade, or crash) so background self-healing rebuilds only missing rows.
     */
    fun findMissingMediaIds(expectedMediaIds: Collection<Long>): List<Long> {
        if (expectedMediaIds.isEmpty()) return emptyList()
        val mainIndexedIds = HashSet<Long>()
        val fuzzyIndexedIds = HashSet<Long>()
        val db = database.openHelper.readableDatabase
        fun loadIndexed() {
            mainIndexedIds.clear()
            fuzzyIndexedIds.clear()
            db.query("SELECT DISTINCT media_id FROM media_fts", emptyArray()).use { c ->
                while (c.moveToNext()) {
                    mainIndexedIds.add(c.getLong(0))
                }
            }
            db.query("SELECT DISTINCT media_id FROM media_fuzzy_fts", emptyArray()).use { c ->
                while (c.moveToNext()) {
                    fuzzyIndexedIds.add(c.getLong(0))
                }
            }
        }
        try {
            loadIndexed()
        } catch (e: Exception) {
            if (!isMissingFtsTableError(e)) {
                Log.w("FtsIndexManager", "Unable to inspect FTS drift", e)
                return emptyList()
            }
            GalleryDatabase.ensureFtsTable(database.openHelper.writableDatabase, database)
            runCatching { loadIndexed() }
        }
        return expectedMediaIds.filter { it !in mainIndexedIds || it !in fuzzyIndexedIds }
    }

    companion object {
        fun sanitizeFtsToken(token: String): String {
            val cleaned = token.trim().filter { ch ->
                val type = Character.getType(ch)
                ch.isLetterOrDigit() ||
                    type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.COMBINING_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
            }
            if (cleaned.none { it.isLetterOrDigit() }) return ""
            return if (cleaned.uppercase() in setOf("AND", "OR", "NOT", "NEAR")) "" else cleaned
        }
    }
}
