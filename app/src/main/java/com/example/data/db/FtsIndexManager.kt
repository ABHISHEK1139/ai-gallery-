package com.example.data.db

import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase

data class FtsHit(
    val mediaId: Long,
    val segmentId: Long?,
    val bm25Score: Double,
    val matchedTranscript: Boolean,
    val matchedCaptionOrLabels: Boolean,
    val matchedNote: Boolean,
    val matchedPeople: Boolean,
    val matchedPlace: Boolean
)

/**
 * Manages atomic transactional updates and BM25 queries against the SQLite FTS5 `media_fts` virtual table.
 * Because SQLite FTS virtual tables do not support FOREIGN KEY ON DELETE CASCADE, every insert, rename,
 * note edit, album exclusion, or media removal MUST synchronize `media_fts` via this manager.
 */
class FtsIndexManager(private val database: GalleryDatabase) {

    fun deleteAllForMedia(db: SupportSQLiteDatabase, mediaId: Long) {
        db.execSQL("DELETE FROM media_fts WHERE media_id = ?", arrayOf(mediaId))
    }

    fun replaceForMedia(
        db: SupportSQLiteDatabase,
        mediaId: Long,
        placeText: String,
        visualLabelsText: String,
        captionText: String,
        peopleText: String,
        memoryNoteText: String,
        segments: List<VideoSegmentEntity>
    ) {
        val startedTx = !db.inTransaction()
        if (startedTx) db.beginTransaction()
        try {
            deleteAllForMedia(db, mediaId)
            // 1. Insert item-level row (segment_id = 0 sentinel for clean non-null indexing)
            db.execSQL(
                """
                INSERT INTO media_fts (
                    media_id, segment_id, place_text, visual_labels_text,
                    caption_text, transcript_text, people_text, memory_note_text
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    mediaId,
                    0L,
                    placeText,
                    visualLabelsText,
                    captionText,
                    "",
                    peopleText,
                    memoryNoteText
                )
            )
            // 2. Insert each video segment row carrying item-level people/place/note context
            // so segment BM25 ranking never loses person or note relevance.
            for (segment in segments) {
                val segTranscript = segment.transcript.orEmpty()
                val segCaption = segment.caption.orEmpty()
                val segLabels = segment.visualLabels.orEmpty()
                if (segTranscript.isBlank() && segCaption.isBlank() && segLabels.isBlank()) continue
                db.execSQL(
                    """
                    INSERT INTO media_fts (
                        media_id, segment_id, place_text, visual_labels_text,
                        caption_text, transcript_text, people_text, memory_note_text
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    arrayOf<Any>(
                        mediaId,
                        segment.id,
                        placeText,
                        segLabels.ifBlank { visualLabelsText },
                        segCaption.ifBlank { captionText },
                        segTranscript,
                        peopleText,
                        memoryNoteText
                    )
                )
            }
            if (startedTx) db.setTransactionSuccessful()
        } finally {
            if (startedTx) db.endTransaction()
        }
    }

