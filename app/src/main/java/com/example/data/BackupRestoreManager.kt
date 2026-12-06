package com.example.data

import androidx.room.withTransaction
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRejectionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class RestorePreview(
    val formatVersion: Int,
    val sourceDeviceId: String,
    val peopleCount: Int,
    val notesLinkedCount: Int,
    val notesWaitingForOriginals: Int,
    val correctionsLinkedCount: Int,
    val correctionsWaitingForOriginals: Int,
    val rawJson: String
)

data class RestoreOutcome(
    val peopleApplied: Int,
    val notesApplied: Int,
    val correctionsApplied: Int,
    val waitingForOriginals: Int
)

/**
 * Exports and restores versioned, privacy-safe JSON backups of user-authored people,
 * relationships, aliases, rejections, face corrections, and Memory Notes (including cleared revisions).
 * Never exports local URIs, credentials, thumbnails, or derived search vectors.
 */
class BackupRestoreManager(private val repository: GalleryRepository) {

    companion object {
        const val FORMAT_VERSION = 1
    }

    suspend fun exportBackupJson(deviceId: String): String = withContext(Dispatchers.IO) {
        val people = repository.dao.getAllPeople()
        val notes = repository.dao.getAllMemoryNotes()
        val corrections = repository.dao.getAllFaceCorrections()
        val rejections = repository.dao.getAllPersonRejections()

        val root = JSONObject().apply {
            put("format_version", FORMAT_VERSION)
            put("source_device_id", deviceId)
            put("exported_at_utc", repository.nowUtcIso())
            put("privacy_notice", "Contains personal names, relationships, aliases, and memory notes. Back up original photos/videos separately.")

            put("people", JSONArray().apply {
                people.forEach { p ->
                    put(JSONObject().apply {
                        put("person_uuid", p.personUuid)
                        put("edit_revision", p.editRevision)
                        put("display_name", p.displayName ?: JSONObject.NULL)
                        put("relationship", p.relationship ?: JSONObject.NULL)
                        put("is_self", p.isSelf)
                        put("aliases_json", p.aliasesJson)
                        put("is_ignored", p.isIgnored)
                        put("updated_at", p.updatedAt)
                    })
                }
            })

            put("memory_notes", JSONArray().apply {
                notes.forEach { n ->
                    put(JSONObject().apply {
                        put("file_hash", n.fileHash)
                        put("body", n.body)
                        put("revision", n.revision)
                        put("updated_at", n.updatedAt)
                    })
                }
            })

            put("face_corrections", JSONArray().apply {
                corrections.forEach { c ->
                    put(JSONObject().apply {
                        put("correction_uuid", c.correctionUuid)
                        put("file_hash", c.fileHash)
                        put("segment_time_sec", c.segmentTimeSec)
                        put("bbox_norm_json", c.bboxNormJson)
                        put("person_uuid", c.personUuid ?: JSONObject.NULL)
                        put("action", c.action)
                        put("updated_at", c.updatedAt)
                    })
                }
            })

            put("person_rejections", JSONArray().apply {
                rejections.forEach { r ->
                    put(JSONObject().apply {
                        put("person_a_uuid", r.personAUuid)
                        put("person_b_uuid", r.personBUuid)
                        put("created_at", r.createdAt)
                    })
                }
            })
        }
        root.toString(2)
    }

    /**
     * Validates the complete backup file BEFORE opening any write transaction, returning
     * linked vs waiting-for-originals preview counts.
     */
    suspend fun previewRestore(rawJson: String): Result<RestorePreview> = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject(rawJson)
            val version = root.optInt("format_version", -1)
            if (version != FORMAT_VERSION) {
                return@withContext Result.failure(
                    IllegalArgumentException("Unsupported backup version ($version). Expected version $FORMAT_VERSION.")
                )
            }
            val sourceDeviceId = root.optString("source_device_id", "unknown")
            val peopleArr = root.getJSONArray("people")
            val notesArr = root.getJSONArray("memory_notes")
            val corrArr = root.getJSONArray("face_corrections")

            var notesLinked = 0
            var notesWaiting = 0
            for (i in 0 until notesArr.length()) {
                val hash = notesArr.getJSONObject(i).getString("file_hash")
                if (repository.dao.getMediaItemByHash(hash) != null) notesLinked++ else notesWaiting++
            }

            var corrLinked = 0
            var corrWaiting = 0
            for (i in 0 until corrArr.length()) {
                val hash = corrArr.getJSONObject(i).getString("file_hash")
                if (repository.dao.getMediaItemByHash(hash) != null) corrLinked++ else corrWaiting++
            }

