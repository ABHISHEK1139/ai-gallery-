package com.example.data.db

import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase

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

/**
 * Atomic transactional FTS5/FTS4 index manager for fast 5,000–20,000-item offline lookup.
 * Indexes scene descriptions, visual labels, OCR text, spoken quotes, manual captions,
 * memory notes, people names/aliases, places, and album/file metadata.
 */
class FtsIndexManager(private val database: GalleryDatabase) {

    private fun isMissingFtsTableError(e: Exception): Boolean {
        val msg = e.message.orEmpty().lowercase()
        return msg.contains("no such table") && msg.contains("media_fts")
    }

    fun deleteAllForMedia(db: SupportSQLiteDatabase, mediaId: Long) {
        try {
            db.execSQL("DELETE FROM media_fts WHERE media_id = ?", arrayOf(mediaId))
        } catch (e: Exception) {
            if (!isMissingFtsTableError(e)) throw e
            GalleryDatabase.ensureFtsTable(db, database)
            db.execSQL("DELETE FROM media_fts WHERE media_id = ?", arrayOf(mediaId))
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

        // When candidate pre-filter is active, scope SQL directly when compact (<= 400 ids),
        // or fetch a broader pool so matching items aren't crowded out on 20k+ libraries.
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

    /**
     * Detects active media items missing from `media_fts` (e.g., after an interrupted migration
     * or crash) so background self-healing can rebuild only the missing rows cleanly.
     */
    fun findMissingMediaIds(expectedMediaIds: Collection<Long>): List<Long> {
        if (expectedMediaIds.isEmpty()) return emptyList()
        val indexedIds = HashSet<Long>()
        val db = database.openHelper.readableDatabase
        fun loadIndexed() {
            db.query("SELECT DISTINCT media_id FROM media_fts", emptyArray()).use { c ->
                while (c.moveToNext()) {
                    indexedIds.add(c.getLong(0))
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
        return expectedMediaIds.filter { it !in indexedIds }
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
