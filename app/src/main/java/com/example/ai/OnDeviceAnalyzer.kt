package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import androidx.room.withTransaction
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRefCropEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.VideoSegmentEntity
import com.example.data.prefs.OperatingMode
import com.example.domain.SolarCalculator
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class IngestionSummary(
    val importedCount: Int,
    val analyzedOnDeviceCount: Int,
    val pendingPcCount: Int,
    val facesDetectedCount: Int
)

/**
 * Performs 100% offline media ingestion and on-device AI analysis:
 * - Streaming SHA-256 content hashing + 64-bit dHash (temporally bounded burst grouping & edit-copy detection)
 * - EXIF orientation-aware bitmap decoding, true EXIF offset-to-UTC conversion, offline GPS locality lookup,
 *   strict WhatsApp date-only filename fallback, and NOAA solar classification
 * - ML Kit Image Labeling + Latin/Devanagari OCR + Face Detection with geometric/gradient descriptors
 *   and rejection-aware conservative clustering
 */
class OnDeviceAnalyzer(
    private val context: Context,
    private val repository: GalleryRepository,
    private val embeddingEngine: EmbeddingGemmaEngine? = null
) {
    private var labelerInit = false
    private val imageLabeler by lazy {
        labelerInit = true
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(0.58f)
                .build()
        )
    }

    private var latinInit = false
    private val latinTextRecognizer by lazy {
        latinInit = true
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private var devInit = false
    private val devanagariTextRecognizer by lazy {
        devInit = true
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    private var faceInit = false
    private val faceDetector by lazy {
        faceInit = true
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.08f)
                .build()
        )
    }

    fun close() {
        try { if (labelerInit) imageLabeler.close() } catch (_: Throwable) {}
        try { if (latinInit) latinTextRecognizer.close() } catch (_: Throwable) {}
        try { if (devInit) devanagariTextRecognizer.close() } catch (_: Throwable) {}
        try { if (faceInit) faceDetector.close() } catch (_: Throwable) {}
    }

    suspend fun ingestSelectedUris(
        uris: List<Uri>,
        albumName: String = "Selected Photos",
        bucketId: String = "selected_${albumName.lowercase().replace(Regex("[^a-z0-9]+"), "_")}",
        operatingMode: OperatingMode,
        enableVisual: Boolean,
        enableFaces: Boolean,
        isPaused: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): IngestionSummary = withContext(Dispatchers.IO) {
        var imported = 0
        uris.forEach { uri ->
            yield()
            try {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: SecurityException) {
                }
                val res = ingestSingleUri(
                    uri = uri,
                    albumName = albumName,
                    bucketId = bucketId,
                    sourceKind = "picker_grant",
                    operatingMode = operatingMode,
                    enableVisual = enableVisual,
                    enableFaces = enableFaces,
                    deferAiAnalysis = true
                )
                if (res.imported) imported++
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
        }

        var facesTotal = 0
        val analyzed = if (!isPaused()) {
            analyzePendingOnDeviceInternal(
                enableVisual = enableVisual,
                enableFaces = enableFaces,
                isPaused = isPaused,
                onProgress = onProgress
            ).also { facesTotal = it.second }.first
        } else 0

        val remainingPending = repository.dao.getItemsNeedingLocalAnalysis().size
        IngestionSummary(imported, analyzed, remainingPending, facesTotal)
    }

    suspend fun ingestSafFolderEntries(
        entries: List<com.example.media.SafMediaEntry>,
        operatingMode: OperatingMode,
        enableVisual: Boolean,
        enableFaces: Boolean,
        isPaused: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): IngestionSummary = withContext(Dispatchers.IO) {
        var imported = 0

        entries.forEach { entry ->
            yield()
            try {
                val res = ingestSingleUri(
                    uri = entry.uri,
                    albumName = entry.albumName,
                    bucketId = entry.bucketId,
                    legacyBucketId = entry.legacyBucketId,
                    sourceKind = "saf_tree",
                    operatingMode = operatingMode,
                    enableVisual = enableVisual,
                    enableFaces = enableFaces,
                    deferAiAnalysis = true,
                    modifiedEpochOverride = (entry.lastModifiedMs / 1000L).takeIf { it > 0L },
                    sizeBytesOverride = entry.sizeBytes.takeIf { it > 0L }
                )
                if (res.imported) imported++
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
        }

        var facesTotal = 0
        val analyzed = if (!isPaused()) {
            analyzePendingOnDeviceInternal(
                enableVisual = enableVisual,
                enableFaces = enableFaces,
                isPaused = isPaused,
                onProgress = onProgress
            ).also { facesTotal = it.second }.first
        } else 0

        val remainingPending = repository.dao.getItemsNeedingLocalAnalysis().size
        IngestionSummary(imported, analyzed, remainingPending, facesTotal)
    }

    suspend fun analyzePendingOnDevice(
        enableVisual: Boolean = true,
        enableFaces: Boolean = true,
        isPaused: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Int = analyzePendingOnDeviceInternal(enableVisual, enableFaces, isPaused, onProgress).first

    private suspend fun isCopyExcludedIncludingLegacy(copy: com.example.data.db.MediaCopyEntity): Boolean {
        if (repository.dao.isAlbumExcluded(copy.volumeName, copy.bucketId)) return true
        val legacyUnderscore = com.example.media.SafFolderScanner.deriveLegacyBucketId(copy.album)
        if (repository.dao.isAlbumExcluded(copy.volumeName, legacyUnderscore)) return true
        val legacySpace = "saf_${copy.album.trim().lowercase()}"
        if (legacySpace != legacyUnderscore && repository.dao.isAlbumExcluded(copy.volumeName, legacySpace)) return true
        return false
    }

    private suspend fun hasEligibleCopyForMedia(mediaId: Long): Boolean {
        if (repository.dao.countEligibleCopiesForMedia(mediaId) <= 0) return false
        return repository.dao.getCopiesForMedia(mediaId).any {
            it.accessible && it.copyRemovalState == "active" && !isCopyExcludedIncludingLegacy(it)
        }
    }

    private suspend fun analyzePendingOnDeviceInternal(
        enableVisual: Boolean,
        enableFaces: Boolean,
        isPaused: () -> Boolean,
        onProgress: (done: Int, total: Int) -> Unit
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val pending = repository.dao.getItemsNeedingLocalAnalysis()
        if (pending.isEmpty()) return@withContext 0 to 0
        var count = 0
        var facesTotal = 0
        pending.forEachIndexed { idx, item ->
            yield()
            if (isPaused() || isThermallyThrottled()) return@withContext count to facesTotal
            try {
                // F20: find ANY eligible non-excluded active copy (never stop at an excluded first copy!)
                val copies = repository.dao.getCopiesForMedia(item.id)
                    .filter { it.accessible && it.copyRemovalState == "active" }
                var eligibleCopy: MediaCopyEntity? = null
                for (c in copies) {
                    if (!isCopyExcludedIncludingLegacy(c)) {
                        eligibleCopy = c
                        break
                    }
                }
                if (eligibleCopy != null) {
                    val uri = Uri.parse(eligibleCopy.mobileUri)
                    facesTotal += runOnDeviceAnalysisForItem(item, uri, enableVisual, enableFaces)
                    count++
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
            onProgress(idx + 1, pending.size)
            delay(35L)
        }
        count to facesTotal
    }

    suspend fun backfillMissingEmbeddingsOnDevice(
        isPaused: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Int = withContext(Dispatchers.IO) {
        val engine = embeddingEngine ?: return@withContext 0
        if (!engine.isModelReady()) return@withContext 0
        val candidates = repository.dao.getMediaItemsMissingEmbeddings()
        if (candidates.isEmpty()) return@withContext 0
        var updated = 0
        val now = repository.nowUtcIso()
        candidates.forEachIndexed { idx, item ->
            yield()
            if (isPaused() || isThermallyThrottled()) return@withContext updated
            val copies = repository.dao.getCopiesForMedia(item.id)
                .filter { it.accessible && it.copyRemovalState == "active" }
            var eligibleCopy: MediaCopyEntity? = null
            for (c in copies) {
                if (!isCopyExcludedIncludingLegacy(c)) {
                    eligibleCopy = c
                    break
                }
            }
            if (eligibleCopy == null) return@forEachIndexed

            val uri = Uri.parse(eligibleCopy.mobileUri)
            val isVideo = item.mediaType == "video"
            val bmp = if (!isVideo) decodeScaledBitmap(uri, 720) else extractVideoFrame(uri, 500_000L)
            try {
                if (bmp != null) {
                    val vec = engine.embedImage(bmp)
                    if (vec != null && hasEligibleCopyForMedia(item.id)) {
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = item.id,
                                segmentId = null,
                                modality = if (isVideo) "video_frame" else "image",
                                modelId = EmbeddingGemmaEngine.MODEL_ID,
                                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                                dims = vec.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                                updatedAt = now
                            )
                        )
                        updated++
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            } finally {
                bmp?.recycle()
            }
            onProgress(idx + 1, candidates.size)
            delay(40L)
        }
        updated
    }

    private data class SingleIngestResult(
        val imported: Boolean,
        val analyzedOnDevice: Boolean,
        val facesDetected: Int
    )

    private suspend fun ingestSingleUri(
        uri: Uri,
        albumName: String,
        bucketId: String,
        legacyBucketId: String? = null,
        sourceKind: String = "picker_grant",
        operatingMode: OperatingMode,
        enableVisual: Boolean,
        enableFaces: Boolean,
        deferAiAnalysis: Boolean = false,
        modifiedEpochOverride: Long? = null,
        sizeBytesOverride: Long? = null
    ): SingleIngestResult {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty()
        val isVideo = mime.startsWith("video/")
        val (displayName, queriedSize) = queryDisplayNameAndSize(uri)
        val sizeBytes = sizeBytesOverride ?: queriedSize
        // Never fabricate a random UUID hash if the URI cannot be opened
        val fileHash = computeSha256(uri) ?: return SingleIngestResult(false, false, 0)
        val now = repository.nowUtcIso()

        // R04: Honor both new hashed SAF bucket IDs AND legacy saf_<album> exclusions on upgrade!
        val matchedExclusion = repository.dao.findExcludedAlbumByBucketOrLegacy(
            volumeName = "external_primary",
            bucketId = bucketId,
            legacyBucketId = legacyBucketId ?: bucketId
        )
        if (matchedExclusion != null && matchedExclusion.bucketId != bucketId) {
            repository.dao.upsertExcludedAlbum(
                matchedExclusion.copy(bucketId = bucketId, excludedAt = now)
            )
        }
        val isExcluded = matchedExclusion != null
        val existingCopyBeforeIngest = repository.dao.getMediaCopyByUri(uri.toString())
        val preservedRemovalState = existingCopyBeforeIngest?.copyRemovalState ?: "active"
        val preservedRemovedAt = existingCopyBeforeIngest?.removedAtUtc
        val isUserRemovedCopy = preservedRemovalState != "active"
        val isScreenshot = displayName.contains("screenshot", ignoreCase = true) ||
            albumName.contains("screenshot", ignoreCase = true)

        var width = 0
        var height = 0
        var durationSec = 0.0
        var captureRaw: String? = null
        var captureUtc: String? = null
        var captureDateOnly: String? = null
        var captureSource = "unknown"
        var lat: Double? = null
        var lon: Double? = null
        var photoPhash: Long? = null

        if (!isVideo) {
            try {
                resolver.openInputStream(uri)?.use { stream ->
                    val exif = ExifInterface(stream)
                    val rawW = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                    val rawH = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                    val orientation = exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                    val swapped = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
                        orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
                        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
                        orientation == ExifInterface.ORIENTATION_TRANSVERSE
                    width = if (swapped) rawH else rawW
                    height = if (swapped) rawW else rawH

                    val dt = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                        ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                    val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                        ?: exif.getAttribute(ExifInterface.TAG_OFFSET_TIME)
                    if (!dt.isNullOrBlank()) {
                        captureRaw = dt
                        // F23: Convert real EXIF offset to UTC; if offset missing, keep captureDateOnly + captureRaw without fabricating Z!
                        val utcConverted = convertExifToUtcIso(dt, offset)
                        if (utcConverted != null) {
                            captureUtc = utcConverted
                            captureDateOnly = utcConverted.take(10)
                            captureSource = "exif_with_offset"
                        } else {
                            captureDateOnly = extractExifDateOnly(dt)
                            captureUtc = null
                            captureSource = "exif_local"
                        }
                    }
                    val latLon = exif.latLong
                    if (latLon != null && latLon.size == 2) {
                        lat = latLon[0]
                        lon = latLon[1]
                    }
                }
            } catch (_: Exception) {
                // Corrupt or unsupported EXIF header must never drop a valid photo during ingestion
            }
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                durationSec = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L) / 1000.0
                width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rawDate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                if (!rawDate.isNullOrBlank()) {
                    captureRaw = rawDate
                    captureUtc = parseQuickTimeDate(rawDate)
                    captureDateOnly = captureUtc?.take(10)
                    captureSource = "container_date"
                }
                val locStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
                parseIso6709Location(locStr)?.let { (la, lo) ->
                    lat = la
                    lon = lo
                }
            } catch (_: Exception) {
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }

        if (captureUtc == null && captureDateOnly == null) {
            SolarCalculator.parseFilenameDateFallback(displayName)?.let { fallback ->
                captureRaw = fallback.captureTimeRaw
                captureDateOnly = fallback.captureDateOnly
                captureUtc = null
                captureSource = fallback.source
            }
        }

        if (captureUtc == null && captureDateOnly == null) {
            SolarCalculator.parseAlbumYearFallback(albumName)?.let { albumHint ->
                captureRaw = albumHint.captureTimeRaw
                captureDateOnly = albumHint.captureDateOnly
                captureSource = albumHint.source
            }
        }

        // Solar classification: NOAA solar angle when true UTC+GPS exist, else local EXIF clock hour (works even without offset!)
        val solar = SolarCalculator.classifyFromUtcAndCoords(captureUtc, lat, lon).let { exact ->
            if (exact.phase != "unknown") exact
            else if (captureSource == "exif_with_offset" || captureSource == "exif_local") {
                SolarCalculator.classifyFromLocalClockHour(captureRaw)
            } else exact
        }

        // Audit1 #19: Reverse-geocode GPS coordinates offline first, else infer from nearby/album place
        val resolvedPlaceName = if (lat != null && lon != null) {
            resolvePlaceFromCoordsOffline(lat!!, lon!!) ?: inferNearbyOrAlbumPlace(captureUtc, albumName)
        } else {
            inferNearbyOrAlbumPlace(captureUtc, albumName)
        }

        val decodedBitmap = if (!deferAiAnalysis && !isExcluded && !isUserRemovedCopy) {
            if (!isVideo) decodeScaledBitmap(uri, 720) else extractVideoFrame(uri, 0L)
        } else null
        try {
            if (decodedBitmap != null) {
                if (width == 0) width = decodedBitmap.width
                if (height == 0) height = decodedBitmap.height
                if (!isVideo) {
                    photoPhash = computeDHash64(decodedBitmap)
                }
            }

            // F33: Temporally bounded burst grouping
            val burstGroupId = if (!isVideo && photoPhash != null) {
                findMatchingBurstGroup(photoPhash, captureUtc, captureDateOnly)
            } else null

            val shouldAnalyzeLocally = !isExcluded && !isUserRemovedCopy && !deferAiAnalysis
            val initialIndexTier = if (isExcluded) "excluded" else "pending_pc_sync"

            var mediaId = 0L
            repository.database.withTransaction {
                val existing = repository.dao.getMediaItemByHash(fileHash)
                mediaId = if (existing != null) {
                    // F21: Revive a previously excluded item if a new eligible active copy appears!
                    if (existing.indexTier == "excluded" && !isExcluded && !isUserRemovedCopy) {
                        repository.dao.updateMediaItem(
                            existing.copy(
                                indexTier = "pending_pc_sync",
                                placeName = existing.placeName ?: resolvedPlaceName,
                                updatedAt = now
                            )
                        )
                    } else if (existing.placeName.isNullOrBlank() && !resolvedPlaceName.isNullOrBlank()) {
                        repository.dao.updateMediaItem(existing.copy(placeName = resolvedPlaceName, updatedAt = now))
                    }
                    existing.id
                } else {
                    repository.dao.insertMediaItem(
                        MediaItemEntity(
                            fileHash = fileHash,
                            photoPhash = photoPhash,
                            captureTimeRaw = captureRaw,
                            captureDateOnly = captureDateOnly,
                            captureTimeSource = captureSource,
                            mediaType = if (isVideo) "video" else "image",
                            width = width,
                            height = height,
                            durationSec = durationSec,
                            capturedAtUtc = captureUtc,
                            lat = lat,
                            lon = lon,
                            placeName = resolvedPlaceName,
                            solarPhase = solar.phase,
                            solarElevation = solar.elevationDeg,
                            solarSource = solar.source.takeIf { it != "unknown" },
                            isScreenshot = isScreenshot,
                            burstGroupId = burstGroupId,
                            transcriptStatus = if (isVideo) {
                                if (operatingMode == OperatingMode.PC_ASSISTED) "pending" else "unavailable"
                            } else "na",
                            indexTier = initialIndexTier,
                            updatedAt = now
                        )
                    )
                }

                // R08: Preserve copyRemovalState/removedAtUtc on refresh so removed copies are never silently resurrected
                repository.dao.upsertMediaCopy(
                    MediaCopyEntity(
                        mobileUri = uri.toString(),
                        mediaId = mediaId,
                        sourceKind = sourceKind,
                        volumeName = "external_primary",
                        bucketId = bucketId,
                        sizeBytes = sizeBytes,
                        modifiedEpoch = modifiedEpochOverride ?: (System.currentTimeMillis() / 1000L),
                        album = albumName,
                        displayName = displayName,
                        accessible = true,
                        copyRemovalState = preservedRemovalState,
                        removedAtUtc = preservedRemovedAt
                    )
                )
                repository.dao.upsertProcessingStatus(
                    ProcessingStatusEntity(
                        mediaId = mediaId,
                        stage = "metadata",
                        state = "done",
                        producerVersion = "android_meta_v2",
                        settingsDigest = "exif+noaa+wa_date_only+geo",
                        reason = if (lat == null) "GPS missing" else null,
                        updatedAt = now
                    )
                )
                // Attach any manual captions previously restored from backup before this media file was scanned
                repository.reconcilePendingManualCaptionsInTransaction(fileHash, now)
            }

            var facesDetected = 0
            if (shouldAnalyzeLocally) {
                val freshItem = repository.dao.getMediaItemById(mediaId)
                if (freshItem != null) {
                    facesDetected = runOnDeviceAnalysisForItem(
                        item = freshItem,
                        uri = uri,
                        enableVisual = enableVisual,
                        enableFaces = enableFaces,
                        preDecodedBitmap = decodedBitmap
                    )
                }
            } else {
                repository.rebuildFtsForMedia(mediaId)
            }

            return SingleIngestResult(
                imported = !isUserRemovedCopy,
                analyzedOnDevice = shouldAnalyzeLocally,
                facesDetected = facesDetected
            )
        } finally {
            decodedBitmap?.recycle()
        }
    }

    /**
     * Runs on-device ML Kit visual labeling + OCR + face detection/clustering on a photo or
     * sampled video keyframes (processing one frame at a time to avoid peak memory spikes).
     * Serialized via [analysisMutex] and clears prior unlocked faces before inserting new ones
     * so concurrent foreground/WorkManager runs NEVER create duplicate faces (F19).
     */
    suspend fun runOnDeviceAnalysisForItem(
        item: MediaItemEntity,
        uri: Uri,
        enableVisual: Boolean,
        enableFaces: Boolean,
        preDecodedBitmap: Bitmap? = null
    ): Int = withContext(Dispatchers.IO) {
        val now = repository.nowUtcIso()
        val isVideo = item.mediaType == "video"
        val discoveredLabels = linkedSetOf<String>()
        val discoveredMoods = linkedSetOf<String>()
        val discoveredOcrLines = linkedSetOf<String>()
        val detectedFaceSpecs = mutableListOf<DetectedFaceSpec>()
        val frameEmbeddings = mutableListOf<Pair<Double, FloatArray>>()
        var visualSolarFallback: String? = null
        var computedPhash = item.photoPhash
        var decodedAnyFrame = false

        try {
            val sampleTimes = if (!isVideo) {
                listOf(0.0)
            } else {
                val dur = item.durationSec.coerceAtLeast(1.0)
                listOf(0.5, dur * 0.5, (dur - 0.5).coerceAtLeast(0.5)).distinct()
            }

            for ((frameIdx, timestampSec) in sampleTimes.withIndex()) {
                val isPreDecoded = !isVideo && frameIdx == 0 && preDecodedBitmap != null
                val bmp = when {
                    isPreDecoded -> preDecodedBitmap
                    !isVideo -> decodeScaledBitmap(uri, 720)
                    else -> extractVideoFrame(uri, (timestampSec * 1_000_000L).toLong())
                } ?: continue

                decodedAnyFrame = true
                try {
                    if (!isVideo && computedPhash == null) {
                        computedPhash = computeDHash64(bmp)
                    }
                    val inputImage = InputImage.fromBitmap(bmp, 0)

                    if (enableVisual) {
                        try {
                            val labels = imageLabeler.process(inputImage).awaitResult()
                            labels.filter { it.confidence >= 0.58f }.forEach { lbl ->
                                discoveredLabels.add(lbl.text.lowercase())
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                        }

                        try {
                            val latinRes = latinTextRecognizer.process(inputImage).awaitResult()
                            latinRes.textBlocks.forEach { block ->
                                val clean = block.text.trim().replace(Regex("\\s+"), " ")
                                if (clean.length >= 2) discoveredOcrLines.add(clean)
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                        }

                        try {
                            val devRes = devanagariTextRecognizer.process(inputImage).awaitResult()
                            devRes.textBlocks.forEach { block ->
                                val clean = block.text.trim().replace(Regex("\\s+"), " ")
                                if (clean.length >= 2) discoveredOcrLines.add(clean)
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                        }

                        if (embeddingEngine?.isModelReady() == true) {
                            embeddingEngine.embedImage(bmp)?.let { vec ->
                                frameEmbeddings.add(timestampSec to vec)
                            }
                        }

                        if (item.solarPhase == "unknown" && visualSolarFallback == null) {
                            val lum = SolarCalculator.classifyFromBitmapLuminance(bmp)
                            if (lum.phase != "unknown") visualSolarFallback = lum.phase
                        }
                    }

                    if (enableFaces) {
                        try {
                            val faces = faceDetector.process(inputImage).awaitResult()
                            for (face in faces) {
                                val smileProb = face.smilingProbability ?: -1f
                                if (smileProb >= 0.72f) {
                                    discoveredMoods.add("smiling")
                                    discoveredMoods.add("happy")
                                }
                                if (smileProb >= 0.90f) {
                                    discoveredMoods.add("laughing")
                                    discoveredMoods.add("joyful")
                                }
                                val leftEye = face.leftEyeOpenProbability ?: -1f
                                val rightEye = face.rightEyeOpenProbability ?: -1f
                                if (leftEye in 0f..0.25f && rightEye in 0f..0.25f) {
                                    discoveredMoods.add("eyes closed")
                                }

                                val box = face.boundingBox
                                if (box.width() < 36 || box.height() < 36) continue
                                val x1 = (box.left.toFloat() / bmp.width).coerceIn(0f, 1f)
                                val y1 = (box.top.toFloat() / bmp.height).coerceIn(0f, 1f)
                                val x2 = (box.right.toFloat() / bmp.width).coerceIn(0f, 1f)
                                val y2 = (box.bottom.toFloat() / bmp.height).coerceIn(0f, 1f)
                                val frontality = (1f - (abs(face.headEulerAngleY) + abs(face.headEulerAngleZ)) / 90f)
                                    .coerceIn(0.1f, 1f)
                                val areaRatio = ((x2 - x1) * (y2 - y1)).coerceIn(0.01f, 1f)
                                val quality = frontality * 0.65f + sqrt(areaRatio) * 0.35f
                                val descriptor = computeCompactFaceDescriptor(bmp, x1, y1, x2, y2, face)
                                detectedFaceSpecs.add(
                                    DetectedFaceSpec(
                                        timestampSec = timestampSec,
                                        bboxNorm = floatArrayOf(x1, y1, x2, y2),
                                        qualityScore = quality,
                                        descriptor = descriptor,
                                        cropBitmap = cropSafeFace(bmp, x1, y1, x2, y2)
                                    )
                                )
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    if (!isPreDecoded) bmp.recycle()
                }
            }

            if (!decodedAnyFrame) {
                // R23 / AI-NEW-M2: Never falsely promote unreadable media to mobile_draft/done!
                // Record failed_retryable up to 3 attempts, then failed_permanent so poison items don't loop.
                analysisMutex.withLock {
                    repository.database.withTransaction {
                        val priorVisual = repository.dao.getProcessingStatusForMedia(item.id)
                            .firstOrNull { it.stage == "visual" }
                        val prevAttempts = priorVisual?.settingsDigest
                            ?.removePrefix("decode_fail_")
                            ?.toIntOrNull()
                            ?: 0
                        val nextAttempts = prevAttempts + 1
                        val failState = if (nextAttempts >= 3) "failed_permanent" else "failed_retryable"
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = item.id,
                                stage = "visual",
                                state = failState,
                                producerVersion = "mlkit_labeler_v1",
                                settingsDigest = "decode_fail_$nextAttempts",
                                reason = "Could not decode preview frame (attempt $nextAttempts/3)",
                                updatedAt = now
                            )
                        )
                    }
                }
                repository.rebuildFtsForMedia(item.id)
                return@withContext 0
            }

            val ocrCombined = discoveredOcrLines.joinToString(" | ").take(1200)
            detectOcrCategoryTags(ocrCombined).forEach { discoveredLabels.add(it) }
            val ocrDateFallback = if (item.capturedAtUtc == null && item.captureDateOnly == null) {
                SolarCalculator.parseOcrPrintedDateStamp(ocrCombined)
            } else null

            val textEmbedding = if (embeddingEngine?.isModelReady() == true && ocrCombined.length >= 12) {
                embeddingEngine.embedTextDocument(item.placeName, ocrCombined)
            } else null

            if (!hasEligibleCopyForMedia(item.id)) {
                return@withContext 0
            }

            // F19: Serialize DB commit across foreground/WorkManager to avoid duplicate faces/keyframes
            analysisMutex.withLock {
                repository.database.withTransaction {
                    val existingItem = repository.dao.getMediaItemById(item.id) ?: return@withTransaction
                    if (existingItem.indexTier == "excluded") return@withTransaction

                    val computedBurstId = if (!isVideo && existingItem.burstGroupId == null && computedPhash != null) {
                        findMatchingBurstGroup(
                            phash = computedPhash,
                            captureUtc = existingItem.capturedAtUtc,
                            captureDateOnly = existingItem.captureDateOnly,
                            excludeMediaId = existingItem.id
                        )
                    } else existingItem.burstGroupId

                    val isAlreadyPcTier = existingItem.indexTier == "pc_hd" || existingItem.indexTier == "pc_partial"
                    val labelCsv = discoveredLabels.joinToString(", ")
                    val moodCsv = discoveredMoods.joinToString(", ")
                    val fallbackSolar = visualSolarFallback
                    val updatedSolarPhase = if (existingItem.solarPhase == "unknown" && fallbackSolar != null) {
                        fallbackSolar
                    } else existingItem.solarPhase
                    val updatedSolarSource = if (existingItem.solarPhase == "unknown" && fallbackSolar != null) {
                        "visual_fallback"
                    } else existingItem.solarSource

                    repository.dao.updateMediaItem(
                        existingItem.copy(
                            photoPhash = existingItem.photoPhash ?: computedPhash,
                            burstGroupId = existingItem.burstGroupId ?: computedBurstId,
                            visualLabels = if (isAlreadyPcTier && existingItem.visualLabels.isNotBlank()) {
                                existingItem.visualLabels
                            } else if (labelCsv.isNotBlank()) labelCsv else existingItem.visualLabels,
                            ocrText = if (isAlreadyPcTier && existingItem.ocrText.isNotBlank()) {
                                existingItem.ocrText
                            } else if (ocrCombined.isNotBlank()) ocrCombined else existingItem.ocrText,
                            moodTags = if (isAlreadyPcTier && existingItem.moodTags.isNotBlank()) {
                                existingItem.moodTags
                            } else if (moodCsv.isNotBlank()) moodCsv else existingItem.moodTags,
                            captureDateOnly = existingItem.captureDateOnly ?: ocrDateFallback?.captureDateOnly,
                            captureTimeRaw = existingItem.captureTimeRaw ?: ocrDateFallback?.captureTimeRaw,
                            captureTimeSource = if (existingItem.captureDateOnly == null && ocrDateFallback != null) {
                                ocrDateFallback.source
                            } else existingItem.captureTimeSource,
                            solarPhase = updatedSolarPhase,
                            solarSource = updatedSolarSource,
                            indexTier = if (isAlreadyPcTier) existingItem.indexTier else "mobile_draft",
                            updatedAt = now
                        )
                    )

                    val existingEmbeddings = repository.dao.getEmbeddingsForMedia(item.id)
                    val maxExistingVisualDims = existingEmbeddings
                        .filter {
                            (it.modality == "image" || it.modality == "video_frame") &&
                                EmbeddingGemmaEngine.isCompatibleModel(it.modelId, it.modelRevision)
                        }
                        .maxOfOrNull { it.dims } ?: 0
                    if (frameEmbeddings.isNotEmpty() && !(isAlreadyPcTier && maxExistingVisualDims >= frameEmbeddings.first().second.size)) {
                        for ((sec, vec) in frameEmbeddings) {
                            // R20: Reuse existing keyframe near timestamp instead of creating duplicate segments
                            val segId = if (isVideo) {
                                repository.dao.findKeyframeNearTime(item.id, sec)?.id
                                    ?: repository.dao.insertVideoSegment(
                                        VideoSegmentEntity(
                                            mediaId = item.id,
                                            segmentType = "keyframe",
                                            startSec = sec,
                                            endSec = sec + 1.0,
                                            visualLabels = labelCsv.ifBlank { null },
                                            source = "machine"
                                        )
                                    )
                            } else null
                            repository.dao.upsertEmbedding(
                                MediaEmbeddingEntity(
                                    mediaId = item.id,
                                    segmentId = segId,
                                    modality = if (isVideo) "video_frame" else "image",
                                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                                    dims = vec.size,
                                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                                    updatedAt = now
                                )
                            )
                        }
                    }
                    if (textEmbedding != null && existingEmbeddings.none {
                            it.modality == "text" &&
                                EmbeddingGemmaEngine.isCompatibleModel(it.modelId, it.modelRevision) &&
                                it.dims >= textEmbedding.size
                        }
                    ) {
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = item.id,
                                segmentId = null,
                                modality = "text",
                                modelId = EmbeddingGemmaEngine.MODEL_ID,
                                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                                dims = textEmbedding.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(textEmbedding),
                                updatedAt = now
                            )
                        )
                    }

                    if (!isAlreadyPcTier) {
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = item.id,
                                stage = "visual",
                                state = if (enableVisual) "done" else "skipped",
                                producerVersion = "mlkit_labeler_v1",
                                settingsDigest = if (enableVisual) "conf_0.58" else "disabled",
                                reason = if (!enableVisual) "Visual analysis disabled"
                                    else if (labelCsv.isBlank()) "No high-confidence scene labels" else null,
                                updatedAt = now
                            )
                        )
                    }

                    val priorStatuses = repository.dao.getProcessingStatusForMedia(item.id)
                    val localFaceAlreadyDone = priorStatuses.any {
                        (it.stage == "local_face" || it.stage == "faces") && it.state == "done"
                    }
                    if (enableFaces && (!isAlreadyPcTier || !localFaceAlreadyDone)) {
                        // R21: Clean up stale ref crop files belonging to unlocked faces before replacing them
                        val existingFaces = repository.dao.getFacesForMedia(item.id)
                        val unlockedUuids = existingFaces.filter { !it.manualLock }.map { it.faceUuid }.toSet()
                        if (unlockedUuids.isNotEmpty()) {
                            val staleCrops = repository.dao.getRefCropsForMedia(item.id)
                                .filter { it.sourceFaceUuid in unlockedUuids }
                            for (crop in staleCrops) {
                                try { File(crop.cropPath).delete() } catch (_: Exception) {}
                                repository.dao.deleteRefCropById(crop.id)
                            }
                        }
                        repository.dao.deleteUnlockedFacesForMedia(item.id)
                        val remainingFaces = repository.dao.getFacesForMedia(item.id)
                        val segStartById = if (isVideo) {
                            repository.dao.getSegmentsForMedia(item.id).associate { it.id to it.startSec }
                        } else emptyMap()
                        val lockedEntries = remainingFaces.filter { it.manualLock }.mapNotNull { face ->
                            val box = GalleryRepository.parseBbox(face.bboxNormJson) ?: return@mapNotNull null
                            val ts = face.segmentId?.let { segStartById[it] }
                            box to ts
                        }
                        val allPeople = repository.dao.getAllPeople().toMutableList()
                        // Opportunistically backfill missing centroids for manually-created or restored people
                        for (idx in allPeople.indices) {
                            val p = allPeople[idx]
                            if (!p.isIgnored && p.mobileCentroidJson.isNullOrBlank()) {
                                updatePersonCentroidRunningAverage(p.id, now)?.let { repaired ->
                                    allPeople[idx] = repaired
                                }
                            }
                        }
                        val rejections = repository.dao.getAllPersonRejections()
                        val assignedInThisMedia = remainingFaces.mapNotNull { f ->
                            allPeople.firstOrNull { it.id == f.personId }?.personUuid
                        }.toMutableSet()

                        for (spec in detectedFaceSpecs) {
                            // R21: On videos, compare locked-face IoU ONLY within +/- 1.0s of the same timestamp
                            val overlapsLocked = lockedEntries.any { (lockedBox, lockedTimeSec) ->
                                val sameTimeWindow = !isVideo || lockedTimeSec == null ||
                                    abs(lockedTimeSec - spec.timestampSec) <= 1.0
                                sameTimeWindow && GalleryRepository.computeIoU(lockedBox, spec.bboxNorm) >= 0.45f
                            }
                            if (overlapsLocked) continue

                            // R20: Reuse existing keyframe near timestamp instead of duplicating video segments
                            val segmentId = if (isVideo) {
                                repository.dao.findKeyframeNearTime(item.id, spec.timestampSec)?.id
                                    ?: repository.dao.insertVideoSegment(
                                        VideoSegmentEntity(
                                            mediaId = item.id,
                                            segmentType = "keyframe",
                                            startSec = spec.timestampSec,
                                            endSec = spec.timestampSec + 1.0,
                                            visualLabels = labelCsv.ifBlank { null },
                                            source = "machine"
                                        )
                                    )
                            } else null

                            val validDesc = spec.descriptor.takeIf { isValidFaceDescriptor(it) }
                            val matchedPerson = if (validDesc != null) {
                                findBestMatchingPerson(
                                    descriptor = validDesc,
                                    people = allPeople,
                                    rejections = rejections,
                                    coOccurringUuids = assignedInThisMedia
                                )
                            } else null

                            val assignedPersonId = if (matchedPerson != null) {
                                assignedInThisMedia.add(matchedPerson.personUuid)
                                matchedPerson.id
                            } else {
                                val newUuid = UUID.randomUUID().toString()
                                val newId = repository.dao.insertPerson(
                                    PersonEntity(
                                        personUuid = newUuid,
                                        editRevision = 0,
                                        displayName = null,
                                        // AI-NEW-H2: Never store an all-zero descriptor as a person's centroid
                                        mobileCentroidJson = validDesc?.let { floatArrayToJson(it) },
                                        updatedAt = now
                                    )
                                )
                                repository.dao.getPersonById(newId)?.let {
                                    allPeople.add(it)
                                    assignedInThisMedia.add(it.personUuid)
                                }
                                newId
                            }

                            val faceUuid = UUID.randomUUID().toString()
                            repository.dao.insertFace(
                                FaceEntity(
                                    faceUuid = faceUuid,
                                    mediaId = item.id,
                                    personId = assignedPersonId,
                                    segmentId = segmentId,
                                    bboxNormJson = floatArrayToJson(spec.bboxNorm),
                                    confidence = 0.85f,
                                    qualityScore = spec.qualityScore,
                                    manualLock = false,
                                    faceDescriptorJson = validDesc?.let { floatArrayToJson(it) }
                                )
                            )

                            // AI-NEW-H2: Maintain L2-normalized running average centroid from valid non-zero faces
                            if (matchedPerson != null && validDesc != null) {
                                updatePersonCentroidRunningAverage(assignedPersonId, now)?.let { refreshed ->
                                    val idx = allPeople.indexOfFirst { it.id == refreshed.id }
                                    if (idx >= 0) allPeople[idx] = refreshed
                                }
                            }

                            val refCrops = repository.dao.getRefCropsForPerson(assignedPersonId)
                            if (refCrops.size < 3 && spec.cropBitmap != null) {
                                val cropFile = saveFaceCrop(faceUuid, spec.cropBitmap)
                                repository.dao.insertRefCrop(
                                    PersonRefCropEntity(
                                        personId = assignedPersonId,
                                        sourceFaceUuid = faceUuid,
                                        cropPath = cropFile.absolutePath,
                                        captureDateTag = (existingItem.capturedAtUtc ?: existingItem.captureDateOnly ?: now).take(10)
                                    )
                                )
                            }
                            repository.replenishPersonCoverAndCrops(assignedPersonId, now)
                        }

                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = item.id,
                                stage = "local_face",
                                state = "done",
                                producerVersion = "mlkit_face_v2",
                                settingsDigest = "min_0.08_grad_geom_0.93",
                                reason = if (detectedFaceSpecs.isEmpty()) "No faces detected" else null,
                                updatedAt = now
                            )
                        )
                    } else if (!enableFaces) {
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = item.id,
                                stage = "local_face",
                                state = "skipped",
                                producerVersion = "mlkit_face_v2",
                                settingsDigest = "disabled",
                                reason = "Face analysis disabled",
                                updatedAt = now
                            )
                        )
                    }
                }
            }

            repository.reconcileFaceCorrections(item.fileHash)
            repository.rebuildFtsForMedia(item.id)
            detectedFaceSpecs.size
        } finally {
            detectedFaceSpecs.forEach { it.cropBitmap?.recycle() }
        }
    }

    private data class DetectedFaceSpec(
        val timestampSec: Double,
        val bboxNorm: FloatArray,
        val qualityScore: Float,
        val descriptor: FloatArray,
        val cropBitmap: Bitmap?
    )

    private suspend fun updatePersonCentroidRunningAverage(
        personId: Long,
        nowUtc: String
    ): PersonEntity? {
        val person = repository.dao.getPersonById(personId) ?: return null
        val descriptors = repository.dao.getFacesForPerson(personId)
            .mapNotNull { jsonToFloatArray(it.faceDescriptorJson) }
            .filter { isValidFaceDescriptor(it) }
        if (descriptors.isEmpty()) return person
        val dims = descriptors.first().size
        val sum = FloatArray(dims)
        var count = 0
        for (vec in descriptors) {
            if (vec.size != dims) continue
            for (i in 0 until dims) sum[i] += vec[i]
            count++
        }
        if (count == 0) return person
        var normSq = 0f
        for (i in 0 until dims) {
            sum[i] /= count.toFloat()
            normSq += sum[i] * sum[i]
        }
        val norm = sqrt(normSq)
        if (norm <= 1e-6f) return person
        for (i in 0 until dims) sum[i] /= norm
        val updated = person.copy(
            mobileCentroidJson = floatArrayToJson(sum),
            updatedAt = nowUtc
        )
        repository.dao.updatePerson(updated)
        return updated
    }

    private fun findBestMatchingPerson(
        descriptor: FloatArray,
        people: List<PersonEntity>,
        rejections: List<PersonRejectionEntity>,
        coOccurringUuids: Set<String>
    ): PersonEntity? {
        if (!isValidFaceDescriptor(descriptor)) return null
        var best: PersonEntity? = null
        var bestSim = -1f
        var secondBestSim = -1f

        for (p in people) {
            if (p.isIgnored) continue
            // Never auto-assign a face to someone rejected against a co-occurring person or same photo
            val rejectedAgainstCo = coOccurringUuids.any { other ->
                val (a, b) = if (p.personUuid < other) p.personUuid to other else other to p.personUuid
                rejections.any { it.personAUuid == a && it.personBUuid == b }
            }
            if (rejectedAgainstCo) continue

            val centroid = jsonToFloatArray(p.mobileCentroidJson) ?: continue
            if (!isValidFaceDescriptor(centroid)) continue
            val sim = cosineSimilarity(descriptor, centroid)
            if (sim > bestSim) {
                secondBestSim = bestSim
                bestSim = sim
                best = p
            } else if (sim > secondBestSim) {
                secondBestSim = sim
            }
        }
        // Conservative matching threshold + runner-up margin to avoid collapsing distinct people
        if (best == null || bestSim < 0.93f) return null
        if (secondBestSim > 0f && (bestSim - secondBestSim) < 0.04f) return null
        return best
    }

    private fun isThermallyThrottled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    /**
     * Strictly offline GPS reverse geocoder (Other Issue C): matches against the bundled city
     * gazetteer within 45 km with ZERO network calls (no platform Geocoder fallback).
     */
    private fun resolvePlaceFromCoordsOffline(lat: Double, lon: Double): String? {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        var bestCity: String? = null
        var bestDistKm = 45.0
        for (city in OFFLINE_CITY_CATALOG) {
            val d = haversineKm(lat, lon, city.lat, city.lon)
            if (d < bestDistKm) {
                bestDistKm = d
                bestCity = city.name
            }
        }
        return bestCity
    }

    /**
     * Infers place from a temporally close geotagged photo (<= 2h), or from the album name ONLY
     * when the album name explicitly matches a known geographic place in the offline gazetteer
     * (AI-NEW-M4: prevents albums like "Wedding" or "Receipts" from polluting place names).
     */
    private suspend fun inferNearbyOrAlbumPlace(captureUtc: String?, albumName: String): String? {
        if (!captureUtc.isNullOrBlank()) {
            val targetEpoch = parseUtcIsoToEpochSec(captureUtc)
            if (targetEpoch != null) {
                val windowItems = repository.dao.getMediaItemsCapturedBetween(
                    minUtc = epochSecToUtcIso(targetEpoch - 7200L),
                    maxUtc = epochSecToUtcIso(targetEpoch + 7200L)
                )
                val nearby = windowItems
                    .filter { !it.placeName.isNullOrBlank() && it.indexTier != "excluded" && !it.capturedAtUtc.isNullOrBlank() }
                    .mapNotNull { cand ->
                        val candEpoch = parseUtcIsoToEpochSec(cand.capturedAtUtc) ?: return@mapNotNull null
                        val diffSec = abs(candEpoch - targetEpoch)
                        if (diffSec <= 7200L) diffSec to cand.placeName!! else null
                    }
                    .minByOrNull { it.first }
                if (nearby != null) return nearby.second
            }
        }
        return matchKnownPlaceFromAlbumName(albumName)
    }

    private fun parseUtcIsoToEpochSec(iso: String?): Long? =
        com.example.data.BackupRestoreManager.parseUtcIsoToEpochMillis(iso)?.div(1000L)

    private fun epochSecToUtcIso(epochSec: Long): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(java.util.Date(epochSec * 1000L))
    }

    /**
     * F33: Burst grouping requires BOTH visual similarity (<= 6 Hamming distance) AND temporal
     * proximity (<= 15 seconds when UTC timestamps exist, or same captureDateOnly otherwise).
     * Uses indexed time-window lookup when captureUtc is present to avoid O(N^2) table scans.
     */
    private suspend fun findMatchingBurstGroup(
        phash: Long,
        captureUtc: String?,
        captureDateOnly: String?,
        excludeMediaId: Long? = null
    ): String? {
        val targetEpoch = parseUtcIsoToEpochSec(captureUtc)
        val targetDate = captureDateOnly ?: captureUtc?.take(10)
        val candidates = when {
            targetEpoch != null -> repository.dao.getMediaItemsCapturedBetween(
                minUtc = epochSecToUtcIso(targetEpoch - 15L),
                maxUtc = epochSecToUtcIso(targetEpoch + 15L)
            )
            !targetDate.isNullOrBlank() -> repository.dao.getMediaItemsWithPhashByDate(targetDate)
            else -> emptyList()
        }
        val close = candidates.firstOrNull { cand ->
            if (excludeMediaId != null && cand.id == excludeMediaId) return@firstOrNull false
            if (cand.photoPhash == null) return@firstOrNull false
            if (GalleryRepository.hammingDistance64(phash, cand.photoPhash) > 6) return@firstOrNull false
            val candEpoch = parseUtcIsoToEpochSec(cand.capturedAtUtc)
            when {
                targetEpoch != null && candEpoch != null -> abs(targetEpoch - candEpoch) <= 15L
                targetDate != null && (cand.captureDateOnly != null || cand.capturedAtUtc != null) -> {
                    val candDate = cand.captureDateOnly ?: cand.capturedAtUtc?.take(10)
                    candDate == targetDate
                }
                else -> false
            }
        } ?: return null
        return close.burstGroupId ?: "burst_${close.id}".also { gid ->
            repository.dao.updateMediaItem(close.copy(burstGroupId = gid))
        }
    }

    private fun saveFaceCrop(faceUuid: String, crop: Bitmap): File {
        // AI-NEW-M1: Store face ref crops under durable filesDir rather than evictable cacheDir
        val dir = File(context.filesDir, "face_crops").apply { mkdirs() }
        val outFile = File(dir, "face_$faceUuid.jpg")
        FileOutputStream(outFile).use { fos ->
            crop.compress(Bitmap.CompressFormat.JPEG, 82, fos)
        }
        return outFile
    }

    private fun cropSafeFace(src: Bitmap, x1: Float, y1: Float, x2: Float, y2: Float): Bitmap? {
        return try {
            val boxW = (x2 - x1).coerceAtLeast(0.02f)
            val boxH = (y2 - y1).coerceAtLeast(0.02f)
            val padX = boxW * 0.28f
            val padTop = boxH * 0.34f
            val padBottom = boxH * 0.22f
            val expX1 = (x1 - padX).coerceIn(0f, 1f)
            val expY1 = (y1 - padTop).coerceIn(0f, 1f)
            val expX2 = (x2 + padX).coerceIn(0f, 1f)
            val expY2 = (y2 + padBottom).coerceIn(0f, 1f)
            val left = (expX1 * src.width).toInt().coerceIn(0, src.width - 1)
            val top = (expY1 * src.height).toInt().coerceIn(0, src.height - 1)
            val w = ((expX2 - expX1) * src.width).toInt().coerceIn(1, src.width - left)
            val h = ((expY2 - expY1) * src.height).toInt().coerceIn(1, src.height - top)
            val cropped = Bitmap.createBitmap(src, left, top, w, h)
            val scaled = Bitmap.createScaledBitmap(cropped, 160, 160, true)
            if (scaled !== cropped) cropped.recycle()
            scaled
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Compact 72-d face descriptor combining an 8x8 luminance gradient map (64 dims, lighting-invariant)
     * plus 8 normalized ML Kit facial landmark geometry ratios (eye distance, nose offset, mouth width).
     * Returns an empty FloatArray when cropping fails so callers never store an all-zero centroid.
     */
    private fun computeCompactFaceDescriptor(
        src: Bitmap,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        face: Face? = null
    ): FloatArray {
        val crop = cropSafeFace(src, x1, y1, x2, y2) ?: return FloatArray(0)
        val small = Bitmap.createScaledBitmap(crop, 9, 9, true)
        val lum = Array(9) { y ->
            FloatArray(9) { x -> luminance(small.getPixel(x, y)) / 255f }
        }
        small.recycle()
        crop.recycle()

        val vec = FloatArray(72)
        var idx = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val dx = lum[y][x + 1] - lum[y][x]
                val dy = lum[y + 1][x] - lum[y][x]
                vec[idx++] = dx * 0.7f + dy * 0.7f
            }
        }
        // Normalized facial landmark geometry ratios (8 dims)
        if (face != null) {
            val box = face.boundingBox
            val bw = box.width().toFloat().coerceAtLeast(1f)
            val bh = box.height().toFloat().coerceAtLeast(1f)
            val leftEye = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
            val rightEye = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
            val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
            val mouthLeft = face.getLandmark(FaceLandmark.MOUTH_LEFT)?.position
            val mouthRight = face.getLandmark(FaceLandmark.MOUTH_RIGHT)?.position
            val mouthBottom = face.getLandmark(FaceLandmark.MOUTH_BOTTOM)?.position

            vec[64] = if (leftEye != null && rightEye != null) abs(rightEye.x - leftEye.x) / bw else 0.35f
            vec[65] = if (leftEye != null && rightEye != null && nose != null) {
                (nose.y - (leftEye.y + rightEye.y) / 2f) / bh
            } else 0.25f
            vec[66] = if (mouthLeft != null && mouthRight != null) abs(mouthRight.x - mouthLeft.x) / bw else 0.38f
            vec[67] = if (nose != null && mouthBottom != null) abs(mouthBottom.y - nose.y) / bh else 0.22f
            vec[68] = if (leftEye != null) (leftEye.x - box.left) / bw else 0.32f
            vec[69] = if (rightEye != null) (rightEye.x - box.left) / bw else 0.68f
            vec[70] = if (nose != null) (nose.x - box.left) / bw else 0.50f
            vec[71] = (bw / bh).coerceIn(0.4f, 1.8f) * 0.5f
        }

        var normSq = 0f
        for (v in vec) normSq += v * v
        val norm = sqrt(normSq).coerceAtLeast(1e-6f)
        for (i in vec.indices) vec[i] /= norm
        return vec
    }

    /**
     * F24: Decodes a downsampled bitmap AND applies EXIF orientation rotation/flip so portrait
     * camera photos are upright for ML Kit face detection, OCR, and EmbeddingGemma vision!
     */
    private fun decodeScaledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val orientation = try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            } catch (_: Exception) {
                ExifInterface.ORIENTATION_NORMAL
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            val matrix = Matrix()
            var needsTransform = true
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> needsTransform = false
            }
            if (!needsTransform) return decoded
            val oriented = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (oriented !== decoded) decoded.recycle()
            oriented
        } catch (_: Exception) {
            null
        }
    }

    private fun extractVideoFrame(uri: Uri, timeUs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    720,
                    720
                )
            } else {
                val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: return null
                val maxSide = maxOf(raw.width, raw.height).coerceAtLeast(1)
                if (maxSide <= 720) return raw
                val scale = 720f / maxSide
                val scaled = Bitmap.createScaledBitmap(
                    raw,
                    (raw.width * scale).toInt().coerceAtLeast(32),
                    (raw.height * scale).toInt().coerceAtLeast(32),
                    true
                )
                if (scaled !== raw) raw.recycle()
                scaled
            }
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "media_item"
        var size = 0L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.let { name = it }
                        size = cursor.getLong(1)
                    }
                }
        } catch (_: Exception) {
        }
        return name to size
    }

    private fun computeSha256(uri: Uri): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val stream = context.contentResolver.openInputStream(uri) ?: return null
            stream.use { input ->
                val buf = ByteArray(16 * 1024)
                var read = input.read(buf)
                while (read != -1) {
                    digest.update(buf, 0, read)
                    read = input.read(buf)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        // Shared across OnDeviceAnalyzer instances (foreground + WorkManager) to serialize DB commits (F19)
        private val analysisMutex = Mutex()

        private data class OfflineCity(val name: String, val lat: Double, val lon: Double)

        private val OFFLINE_CITY_CATALOG = listOf(
            OfflineCity("Ayodhya", 26.7922, 82.1998),
            OfflineCity("Varanasi", 25.3176, 82.9739),
            OfflineCity("New Delhi", 28.6139, 77.2090),
            OfflineCity("Noida", 28.5355, 77.3910),
            OfflineCity("Gurugram", 28.4595, 77.0266),
            OfflineCity("Mumbai", 19.0760, 72.8777),
            OfflineCity("Bengaluru", 12.9716, 77.5946),
            OfflineCity("Jaipur", 26.9124, 75.7873),
            OfflineCity("Goa", 15.2993, 74.1240),
            OfflineCity("Agra", 27.1767, 78.0081),
            OfflineCity("Kolkata", 22.5726, 88.3639),
            OfflineCity("Chennai", 13.0827, 80.2707),
            OfflineCity("Hyderabad", 17.3850, 78.4867),
            OfflineCity("Pune", 18.5204, 73.8567),
            OfflineCity("Lucknow", 26.8467, 80.9462),
            OfflineCity("Kanpur", 26.4499, 80.3319),
            OfflineCity("Patna", 25.5941, 85.1376),
            OfflineCity("Bhopal", 23.2599, 77.4126),
            OfflineCity("Indore", 22.7196, 75.8577),
            OfflineCity("Nagpur", 21.1458, 79.0882),
            OfflineCity("Surat", 21.1702, 72.8311),
            OfflineCity("Vadodara", 22.3072, 73.1812),
            OfflineCity("Mysuru", 12.2958, 76.6394),
            OfflineCity("Coimbatore", 11.0168, 76.9558),
            OfflineCity("Madurai", 9.9252, 78.1198),
            OfflineCity("Visakhapatnam", 17.6868, 83.2185),
            OfflineCity("Bhubaneswar", 20.2961, 85.8245),
            OfflineCity("Puri", 19.8135, 85.8312),
            OfflineCity("Guwahati", 26.1445, 91.7362),
            OfflineCity("Dehradun", 30.3165, 78.0322),
            OfflineCity("Mussoorie", 30.4598, 78.0644),
            OfflineCity("Nainital", 29.3919, 79.4542),
            OfflineCity("Rishikesh", 30.0869, 78.2676),
            OfflineCity("Shimla", 31.1048, 77.1734),
            OfflineCity("Manali", 32.2432, 77.1892),
            OfflineCity("Dharamshala", 32.2190, 76.3234),
            OfflineCity("Leh", 34.1526, 77.5771),
            OfflineCity("Udaipur", 24.5854, 73.7125),
            OfflineCity("Jodhpur", 26.2389, 73.0243),
            OfflineCity("Jaisalmer", 26.9157, 70.9083),
            OfflineCity("Amritsar", 31.6340, 74.8723),
            OfflineCity("Kochi", 9.9312, 76.2673),
            OfflineCity("Munnar", 10.0889, 77.0595),
            OfflineCity("Ooty", 11.4102, 76.6950),
            OfflineCity("Ahmedabad", 23.0225, 72.5714),
            OfflineCity("Chandigarh", 30.7333, 76.7794),
            OfflineCity("Prayagraj", 25.4358, 81.8463),
            OfflineCity("Haridwar", 29.9457, 78.1642),
            OfflineCity("Mathura", 27.4924, 77.6737),
            OfflineCity("Vrindavan", 27.5650, 77.6593),
            OfflineCity("Darjeeling", 27.0410, 88.2663),
            OfflineCity("Gangtok", 27.3389, 88.6065),
            OfflineCity("Shillong", 25.5788, 91.8933),
            OfflineCity("Srinagar", 34.0837, 74.7973),
            OfflineCity("London", 51.5074, -0.1278),
            OfflineCity("New York", 40.7128, -74.0060),
            OfflineCity("Los Angeles", 34.0522, -118.2437),
            OfflineCity("Chicago", 41.8781, -87.6298),
            OfflineCity("Toronto", 43.6532, -79.3832),
            OfflineCity("Paris", 48.8566, 2.3522),
            OfflineCity("Rome", 41.9028, 12.4964),
            OfflineCity("Zurich", 47.3769, 8.5417),
            OfflineCity("Tokyo", 35.6762, 139.6503),
            OfflineCity("Bangkok", 13.7563, 100.5018),
            OfflineCity("Bali", -8.4095, 115.1889),
            OfflineCity("Singapore", 1.3521, 103.8198),
            OfflineCity("Dubai", 25.2048, 55.2708),
            OfflineCity("San Francisco", 37.7749, -122.4194),
            OfflineCity("Sydney", -33.8688, 151.2093),
            OfflineCity("Melbourne", -37.8136, 144.9631)
        )

        private val GAZETTEER_EXTRA_PLACES = mapOf(
            "delhi" to "New Delhi",
            "bangalore" to "Bengaluru",
            "bombay" to "Mumbai",
            "calcutta" to "Kolkata",
            "madras" to "Chennai",
            "banaras" to "Varanasi",
            "kashi" to "Varanasi",
            "allahabad" to "Prayagraj",
            "ladakh" to "Leh",
            "kashmir" to "Srinagar",
            "kerala" to "Kerala",
            "rajasthan" to "Rajasthan",
            "himachal" to "Himachal",
            "uttarakhand" to "Uttarakhand",
            "sikkim" to "Sikkim",
            "andaman" to "Andaman",
            "coorg" to "Coorg",
            "lonavala" to "Lonavala",
            "mahabaleshwar" to "Mahabaleshwar",
            "mount abu" to "Mount Abu"
        )

        internal fun isValidFaceDescriptor(vec: FloatArray?): Boolean =
            vec != null && vec.isNotEmpty() && vec.any { it.isFinite() && abs(it) > 1e-5f }

        /**
         * Returns a canonical place name ONLY when [albumName] matches a known geographic place in
         * the offline gazetteer (whole-word match), preventing non-place folders like "Wedding",
         * "Birthday", or "Receipts" from polluting `place_name` (AI-NEW-M4).
         */
        internal fun matchKnownPlaceFromAlbumName(albumName: String): String? {
            val tokens = albumName.lowercase()
                .replace(Regex("""[^\p{L}\p{M}\p{Nd}\s]+"""), " ")
                .trim()
                .split(Regex("""\s+"""))
                .filter { it.isNotBlank() }
            if (tokens.isEmpty()) return null
            val normalizedPhrase = tokens.joinToString(" ")
            for (city in OFFLINE_CITY_CATALOG) {
                val cityTokens = city.name.lowercase()
                if (Regex("""(?<!\p{L})${Regex.escape(cityTokens)}(?!\p{L})""").containsMatchIn(normalizedPhrase)) {
                    return city.name
                }
            }
            for ((alias, canonical) in GAZETTEER_EXTRA_PLACES) {
                if (Regex("""(?<!\p{L})${Regex.escape(alias)}(?!\p{L})""").containsMatchIn(normalizedPhrase)) {
                    return canonical
                }
            }
            return null
        }

        private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
            return r * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        }

        private fun parseIso6709Location(raw: String?): Pair<Double, Double>? {
            if (raw.isNullOrBlank()) return null
            val m = Regex("""^([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)""").find(raw.trim()) ?: return null
            val lat = m.groupValues[1].toDoubleOrNull() ?: return null
            val lon = m.groupValues[2].toDoubleOrNull() ?: return null
            return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
        }

        internal fun extractExifDateOnly(exifDate: String): String? {
            val m = Regex("""^(\d{4}):(\d{2}):(\d{2})""").find(exifDate.trim()) ?: return null
            val (y, mo, d) = m.destructured
            return "$y-$mo-$d"
        }

        /**
         * F23: Truly converts EXIF local timestamp + EXIF offset (e.g. "+05:30", "-04:00", "Z")
         * into UTC ISO-8601. Returns null when offset is missing so we NEVER falsely label
         * local wall-clock time as UTC 'Z'!
         */
        internal fun convertExifToUtcIso(exifDate: String, offset: String?): String? {
            if (offset.isNullOrBlank()) return null
            val m = Regex("""^(\d{4}):(\d{2}):(\d{2}) (\d{2}):(\d{2}):(\d{2})$""").matchEntire(exifDate.trim())
                ?: return null
            val (yS, moS, dS, hS, miS, sS) = m.destructured
            val offsetMin = parseExifOffsetMinutes(offset.trim()) ?: return null
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                isLenient = false
                clear()
                set(yS.toInt(), moS.toInt() - 1, dS.toInt(), hS.toInt(), miS.toInt(), sS.toInt())
            }
            return try {
                val localAsUtcMs = cal.timeInMillis
                val trueUtcMs = localAsUtcMs - offsetMin * 60_000L
                val outCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = trueUtcMs }
                String.format(
                    Locale.US,
                    "%04d-%02d-%02dT%02d:%02d:%02dZ",
                    outCal.get(Calendar.YEAR),
                    outCal.get(Calendar.MONTH) + 1,
                    outCal.get(Calendar.DAY_OF_MONTH),
                    outCal.get(Calendar.HOUR_OF_DAY),
                    outCal.get(Calendar.MINUTE),
                    outCal.get(Calendar.SECOND)
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun parseExifOffsetMinutes(offset: String): Int? {
            if (offset.equals("Z", ignoreCase = true)) return 0
            val om = Regex("""^([+-])(\d{2}):?(\d{2})$""").matchEntire(offset) ?: return null
            val sign = if (om.groupValues[1] == "-") -1 else 1
            val hrs = om.groupValues[2].toIntOrNull() ?: return null
            val mins = om.groupValues[3].toIntOrNull() ?: return null
            if (hrs > 14 || mins > 59) return null
            return sign * (hrs * 60 + mins)
        }

        internal fun parseQuickTimeDate(raw: String): String? {
            val m = Regex("""^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})""").find(raw) ?: return null
            val (y, mo, d, h, mi, s) = m.destructured
            return "$y-$mo-${d}T$h:$mi:${s}Z"
        }

        fun computeDHash64(bitmap: Bitmap): Long {
            val scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
            var hash = 0L
            var bit = 0
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val left = luminance(scaled.getPixel(x, y))
                    val right = luminance(scaled.getPixel(x + 1, y))
                    if (left > right) {
                        hash = hash or (1L shl bit)
                    }
                    bit++
                }
            }
            if (scaled !== bitmap) scaled.recycle()
            return hash
        }

        private fun luminance(px: Int): Int {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            return (299 * r + 587 * g + 114 * b) / 1000
        }

        fun floatArrayToJson(arr: FloatArray): String {
            val ja = JSONArray()
            arr.forEach { ja.put(it.toDouble()) }
            return ja.toString()
        }

        fun jsonToFloatArray(json: String?): FloatArray? {
            if (json.isNullOrBlank()) return null
            return try {
                val arr = JSONArray(json)
                FloatArray(arr.length()) { idx -> arr.getDouble(idx).toFloat() }
            } catch (_: Exception) {
                null
            }
        }

        private fun containsOcrPhrase(lowerText: String, phrase: String): Boolean {
            if (phrase == "₹") return lowerText.contains("₹")
            if (phrase == "mg") return Regex("(?<![a-z])mg(?![a-z0-9])").containsMatchIn(lowerText)
            val escaped = Regex.escape(phrase)
            val boundary = if (phrase.endsWith(".")) {
                Regex("(?<![a-z0-9])$escaped")
            } else {
                Regex("(?<![a-z0-9])$escaped(?![a-z0-9])")
            }
            return boundary.containsMatchIn(lowerText)
        }

        fun detectOcrCategoryTags(ocrText: String): Set<String> {
            if (ocrText.isBlank()) return emptySet()
            val lower = ocrText.lowercase()
            val tags = linkedSetOf<String>()
            if (listOf("total", "gst", "cgst", "sgst", "invoice", "receipt", "bill", "amount", "₹", "rs.", "inr", "subtotal")
                    .any { containsOcrPhrase(lower, it) }
            ) {
                tags.add("bill")
                tags.add("receipt")
                tags.add("document")
            }
            if (listOf("restaurant", "cafe", "bhojanalaya", "dhaba", "hotel", "menu", "dine", "table no", "kitchen", "sweets")
                    .any { containsOcrPhrase(lower, it) }
            ) {
                tags.add("restaurant")
                tags.add("food")
            }
            if (listOf("pnr", "boarding", "ticket", "irctc", "flight", "seat", "train no")
                    .any { containsOcrPhrase(lower, it) }
            ) {
                tags.add("ticket")
                tags.add("travel")
            }
            if (listOf("hospital", "clinic", "prescription", "rx", "pharmacy", "medicine", "mg")
                    .any { containsOcrPhrase(lower, it) }
            ) {
                tags.add("medical")
                tags.add("document")
            }
            return tags
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            val n = min(a.size, b.size)
            if (n == 0) return 0f
            var dot = 0f
            var na = 0f
            var nb = 0f
            for (i in 0 until n) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            val denom = sqrt(na) * sqrt(nb)
            return if (denom <= 1e-6f) 0f else dot / denom
        }
    }
}

private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { result ->
        if (cont.isActive) cont.resume(result)
    }
    addOnFailureListener { exc ->
        if (cont.isActive) cont.resumeWithException(exc)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}