            Result.success(
                RestorePreview(
                    formatVersion = version,
                    sourceDeviceId = sourceDeviceId,
                    peopleCount = peopleArr.length(),
                    notesLinkedCount = notesLinked,
                    notesWaitingForOriginals = notesWaiting,
                    correctionsLinkedCount = corrLinked,
                    correctionsWaitingForOriginals = corrWaiting,
                    rawJson = rawJson
                )
            )
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Backup file is damaged or invalid: ${e.localizedMessage}"))
        }
    }

    /**
     * Idempotently applies a validated backup inside a single transaction.
     * Newer local revisions (including explicitly cleared notes with empty body) are NEVER overwritten.
     */
    suspend fun applyRestore(preview: RestorePreview): Result<RestoreOutcome> = withContext(Dispatchers.IO) {
        try {
            val root = JSONObject(preview.rawJson)
            val peopleArr = root.getJSONArray("people")
            val notesArr = root.getJSONArray("memory_notes")
            val corrArr = root.getJSONArray("face_corrections")
            val rejArr = root.optJSONArray("person_rejections") ?: JSONArray()

            var peopleApplied = 0
            var notesApplied = 0
            var correctionsApplied = 0
            var waiting = 0
            val touchedMediaIds = mutableSetOf<Long>()
            val hashesToReconcile = mutableSetOf<String>()

            repository.database.withTransaction {
                for (i in 0 until peopleArr.length()) {
                    val obj = peopleArr.getJSONObject(i)
                    val uuid = obj.getString("person_uuid")
                    val rev = obj.getInt("edit_revision")
                    val existing = repository.dao.getPersonByUuid(uuid)
                    if (existing == null) {
                        repository.dao.insertPerson(
                            PersonEntity(
                                personUuid = uuid,
                                editRevision = rev,
                                displayName = if (obj.isNull("display_name")) null else obj.getString("display_name"),
                                relationship = if (obj.isNull("relationship")) null else obj.getString("relationship"),
                                isSelf = obj.optBoolean("is_self", false),
                                aliasesJson = obj.optString("aliases_json", "[]"),
                                isIgnored = obj.optBoolean("is_ignored", false),
                                updatedAt = obj.optString("updated_at", repository.nowUtcIso())
                            )
                        )
                        peopleApplied++
                    } else if (rev > existing.editRevision) {
                        repository.dao.updatePerson(
                            existing.copy(
                                editRevision = rev,
                                displayName = if (obj.isNull("display_name")) null else obj.getString("display_name"),
                                relationship = if (obj.isNull("relationship")) null else obj.getString("relationship"),
                                isSelf = obj.optBoolean("is_self", false),
                                aliasesJson = obj.optString("aliases_json", "[]"),
                                isIgnored = obj.optBoolean("is_ignored", false),
                                updatedAt = obj.optString("updated_at", repository.nowUtcIso())
                            )
                        )
                        touchedMediaIds.addAll(repository.dao.getMediaIdsForPerson(existing.id))
                        peopleApplied++
                    }
                }

                for (i in 0 until notesArr.length()) {
                    val obj = notesArr.getJSONObject(i)
                    val hash = obj.getString("file_hash")
                    val rev = obj.getInt("revision")
                    val existing = repository.dao.getMemoryNote(hash)
                    if (existing == null || rev > existing.revision) {
                        repository.dao.upsertMemoryNote(
                            MemoryNoteEntity(
                                fileHash = hash,
                                body = obj.getString("body"),
                                revision = rev,
                                updatedAt = obj.optString("updated_at", repository.nowUtcIso())
                            )
                        )
                        notesApplied++
                    }
                    val item = repository.dao.getMediaItemByHash(hash)
                    if (item != null) touchedMediaIds.add(item.id) else waiting++
                }

                for (i in 0 until corrArr.length()) {
                    val obj = corrArr.getJSONObject(i)
                    val hash = obj.getString("file_hash")
                    repository.dao.upsertFaceCorrection(
                        FaceCorrectionEntity(
                            correctionUuid = obj.getString("correction_uuid"),
                            fileHash = hash,
                            segmentTimeSec = obj.optDouble("segment_time_sec", 0.0),
                            bboxNormJson = obj.getString("bbox_norm_json"),
                            personUuid = if (obj.isNull("person_uuid")) null else obj.getString("person_uuid"),
                            action = obj.getString("action"),
                            status = "needs_review",
                            updatedAt = obj.optString("updated_at", repository.nowUtcIso())
                        )
                    )
                    correctionsApplied++
                    if (repository.dao.getMediaItemByHash(hash) != null) {
                        hashesToReconcile.add(hash)
                    } else {
                        waiting++
                    }
                }

                for (i in 0 until rejArr.length()) {
                    val obj = rejArr.getJSONObject(i)
                    val a = obj.getString("person_a_uuid")
                    val b = obj.getString("person_b_uuid")
                    if (a != b) {
                        repository.dao.insertPersonRejection(
                            PersonRejectionEntity.canonical(a, b, obj.optString("created_at", repository.nowUtcIso()))
                        )
                    }
                }
            }

            hashesToReconcile.forEach { repository.reconcileFaceCorrections(it) }
            touchedMediaIds.forEach { repository.rebuildFtsForMedia(it) }

            Result.success(RestoreOutcome(peopleApplied, notesApplied, correctionsApplied, waiting))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
