package com.example.media

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import androidx.room.withTransaction
import com.example.data.GalleryRepository
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.domain.SolarCalculator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.coroutineContext

data class MediaIngestionSummary(
    val importedCount: Int,
    val skippedCount: Int
)

/**
 * Lightweight, zero-permission metadata-only media ingestor for the PC-only AI workflow.
 *
 * Extracts ONLY fast local file metadata (SHA-256 content hash, EXIF capture date & GPS,
 * solar phase, dimensions/duration, filename/album date fallback, screenshot flag) so newly
 * added photos and videos appear immediately in Photos & Albums while waiting for Home PC AI.
 * Runs zero on-device ML Kit image/OCR/face models.
 */
class MediaMetadataIngestor(
    private val context: Context,
    private val repository: GalleryRepository
) {

    suspend fun ingestPickerUris(
        uris: List<Uri>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): MediaIngestionSummary = withContext(Dispatchers.IO) {
        var imported = 0
        var skipped = 0
        val total = uris.size
        var sinceLastBump = 0
        uris.forEachIndexed { idx, uri ->
            coroutineContext.ensureActive()
            tryPersistReadGrant(uri)
            val meta = queryUriBasics(uri)
            val ok = ingestSingleFile(
                uri = uri,
                sourceKind = "picker_grant",
                displayName = meta.displayName,
                mimeType = meta.mimeType,
                albumName = inferAlbumFromName(meta.displayName),
                bucketId = inferBucketFromName(meta.displayName),
                sizeBytes = meta.sizeBytes,
                lastModifiedMs = meta.lastModifiedMs,
                bumpRevision = false
            )
            if (ok) {
                imported++
                sinceLastBump++
                if (sinceLastBump >= 50) {
                    repository.bumpLibraryRevision()
                    sinceLastBump = 0
                }
            } else {
                skipped++
            }
            onProgress(idx + 1, total)
        }
        if (sinceLastBump > 0) {
            repository.bumpLibraryRevision()
        }
        MediaIngestionSummary(importedCount = imported, skippedCount = skipped)
    }

    suspend fun ingestSafEntries(
        entries: List<SafMediaEntry>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): MediaIngestionSummary = withContext(Dispatchers.IO) {
        var imported = 0
        var skipped = 0
        var sinceLastBump = 0
        val total = entries.size
        entries.forEachIndexed { idx, entry ->
            coroutineContext.ensureActive()
            val ok = ingestSingleFile(
                uri = entry.uri,
                sourceKind = "saf_tree",
                displayName = entry.displayName,
                mimeType = entry.mimeType,
                albumName = entry.albumName,
                bucketId = entry.bucketId,
                sizeBytes = entry.sizeBytes,
                lastModifiedMs = entry.lastModifiedMs,
                bumpRevision = false
            )
            if (ok) {
                imported++
                sinceLastBump++
                if (sinceLastBump >= 50) {
                    repository.bumpLibraryRevision()
                    sinceLastBump = 0
                }
            } else {
                skipped++
            }
            onProgress(idx + 1, total)
        }
        if (sinceLastBump > 0) {
            repository.bumpLibraryRevision()
        }
        MediaIngestionSummary(importedCount = imported, skippedCount = skipped)
    }

    suspend fun ingestMediaStoreEntry(
        uri: Uri,
        displayName: String,
        mimeType: String,
        albumName: String,
        bucketId: String,
        volumeName: String,
        sizeBytes: Long,
        lastModifiedMs: Long,
        dateTakenMs: Long = 0L,
        knownWidth: Int = 0,
        knownHeight: Int = 0,
        knownDurationMs: Long = 0L,
        bumpRevision: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        ingestSingleFile(
            uri = uri,
            sourceKind = "mediastore",
            displayName = displayName,
            mimeType = mimeType,
            albumName = albumName,
            bucketId = bucketId,
            volumeName = volumeName.ifBlank { "external_primary" },
            sizeBytes = sizeBytes,
            lastModifiedMs = lastModifiedMs,
            dateTakenMs = dateTakenMs,
            knownWidth = knownWidth,
            knownHeight = knownHeight,
            knownDurationMs = knownDurationMs,
            bumpRevision = bumpRevision
        )
    }

    private suspend fun ingestSingleFile(
        uri: Uri,
        sourceKind: String,
        displayName: String,
        mimeType: String,
        albumName: String,
        bucketId: String,
        sizeBytes: Long,
        lastModifiedMs: Long,
        volumeName: String = "external_primary",
        dateTakenMs: Long = 0L,
        knownWidth: Int = 0,
        knownHeight: Int = 0,
        knownDurationMs: Long = 0L,
        bumpRevision: Boolean = true
    ): Boolean {
        val fileHash = computeSha256(uri) ?: return false
        val isVideo = mimeType.startsWith("video/", ignoreCase = true) ||
            displayName.substringAfterLast('.', "").lowercase(Locale.US) in VIDEO_EXTENSIONS
        val mediaType = if (isVideo) "video" else "image"

        var width = knownWidth
        var height = knownHeight
        var durationSec = if (knownDurationMs > 0L) knownDurationMs / 1000.0 else 0.0
        var capturedAtUtc: String? = null
        var captureDateOnly: String? = null
        var captureTimeRaw: String? = null
        var captureTimeSource = "unknown"
        var lat: Double? = null
        var lon: Double? = null

        if (!isVideo) {
            var exifOrientation = ExifInterface.ORIENTATION_NORMAL
            try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    exifOrientation = exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                    val exifW = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                    val exifH = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                    if (exifW > 0) width = exifW
                    if (exifH > 0) height = exifH
                    val exifDt = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                        ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                    val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                        ?: exif.getAttribute(ExifInterface.TAG_OFFSET_TIME)
                    if (!exifDt.isNullOrBlank()) {
                        captureTimeRaw = exifDt
                        val parsedUtc = parseExifDateToUtcIso(exifDt, offset)
                        if (parsedUtc != null) {
                            capturedAtUtc = parsedUtc
                            captureDateOnly = parsedUtc.take(10)
                            captureTimeSource = "exif"
                        }
                    }
                    val latLong = exif.latLong
                    if (latLong != null && latLong.size == 2 && latLong[0].isFinite() && latLong[1].isFinite()) {
                        if (!(latLong[0] == 0.0 && latLong[1] == 0.0)) {
                            lat = latLong[0]
                            lon = latLong[1]
                        }
                    }
                }
            } catch (_: Throwable) {
                // Corrupt EXIF headers are non-fatal; fall back to bitmap bounds + filename date
            }
            if (width <= 0 || height <= 0) {
                try {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeStream(stream, null, opts)
                        if (opts.outWidth > 0 && opts.outHeight > 0) {
                            width = opts.outWidth
                            height = opts.outHeight
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            val (normW, normH) = normalizeDimensionsForExifOrientation(width, height, exifOrientation)
            width = normW
            height = normH
        } else if (lat == null || lon == null || durationSec <= 0.0 || width <= 0 || height <= 0 || dateTakenMs <= 946684800000L) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                if (durationSec <= 0.0) {
                    durationSec = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
                }
                if (width <= 0) {
                    width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                }
                if (height <= 0) {
                    height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                }
                val videoRotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val (normW, normH) = normalizeDimensionsForVideoRotation(width, height, videoRotation)
                width = normW
                height = normH
                val videoDate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                if (!videoDate.isNullOrBlank()) {
                    captureTimeRaw = videoDate
                    parseVideoMetaDateToUtcIso(videoDate)?.let { utc ->
                        capturedAtUtc = utc
                        captureDateOnly = utc.take(10)
                        captureTimeSource = "video_meta"
                    }
                }
                val locStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
                parseIso6709Location(locStr)?.let { (vLat, vLon) ->
                    lat = vLat
                    lon = vLon
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    retriever.release()
                } catch (_: Throwable) {
                }
            }
        }

        // Date fallbacks: MediaStore DATE_TAKEN -> filename date -> file mtime -> album year
        if (capturedAtUtc == null && captureDateOnly == null && dateTakenMs > 946684800000L) {
            val takenUtc = epochMillisToUtcIso(dateTakenMs)
            capturedAtUtc = takenUtc
            captureDateOnly = takenUtc.take(10)
            captureTimeSource = "mediastore_date_taken"
        }
        if (capturedAtUtc == null && captureDateOnly == null) {
            extractDateOnlyFromFilename(displayName)?.let { d ->
                captureDateOnly = d
                captureTimeSource = "filename_date"
            }
        }
        if (capturedAtUtc == null && captureDateOnly == null && lastModifiedMs > 946684800000L) {
            val mtimeUtc = epochMillisToUtcIso(lastModifiedMs)
            capturedAtUtc = mtimeUtc
            captureDateOnly = mtimeUtc.take(10)
            captureTimeSource = "file_mtime"
        }
        if (capturedAtUtc == null && captureDateOnly == null) {
            extractYearFromAlbum(albumName)?.let { yr ->
                captureDateOnly = "$yr-01-01"
                captureTimeSource = "album_year_approx"
            }
        }

        val solar = SolarCalculator.classifyFromUtcAndCoords(capturedAtUtc, lat, lon)
            .takeIf { it.phase != "unknown" }

        val isScreenshot = detectScreenshot(displayName, albumName)
        val now = repository.nowUtcIso()

        repository.database.withTransaction {
            val excluded = repository.isBucketExcludedInTx(volumeName, bucketId, albumName)
            val existing = repository.dao.getMediaItemByHash(fileHash)
            val mediaId = if (existing == null) {
                val insertedId = repository.dao.insertMediaItem(
                    MediaItemEntity(
                        fileHash = fileHash,
                        captureTimeRaw = captureTimeRaw,
                        captureDateOnly = captureDateOnly,
                        captureTimeSource = captureTimeSource,
                        mediaType = mediaType,
                        width = width,
                        height = height,
                        durationSec = durationSec,
                        capturedAtUtc = capturedAtUtc,
                        lat = lat,
                        lon = lon,
                        solarPhase = solar?.phase ?: "unknown",
                        solarElevation = solar?.elevationDeg,
                        solarSource = if (solar != null) "exif_gps_noaa" else null,
                        isScreenshot = isScreenshot,
                        transcriptStatus = if (isVideo) "pending" else "na",
                        pcAnalysisState = if (excluded) "excluded" else "pending_pc",
                        updatedAt = now
                    )
                )
                if (insertedId > 0L) insertedId
                else repository.dao.getMediaItemByHash(fileHash)?.id
                    ?: throw IllegalStateException("Failed to insert or reload media_item for hash $fileHash")
            } else {
                val hasExistingPcResults = existing.sceneDescription.isNotBlank() ||
                    existing.visualLabels.isNotBlank() ||
                    existing.ocrText.isNotBlank()
                val mergedState = when {
                    existing.pcAnalysisState == "excluded" && !excluded ->
                        if (hasExistingPcResults) "ready" else "pending_pc"
                    else -> existing.pcAnalysisState
                }
                val applySolar = existing.solarPhase == "unknown" && solar != null
                repository.dao.updateMediaItem(
                    existing.copy(
                        width = if (existing.width > 0) existing.width else width,
                        height = if (existing.height > 0) existing.height else height,
                        durationSec = if (existing.durationSec > 0.0) existing.durationSec else durationSec,
                        captureTimeRaw = existing.captureTimeRaw ?: captureTimeRaw,
                        capturedAtUtc = existing.capturedAtUtc ?: capturedAtUtc,
                        captureDateOnly = existing.captureDateOnly ?: captureDateOnly,
                        captureTimeSource = if (existing.captureTimeSource == "unknown") captureTimeSource else existing.captureTimeSource,
                        lat = existing.lat ?: lat,
                        lon = existing.lon ?: lon,
                        solarPhase = if (applySolar) solar!!.phase else existing.solarPhase,
                        solarElevation = if (applySolar) solar!!.elevationDeg else existing.solarElevation,
                        solarSource = if (applySolar) "exif_gps_noaa" else existing.solarSource,
                        isScreenshot = existing.isScreenshot || isScreenshot,
                        pcAnalysisState = mergedState,
                        updatedAt = now
                    )
                )
                existing.id
            }

            val existingCopy = repository.dao.getMediaCopyByUri(uri.toString())
            if (existingCopy == null || existingCopy.copyRemovalState == "active") {
                repository.dao.upsertMediaCopy(
                    MediaCopyEntity(
                        mobileUri = uri.toString(),
                        mediaId = mediaId,
                        sourceKind = sourceKind,
                        volumeName = volumeName,
                        bucketId = bucketId,
                        sizeBytes = sizeBytes,
                        modifiedEpoch = lastModifiedMs / 1000L,
                        album = albumName,
                        displayName = displayName,
                        accessible = true,
                        copyRemovalState = existingCopy?.copyRemovalState ?: "active",
                        removedAtUtc = existingCopy?.removedAtUtc
                    )
                )
            }

            // Reconcile any restored pending manual captions or face corrections waiting on this file_hash
            repository.reconcilePendingManualCaptionsForMediaInTx(mediaId, fileHash)
            repository.reconcileFaceCorrectionsInTx(fileHash, now)
            repository.rebuildFtsForMediaInTx(mediaId)
            existingCopy?.mediaId?.let { oldMediaId ->
                if (oldMediaId != mediaId) {
                    repository.rebuildFtsForMediaInTx(oldMediaId)
                }
            }
        }
        if (bumpRevision) {
            repository.bumpLibraryRevision()
        }
        return true
    }

    private fun tryPersistReadGrant(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
    }

    private data class UriBasics(
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    private fun queryUriBasics(uri: Uri): UriBasics {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "media_item"
        var size = 0L
        val mime = context.contentResolver.getType(uri) ?: ""
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0 && !c.isNull(nIdx)) {
                        c.getString(nIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        } catch (_: Exception) {
        }
        return UriBasics(name, mime, size, 0L)
    }

    private suspend fun computeSha256(uri: Uri): String? {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val read = stream.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            } ?: return null
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "mkv", "webm", "3gp", "avi", "m4v")
        private val FILENAME_DATE_REGEX = Regex("""(?<!\d)(19\d{2}|20\d{2})[-_.]?(0[1-9]|1[0-2])[-_.]?(0[1-9]|[12]\d|3[01])(?!\d)""")
        private val ALBUM_YEAR_REGEX = Regex("""(?<!\d)(19\d{2}|20\d{2})(?!\d)""")
        private val ISO6709_REGEX = Regex("""([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)""")

        fun detectScreenshot(displayName: String, albumName: String): Boolean {
            val lowerName = displayName.lowercase(Locale.US)
            val lowerAlbum = albumName.lowercase(Locale.US)
            return lowerAlbum.contains("screenshot") ||
                lowerName.startsWith("screenshot") ||
                lowerName.startsWith("screen_shot") ||
                lowerName.startsWith("screenrecording") ||
                lowerName.contains("_screenshot")
        }

        private fun inferAlbumFromName(displayName: String): String {
            val lower = displayName.lowercase(Locale.US)
            return when {
                lower.startsWith("screenshot") -> "Screenshots"
                lower.contains("-wa") -> "WhatsApp"
                else -> "Selected Photos"
            }
        }

        private fun inferBucketFromName(displayName: String): String {
            val album = inferAlbumFromName(displayName)
            return "picker_${album.lowercase(Locale.US).replace(' ', '_')}"
        }

        fun extractDateOnlyFromFilename(displayName: String): String? {
            val m = FILENAME_DATE_REGEX.find(displayName) ?: return null
            return "${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3]}"
        }

        fun extractYearFromAlbum(albumName: String): String? {
            return ALBUM_YEAR_REGEX.find(albumName)?.groupValues?.get(1)
        }

        private fun parseExifDateToUtcIso(raw: String, offset: String?): String? {
            return try {
                val cleaned = raw.trim()
                if (cleaned.startsWith("0000")) return null
                val tz = if (!offset.isNullOrBlank() && Regex("""[+-]\d{2}:\d{2}""").matches(offset.trim())) {
                    TimeZone.getTimeZone("GMT${offset.trim()}")
                } else {
                    TimeZone.getDefault()
                }
                val parser = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply {
                    isLenient = false
                    timeZone = tz
                }
                val date = parser.parse(cleaned) ?: return null
                val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                    time = date
                }
                val year = cal.get(java.util.Calendar.YEAR)
                if (year !in 1970..2100) return null
                epochMillisToUtcIso(date.time)
            } catch (_: Exception) {
                null
            }
        }

        private fun parseVideoMetaDateToUtcIso(raw: String): String? {
            val trimmed = raw.trim()
            val patterns = listOf("yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
            for (p in patterns) {
                try {
                    val sdf = SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                    val d = sdf.parse(trimmed) ?: continue
                    return epochMillisToUtcIso(d.time)
                } catch (_: Exception) {
                }
            }
            return null
        }

        private fun parseIso6709Location(raw: String?): Pair<Double, Double>? {
            if (raw.isNullOrBlank()) return null
            val m = ISO6709_REGEX.find(raw.trim()) ?: return null
            val lat = m.groupValues[1].toDoubleOrNull() ?: return null
            val lon = m.groupValues[2].toDoubleOrNull() ?: return null
            if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) return null
            return lat to lon
        }

        private fun epochMillisToUtcIso(ms: Long): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return sdf.format(Date(ms))
        }

        private fun parseUtcEpochMillis(iso: String): Long? {
            return try {
                val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                sdf.parse(iso)?.time
            } catch (_: Exception) {
                null
            }
        }

        internal fun normalizeDimensionsForExifOrientation(
            width: Int,
            height: Int,
            orientation: Int
        ): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return width to height
            return when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90,
                ExifInterface.ORIENTATION_ROTATE_270,
                ExifInterface.ORIENTATION_TRANSPOSE,
                ExifInterface.ORIENTATION_TRANSVERSE -> height to width
                else -> width to height
            }
        }

        internal fun normalizeDimensionsForVideoRotation(
            width: Int,
            height: Int,
            rotationDegrees: Int
        ): Pair<Int, Int> {
            if (width <= 0 || height <= 0) return width to height
            val normalized = ((rotationDegrees % 360) + 360) % 360
            return if (normalized == 90 || normalized == 270) height to width else width to height
        }
    }
}
