package com.example.data

import androidx.room.withTransaction
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PendingManualCaptionEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.VideoMomentEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class RestorePreview(
    val formatVersion: Int,
    val sourceDeviceId: String,
    val peopleCount: Int,
    val notesLinkedCount: Int,
    val notesWaitingForOriginals: Int,
    val correctionsLinkedCount: Int,
    val correctionsWaitingForOriginals: Int,
    val rawJson: String,
    val captionsLinkedCount: Int = 0,
    val captionsWaitingForOriginals: Int = 0
)

data class RestoreOutcome(
    val peopleApplied: Int,
    val notesApplied: Int,
    val correctionsApplied: Int,
    val waitingForOriginals: Int
)

/**
 * Exports and restores versioned, privacy-safe JSON backups of user-authored people,
 * relationships, aliases, rejections, face corrections (including reverted tombstones),
 * protected manual spoken captions, and Memory Notes.
 * Never exports local URIs, credentials, thumbnails, or derived search vectors.
 */
class BackupRestoreManager(private val repository: GalleryRepository) {

    companion object {
        const val FORMAT_VERSION = 1
        const val MAX_BACKUP_JSON_CHARS = 25 * 1024 * 1024
        private const val SQLITE_IN_CHUNK = 400
        private val ALLOWED_ACTIONS = setOf("assign", "reassign", "link", "unassign", "reject", "ignore")
        private val ALLOWED_STATUSES = setOf("applied", "needs_review", "reverted", "superseded")

        internal fun parseUtcIsoToEpochMillis(iso: String?): Long? {
            if (iso.isNullOrBlank()) return null
            val trimmed = iso.trim()
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                try {
                    return java.time.OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
                } catch (_: Exception) {
                }
                try {
                    return java.time.Instant.parse(trimmed).toEpochMilli()
                } catch (_: Exception) {
                }
            }
            // Trim sub-millisecond fractional digits (e.g. .123456Z -> .123Z) for SimpleDateFormat on API 24-25
            val normalizedFrac = trimmed.replace(Regex("""(\.\d{3})\d+"""), "$1")
            val patterns = listOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
                "yyyy-MM-dd'T'HH:mm:ssXXX",
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                "yyyy-MM-dd'T'HH:mm:ssZ",
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'"
            )
            for (p in patterns) {
                try {
                    val sdf = SimpleDateFormat(p, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                        isLenient = false
                    }
                    val parsed = sdf.parse(normalizedFrac)
                    if (parsed != null) return parsed.time
                } catch (_: Exception) {
                }
            }
            return null
        }
    }

    private data class ValidatedPerson(
        val personUuid: String,
        val editRevision: Int,
        val displayName: String?,
        val relationship: String?,
        val isSelf: Boolean,
        val aliasesJson: String,
        val isIgnored: Boolean,
        val mergedIntoUuid: String?,
        val deleted: Boolean,
        val updatedAt: String
    )

    private data class ValidatedNote(
        val fileHash: String,
        val body: String,
        val revision: Int,
        val updatedAt: String
    )

    private data class ValidatedCorrection(
        val correctionUuid: String,
        val fileHash: String,
        val segmentTimeSec: Double,
        val bboxNormJson: String,
        val personUuid: String?,
        val pcPersonId: String?,
        val observationId: String?,
        val action: String,
        val status: String,
        val editRevision: Int,
        val updatedAt: String,
        val updatedAtEpochMs: Long,
        val editSequence: Long
    )

    private data class ValidatedRejection(
        val personAUuid: String,
        val personBUuid: String,
        val createdAt: String
    )

    private data class ValidatedManualCaption(
        val fileHash: String,
        val startSec: Double,
        val endSec: Double,
        val transcript: String
    )

    private data class ParsedBackup(
        val version: Int,
        val sourceDeviceId: String,
        val people: List<ValidatedPerson>,
        val notes: List<ValidatedNote>,
        val corrections: List<ValidatedCorrection>,
        val rejections: List<ValidatedRejection>,
        val manualCaptions: List<ValidatedManualCaption>,
        val favoriteFileHashes: List<String> = emptyList()
    )

    private data class ExportedCaption(
        val fileHash: String,
        val startSec: Double,
        val endSec: Double,
        val transcript: String
    )

    private data class BackupSnapshot(
        val people: List<PersonEntity>,
        val notes: List<MemoryNoteEntity>,
        val corrections: List<FaceCorrectionEntity>,
        val rejections: List<PersonRejectionEntity>,
        val manualCaptions: List<ExportedCaption>,
        val favoriteFileHashes: List<String>
    )

    suspend fun exportBackupJson(deviceId: String): String = withContext(Dispatchers.IO) {
        val snapshot = repository.database.withTransaction {
            val p = repository.dao.getAllPeople()
            val n = repository.dao.getAllMemoryNotes()
            val c = repository.dao.getAllFaceCorrections()
            val r = repository.dao.getAllPersonRejections()
            val captions = linkedMapOf<String, ExportedCaption>()
            val protectedMoments = repository.dao.getAllProtectedManualMoments()
            val mediaHashById = HashMap<Long, String>()
            protectedMoments.map { it.mediaId }.distinct().chunked(SQLITE_IN_CHUNK).forEach { chunk ->
                repository.dao.getMediaItemsByIds(chunk).forEach { item ->
                    mediaHashById[item.id] = item.fileHash
                }
            }
            protectedMoments.forEach { moment ->
                val hash = mediaHashById[moment.mediaId] ?: return@forEach
                val text = moment.transcript.orEmpty().trim()
                if (text.isNotEmpty()) {
                    val key = "$hash|${"%.2f".format(Locale.US, moment.startSec)}|${"%.2f".format(Locale.US, moment.endSec)}|$text"
                    captions[key] = ExportedCaption(hash, moment.startSec, moment.endSec, text)
                }
            }
            repository.dao.getAllPendingManualCaptions().forEach { pending ->
                val text = pending.transcript.trim()
                if (text.isNotEmpty()) {
                    val key = "${pending.fileHash}|${"%.2f".format(Locale.US, pending.startSec)}|${"%.2f".format(Locale.US, pending.endSec)}|$text"
                    captions.putIfAbsent(key, ExportedCaption(pending.fileHash, pending.startSec, pending.endSec, text))
                }
            }
            val favHashes = repository.dao.getFavoriteFileHashes().distinct()
            BackupSnapshot(p, n, c, r, captions.values.toList(), favHashes)
        }

        val root = JSONObject().apply {
            put("format_version", FORMAT_VERSION)
            put("source_device_id", deviceId)
            put("exported_at_utc", repository.nowUtcIso())
            put("privacy_notice", "Contains personal names, relationships, aliases, and memory notes. Back up original photos/videos separately.")

            put("people", JSONArray().apply {
                snapshot.people.forEach { p ->
                    put(JSONObject().apply {
                        put("person_uuid", p.personUuid)
                        put("edit_revision", p.editRevision)
                        put("display_name", p.displayName ?: JSONObject.NULL)
                        put("relationship", p.relationship ?: JSONObject.NULL)
                        put("is_self", p.isSelf)
                        put("aliases_json", p.aliasesJson)
                        put("is_ignored", p.isIgnored)
                        put("merged_into_uuid", p.mergedIntoUuid ?: JSONObject.NULL)
                        put("deleted", p.deleted)
                        put("updated_at", p.updatedAt)
                    })
                }
            })

            put("memory_notes", JSONArray().apply {
                snapshot.notes.forEach { n ->
                    put(JSONObject().apply {
                        put("file_hash", n.fileHash)
                        put("body", n.body)
                        put("revision", n.revision)
                        put("updated_at", n.updatedAt)
                    })
                }
            })

            put("face_corrections", JSONArray().apply {
                snapshot.corrections.forEach { c ->
                    put(JSONObject().apply {
                        put("correction_uuid", c.correctionUuid)
                        put("file_hash", c.fileHash)
                        put("segment_time_sec", c.segmentTimeSec)
                        put("bbox_norm_json", c.bboxNormJson)
                        put("person_uuid", c.personUuid ?: JSONObject.NULL)
                        put("pc_person_id", c.pcPersonId ?: JSONObject.NULL)
                        put("observation_id", c.observationId ?: JSONObject.NULL)
                        put("action", c.action)
                        put("status", c.status)
                        put("edit_revision", c.editRevision)
                        put("edit_sequence", c.editSequence)
                        put("updated_at", c.updatedAt)
                    })
                }
            })

            put("person_rejections", JSONArray().apply {
                snapshot.rejections
                    .filter { r -> !r.personAUuid.startsWith("cluster:") && !r.personBUuid.startsWith("cluster:") }
                    .forEach { r ->
                        put(JSONObject().apply {
                            put("person_a_uuid", r.personAUuid)
                            put("person_b_uuid", r.personBUuid)
                            put("created_at", r.createdAt)
                        })
                    }
            })

            put("manual_captions", JSONArray().apply {
                snapshot.manualCaptions.forEach { cap ->
                    put(JSONObject().apply {
                        put("file_hash", cap.fileHash)
                        put("start_sec", cap.startSec)
                        put("end_sec", cap.endSec)
                        put("transcript", cap.transcript)
                    })
                }
            })

            put("favorite_file_hashes", JSONArray().apply {
                snapshot.favoriteFileHashes.forEach { put(it) }
            })
        }
        root.toString(2)
    }

    private fun optNullableStringStrict(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.get(key)
        require(value is String) { "Field '$key' must be a string or null." }
        return value
    }

    private fun parseAndValidateBackup(root: JSONObject, fallbackNow: String): ParsedBackup {
        val version = root.optInt("format_version", -1)
        require(version == FORMAT_VERSION) {
            "Unsupported backup version ($version). Expected version $FORMAT_VERSION."
        }
        val sourceDeviceId = root.optString("source_device_id", "unknown")

        val peopleArr = root.getJSONArray("people")
        val seenPeople = mutableSetOf<String>()
        val people = ArrayList<ValidatedPerson>(peopleArr.length())
        for (i in 0 until peopleArr.length()) {
            val obj = peopleArr.getJSONObject(i)
            val uuid = obj.getString("person_uuid").trim()
            require(uuid.isNotEmpty() && seenPeople.add(uuid)) { "Invalid or duplicate person_uuid at index $i." }
            val editRev = obj.getInt("edit_revision")
            require(editRev >= 0) { "Invalid edit_revision at index $i." }
            val displayName = optNullableStringStrict(obj, "display_name")
            val relationship = optNullableStringStrict(obj, "relationship")
            val aliasesRaw = optNullableStringStrict(obj, "aliases_json")?.takeIf { it.isNotBlank() } ?: "[]"
            JSONArray(aliasesRaw)
            val updatedAt = optNullableStringStrict(obj, "updated_at")?.takeIf { it.isNotBlank() } ?: fallbackNow
            val mergedIntoUuid = optNullableStringStrict(obj, "merged_into_uuid")?.takeIf { it.isNotBlank() }
            require(mergedIntoUuid != uuid) { "Self-merge cycle detected for person_uuid at index $i." }
            people.add(
                ValidatedPerson(
                    personUuid = uuid,
                    editRevision = editRev,
                    displayName = displayName,
                    relationship = relationship,
                    isSelf = obj.optBoolean("is_self", false),
                    aliasesJson = aliasesRaw,
                    isIgnored = obj.optBoolean("is_ignored", false),
                    mergedIntoUuid = mergedIntoUuid,
                    deleted = obj.optBoolean("deleted", false),
                    updatedAt = updatedAt
                )
            )
        }

        val notesArr = root.getJSONArray("memory_notes")
        val notes = ArrayList<ValidatedNote>(notesArr.length())
        for (i in 0 until notesArr.length()) {
            val obj = notesArr.getJSONObject(i)
            val hash = obj.getString("file_hash").trim()
            require(hash.isNotEmpty()) { "Blank note file_hash at index $i." }
            val rev = obj.getInt("revision")
            require(rev >= 0) { "Invalid note revision at index $i." }
            val body = obj.getString("body")
            val updatedAt = optNullableStringStrict(obj, "updated_at")?.takeIf { it.isNotBlank() } ?: fallbackNow
            notes.add(ValidatedNote(hash, body, rev, updatedAt))
        }

        val corrArr = root.getJSONArray("face_corrections")
        val seenCorrections = mutableSetOf<String>()
        val corrections = ArrayList<ValidatedCorrection>(corrArr.length())
        for (i in 0 until corrArr.length()) {
            val obj = corrArr.getJSONObject(i)
            val corrUuid = obj.getString("correction_uuid").trim()
            require(corrUuid.isNotEmpty() && seenCorrections.add(corrUuid)) {
                "Blank or duplicate correction_uuid at index $i."
            }
            val hash = obj.getString("file_hash").trim()
            require(hash.isNotEmpty()) { "Blank correction file_hash at index $i." }
            val action = obj.getString("action")
            require(action in ALLOWED_ACTIONS) { "Unsupported correction action '$action' at index $i." }
            val bbox = obj.getString("bbox_norm_json")
            require(GalleryRepository.parseBbox(bbox) != null) { "Invalid bbox_norm_json at index $i." }
            val rawStatus = optNullableStringStrict(obj, "status")?.takeIf { it.isNotBlank() } ?: "applied"
            require(rawStatus in ALLOWED_STATUSES) { "Unsupported correction status '$rawStatus' at index $i." }
            val rawUpdatedAt = optNullableStringStrict(obj, "updated_at")?.takeIf { it.isNotBlank() }
            val parsedEpoch = if (rawUpdatedAt != null) {
                parseUtcIsoToEpochMillis(rawUpdatedAt)
                    ?: throw IllegalArgumentException("Invalid updated_at ISO-8601 timestamp at correction index $i.")
            } else {
                0L
            }
            val editSequence = obj.optLong("edit_sequence", 0L)
            require(editSequence >= 0L) { "Negative edit_sequence at correction index $i." }
            val editRevision = obj.optInt("edit_revision", 1)
            require(editRevision >= 0) { "Negative edit_revision at correction index $i." }
            corrections.add(
                ValidatedCorrection(
                    correctionUuid = corrUuid,
                    fileHash = hash,
                    segmentTimeSec = obj.optDouble("segment_time_sec", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                    bboxNormJson = bbox,
                    personUuid = optNullableStringStrict(obj, "person_uuid")?.takeIf { it.isNotBlank() },
                    pcPersonId = optNullableStringStrict(obj, "pc_person_id")?.takeIf { it.isNotBlank() },
                    observationId = optNullableStringStrict(obj, "observation_id")?.takeIf { it.isNotBlank() },
                    action = action,
                    status = rawStatus,
                    editRevision = editRevision,
                    updatedAt = rawUpdatedAt ?: "1970-01-01T00:00:00Z",
                    updatedAtEpochMs = parsedEpoch,
                    editSequence = editSequence
                )
            )
        }

        val rejArr = root.optJSONArray("person_rejections") ?: JSONArray()
        val rejections = ArrayList<ValidatedRejection>(rejArr.length())
        for (i in 0 until rejArr.length()) {
            val obj = rejArr.getJSONObject(i)
            val a = obj.getString("person_a_uuid").trim()
            val b = obj.getString("person_b_uuid").trim()
            require(a.isNotEmpty() && b.isNotEmpty()) { "Invalid person_rejection UUIDs at index $i." }
            val createdAt = optNullableStringStrict(obj, "created_at")?.takeIf { it.isNotBlank() } ?: fallbackNow
            if (a != b) {
                rejections.add(ValidatedRejection(a, b, createdAt))
            }
        }

        val manualArr = root.optJSONArray("manual_captions") ?: JSONArray()
        val manualCaptions = ArrayList<ValidatedManualCaption>(manualArr.length())
        for (i in 0 until manualArr.length()) {
            val obj = manualArr.getJSONObject(i)
            val hash = obj.getString("file_hash").trim()
            require(hash.isNotEmpty()) { "Blank manual_caption file_hash at index $i." }
            val startSec = obj.getDouble("start_sec")
            val endSec = obj.getDouble("end_sec")
            require(startSec.isFinite() && startSec >= 0.0) { "Invalid manual_caption start_sec at index $i." }
            require(endSec.isFinite() && endSec >= 0.0) { "Invalid manual_caption end_sec at index $i." }
            val transcript = obj.getString("transcript").trim()
            if (transcript.isNotEmpty()) {
                manualCaptions.add(ValidatedManualCaption(hash, startSec, maxOf(endSec, startSec + 1.0), transcript))
            }
        }

        val favArr = root.optJSONArray("favorite_file_hashes")
        val favoriteFileHashes = buildList {
            if (favArr != null) {
                for (i in 0 until favArr.length()) {
                    val h = favArr.optString(i).trim()
                    if (h.isNotEmpty()) add(h)
                }
            }
        }.distinct()

        return ParsedBackup(version, sourceDeviceId, people, notes, corrections, rejections, manualCaptions, favoriteFileHashes)
    }

    suspend fun previewRestore(rawJson: String): Result<RestorePreview> = withContext(Dispatchers.IO) {
        try {
            require(rawJson.length <= MAX_BACKUP_JSON_CHARS) {
                "Backup file exceeds maximum supported size (${MAX_BACKUP_JSON_CHARS / (1024 * 1024)} MB)."
            }
            val root = JSONObject(rawJson)
            val parsed = parseAndValidateBackup(root, repository.nowUtcIso())

            val allHashes = HashSet<String>().apply {
                parsed.notes.forEach { add(it.fileHash) }
                parsed.corrections.forEach { add(it.fileHash) }
                parsed.manualCaptions.forEach { add(it.fileHash) }
            }
            val existingHashes = HashSet<String>()
            allHashes.chunked(SQLITE_IN_CHUNK).forEach { chunk ->
                repository.dao.getMediaItemsByHashes(chunk).forEach { item ->
                    existingHashes.add(item.fileHash)
                }
            }

            var notesLinked = 0
            var notesWaiting = 0
            for (note in parsed.notes) {
                if (note.fileHash in existingHashes) notesLinked++ else notesWaiting++
            }

            var corrLinked = 0
            var corrWaiting = 0
            for (corr in parsed.corrections) {
                if (corr.fileHash in existingHashes) corrLinked++ else corrWaiting++
            }

            var captionsLinked = 0
            var captionsWaiting = 0
            for (mc in parsed.manualCaptions) {
                if (mc.fileHash in existingHashes) captionsLinked++ else captionsWaiting++
            }

            Result.success(
                RestorePreview(
                    formatVersion = parsed.version,
                    sourceDeviceId = parsed.sourceDeviceId,
                    peopleCount = parsed.people.size,
                    notesLinkedCount = notesLinked,
                    notesWaitingForOriginals = notesWaiting,
                    correctionsLinkedCount = corrLinked,
                    correctionsWaitingForOriginals = corrWaiting,
                    rawJson = rawJson,
                    captionsLinkedCount = captionsLinked,
                    captionsWaitingForOriginals = captionsWaiting
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Backup file is damaged or invalid: ${e.localizedMessage}"))
        }
    }

    suspend fun applyRestore(preview: RestorePreview): Result<RestoreOutcome> = withContext(Dispatchers.IO) {
        try {
            require(preview.rawJson.length <= MAX_BACKUP_JSON_CHARS) {
                "Backup file exceeds maximum supported size (${MAX_BACKUP_JSON_CHARS / (1024 * 1024)} MB)."
            }
            val now = repository.nowUtcIso()
            val root = JSONObject(preview.rawJson)
            val parsed = parseAndValidateBackup(root, now)

            var peopleApplied = 0
            var notesApplied = 0
            var correctionsApplied = 0
            val waitingHashes = mutableSetOf<String>()
            val touchedMediaIds = mutableSetOf<Long>()
            val hashesToReconcile = mutableSetOf<String>()

            repository.database.withTransaction {
                for (p in parsed.people) {
                    val existing = repository.dao.getPersonByUuid(p.personUuid)
                    if (existing == null) {
                        repository.dao.insertPerson(
                            PersonEntity(
                                personUuid = p.personUuid,
                                editRevision = p.editRevision,
                                displayName = p.displayName,
                                relationship = p.relationship,
                                isSelf = p.isSelf,
                                aliasesJson = p.aliasesJson,
                                isIgnored = p.isIgnored,
                                mergedIntoUuid = p.mergedIntoUuid,
                                deleted = p.deleted,
                                syncPending = true,
                                updatedAt = p.updatedAt
                            )
                        )
                        peopleApplied++
                    } else if (p.editRevision > existing.editRevision) {
                        repository.dao.updatePerson(
                            existing.copy(
                                editRevision = p.editRevision,
                                displayName = p.displayName,
                                relationship = p.relationship,
                                isSelf = p.isSelf,
                                aliasesJson = p.aliasesJson,
                                isIgnored = p.isIgnored,
                                mergedIntoUuid = p.mergedIntoUuid,
                                deleted = p.deleted,
                                syncPending = true,
                                updatedAt = p.updatedAt
                            )
                        )
                        touchedMediaIds.addAll(repository.dao.getMediaIdsForPerson(existing.id))
                        peopleApplied++
                    }
                }

                for (n in parsed.notes) {
                    val existing = repository.dao.getMemoryNote(n.fileHash)
                    if (existing == null || n.revision > existing.revision) {
                        repository.dao.upsertMemoryNote(
                            MemoryNoteEntity(
                                fileHash = n.fileHash,
                                body = n.body,
                                revision = n.revision,
                                updatedAt = n.updatedAt
                            )
                        )
                        notesApplied++
                    }
                    val item = repository.dao.getMediaItemByHash(n.fileHash)
                    if (item != null) touchedMediaIds.add(item.id) else waitingHashes.add(n.fileHash)
                }

                for (c in parsed.corrections) {
                    val existingCorr = repository.dao.getFaceCorrectionByUuid(c.correctionUuid)
                    val shouldApply = if (existingCorr == null) {
                        true
                    } else {
                        val existingEpoch = parseUtcIsoToEpochMillis(existingCorr.updatedAt) ?: 0L
                        val incomingIsStrictlyNewer = when {
                            c.editSequence > 0L && existingCorr.editSequence > 0L ->
                                c.editSequence > existingCorr.editSequence
                            c.editSequence > 0L && existingCorr.editSequence == 0L ->
                                c.updatedAtEpochMs >= existingEpoch
                            else ->
                                c.updatedAtEpochMs > existingEpoch
                        }
                        if (existingCorr.status == "reverted" || existingCorr.status == "superseded") {
                            incomingIsStrictlyNewer && (c.status == "reverted" || c.status == "superseded")
                        } else {
                            incomingIsStrictlyNewer
                        }
                    }

                    if (shouldApply) {
                        val preservedStatus = when (c.status) {
                            "reverted", "superseded" -> c.status
                            "applied" -> if (repository.dao.getMediaItemByHash(c.fileHash) != null) "applied" else "needs_review"
                            else -> "needs_review"
                        }
                        repository.dao.upsertFaceCorrection(
                            FaceCorrectionEntity(
                                correctionUuid = c.correctionUuid,
                                fileHash = c.fileHash,
                                segmentTimeSec = c.segmentTimeSec,
                                bboxNormJson = c.bboxNormJson,
                                personUuid = c.personUuid,
                                pcPersonId = c.pcPersonId,
                                observationId = c.observationId,
                                action = c.action,
                                status = preservedStatus,
                                editRevision = c.editRevision,
                                updatedAt = c.updatedAt,
                                editSequence = c.editSequence
                            )
                        )
                        correctionsApplied++
                        if (repository.dao.getMediaItemByHash(c.fileHash) != null) {
                            if (preservedStatus != "superseded") {
                                hashesToReconcile.add(c.fileHash)
                            }
                        } else {
                            waitingHashes.add(c.fileHash)
                        }
                    } else if (repository.dao.getMediaItemByHash(c.fileHash) == null) {
                        waitingHashes.add(c.fileHash)
                    }
                }

                for (r in parsed.rejections) {
                    if (r.personAUuid.startsWith("cluster:") || r.personBUuid.startsWith("cluster:")) continue
                    repository.dao.insertPersonRejection(
                        PersonRejectionEntity.canonical(r.personAUuid, r.personBUuid, r.createdAt)
                    )
                }

                for (mc in parsed.manualCaptions) {
                    val item = repository.dao.getMediaItemByHash(mc.fileHash)
                    if (item != null) {
                        val existingMoments = repository.dao.getMomentsForMedia(item.id)
                        val alreadyExists = existingMoments.any {
                            (it.source == "manual" || it.source == "legacy_unknown") &&
                                kotlin.math.abs(it.startSec - mc.startSec) < 0.25 &&
                                it.transcript.orEmpty().trim() == mc.transcript
                        }
                        if (!alreadyExists) {
                            repository.dao.insertVideoMoment(
                                VideoMomentEntity(
                                    mediaId = item.id,
                                    momentType = "manual_caption",
                                    startSec = mc.startSec,
                                    endSec = mc.endSec,
                                    transcript = mc.transcript,
                                    source = "manual"
                                )
                            )
                            if (item.transcriptStatus != "ready") {
                                repository.dao.updateMediaItem(item.copy(transcriptStatus = "ready", updatedAt = now))
                            }
                            touchedMediaIds.add(item.id)
                        }
                    } else {
                        repository.dao.upsertPendingManualCaption(
                            PendingManualCaptionEntity(
                                fileHash = mc.fileHash,
                                startSec = mc.startSec,
                                endSec = mc.endSec,
                                transcript = mc.transcript,
                                updatedAt = now
                            )
                        )
                        waitingHashes.add(mc.fileHash)
                    }
                }

                for (favHash in parsed.favoriteFileHashes) {
                    repository.dao.setMediaFavoriteByHash(favHash, true, now)
                }

                hashesToReconcile.forEach { fileHash ->
                    repository.reconcileFaceCorrectionsInTx(fileHash, now)
                    repository.dao.getMediaItemByHash(fileHash)?.id?.let { touchedMediaIds.add(it) }
                }
                touchedMediaIds.forEach { repository.rebuildFtsForMediaInTx(it) }
            }

            repository.bumpLibraryRevision()
            Result.success(RestoreOutcome(peopleApplied, notesApplied, correctionsApplied, waitingHashes.size))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