    /**
     * Queries `media_fts` using ascending `bm25(media_fts)` (in SQLite FTS5, more-negative = stronger match).
     * Never adds raw negative bm25() values to positive similarity scores; callers convert ordered hits to RRF ranks.
     */
    fun search(rawTerms: List<String>, limit: Int = 100): List<FtsHit> {
        val safeLimit = limit.coerceIn(1, 500)
        val sanitizedTokens = rawTerms
            .map { sanitizeFtsToken(it) }
            .filter { it.isNotBlank() }
            .distinct()
        if (sanitizedTokens.isEmpty()) return emptyList()

        // Match any sanitized token with prefix expansion so partial Hindi/English roots match cleanly
        val matchExpression = sanitizedTokens.joinToString(" OR ") { "$it*" }
        val db = database.openHelper.readableDatabase
        val results = mutableListOf<FtsHit>()

        val fts5Sql = """
            SELECT media_id, segment_id, bm25(media_fts) AS rank_score,
                   transcript_text, caption_text, visual_labels_text,
                   memory_note_text, people_text, place_text
            FROM media_fts
            WHERE media_fts MATCH ?
            ORDER BY bm25(media_fts) ASC
            LIMIT ?
        """.trimIndent()

        // FTS4 has no bm25() ordering in SQL, so fetch a larger candidate pool before relevance sorting
        val fts4CandidateLimit = maxOf(safeLimit * 6, 600).coerceAtMost(2000)
        val fts4Sql = """
            SELECT media_id, segment_id, -1.0 AS rank_score,
                   transcript_text, caption_text, visual_labels_text,
                   memory_note_text, people_text, place_text
            FROM media_fts
            WHERE media_fts MATCH ?
            LIMIT ?
        """.trimIndent()

        fun executeQuery(sql: String, sqlLimit: Int, computeFallbackScore: Boolean): List<FtsHit> {
            val hits = mutableListOf<FtsHit>()
            db.query(sql, arrayOf<Any>(matchExpression, sqlLimit)).use { cursor ->
                val lowerTokens = sanitizedTokens.map { it.lowercase() }
                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(0)
                    val segIdRaw = cursor.getLong(1)
                    val rawScore = cursor.getDouble(2)
                    val transcript = cursor.getString(3).orEmpty().lowercase()
                    val caption = cursor.getString(4).orEmpty().lowercase()
                    val labels = cursor.getString(5).orEmpty().lowercase()
                    val note = cursor.getString(6).orEmpty().lowercase()
                    val people = cursor.getString(7).orEmpty().lowercase()
                    val place = cursor.getString(8).orEmpty().lowercase()

                    val matchedTranscript = lowerTokens.any { transcript.contains(it) }
                    val matchedCaptionOrLabels = lowerTokens.any { caption.contains(it) || labels.contains(it) }
                    val matchedNote = lowerTokens.any { note.contains(it) }
                    val matchedPeople = lowerTokens.any { people.contains(it) }
                    val matchedPlace = lowerTokens.any { place.contains(it) }

                    val score = if (computeFallbackScore) {
                        val combined = "$transcript $caption $labels $note $people $place"
                        val coverage = lowerTokens.count { combined.contains(it) }
                        val fieldBonus = (if (matchedTranscript) 2.0 else 0.0) +
                            (if (matchedNote) 1.5 else 0.0) +
                            (if (matchedPeople) 1.2 else 0.0) +
                            (if (matchedPlace) 1.2 else 0.0) +
                            (if (matchedCaptionOrLabels) 1.0 else 0.0)
                        -(coverage * 2.0 + fieldBonus)
                    } else {
                        rawScore
                    }

                    hits.add(
                        FtsHit(
                            mediaId = mediaId,
                            segmentId = if (segIdRaw > 0L) segIdRaw else null,
                            bm25Score = score,
                            matchedTranscript = matchedTranscript,
                            matchedCaptionOrLabels = matchedCaptionOrLabels,
                            matchedNote = matchedNote,
                            matchedPeople = matchedPeople,
                            matchedPlace = matchedPlace
                        )
                    )
                }
            }
            return if (computeFallbackScore) hits.sortedBy { it.bm25Score }.take(safeLimit) else hits
        }

        return try {
            if (database.isFts5Supported) {
                executeQuery(fts5Sql, safeLimit, computeFallbackScore = false)
            } else {
                executeQuery(fts4Sql, fts4CandidateLimit, computeFallbackScore = true)
            }
        } catch (e: Exception) {
            val msg = e.message.orEmpty().lowercase()
            val isMissingFts5 = msg.contains("no such function") ||
                msg.contains("no such module") ||
                msg.contains("bm25") ||
                msg.contains("fts5")
            if (database.isFts5Supported && isMissingFts5) {
                database.isFts5Supported = false
                try {
                    return executeQuery(fts4Sql, fts4CandidateLimit, computeFallbackScore = true)
                } catch (fallbackErr: Exception) {
                    Log.w("FtsIndexManager", "FTS fallback query failed for expression=$matchExpression", fallbackErr)
                }
            } else {
                Log.w("FtsIndexManager", "FTS query failed for expression=$matchExpression", e)
            }
            results
        }
    }

    fun countRowsForMedia(mediaId: Long): Int {
        val db = database.openHelper.readableDatabase
        db.query("SELECT COUNT(*) FROM media_fts WHERE media_id = ?", arrayOf(mediaId)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    companion object {
        /**
         * Preserves Unicode letters/numbers (including Devanagari & Latin) while stripping FTS5 operators/quotes.
         */
        fun sanitizeFtsToken(token: String): String {
            val cleaned = token.trim().filter { ch ->
                val type = Character.getType(ch)
                ch.isLetterOrDigit() ||
                    type == Character.NON_SPACING_MARK.toInt() ||
                    type == Character.COMBINING_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
            }
            return if (cleaned.uppercase() in setOf("AND", "OR", "NOT", "NEAR")) "" else cleaned
        }
    }
}
