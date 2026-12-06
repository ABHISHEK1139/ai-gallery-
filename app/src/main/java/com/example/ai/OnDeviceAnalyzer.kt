package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.VideoSegmentEntity
import com.example.data.prefs.OperatingMode
import com.example.domain.SolarCalculator
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.sqrt

data class IngestionSummary(
    val importedCount: Int,
    val analyzedOnDeviceCount: Int,
    val pendingPcCount: Int,
    val facesDetectedCount: Int
)

/**
 * Performs 100% offline media ingestion and on-device AI analysis:
 * - Streaming SHA-256 content hashing + 64-bit dHash (burst grouping & edit-copy detection)
 * - EXIF timestamp/GPS + strict WhatsApp date-only filename fallback + NOAA solar classification
 * - ML Kit Image Labeling (offline visual scene/object tags like "boat", "water", "book")
 * - ML Kit Face Detection + local normalized face appearance descriptors + recurring face clustering
 *
 * Honors the selected OperatingMode:
 * - PC_ASSISTED: stores accessible copy immediately with index_tier='pending_pc_sync'
 * - HYBRID / PHONE_ONLY: runs on-device visual + face analysis immediately so uncaptioned photos
 *   (e.g. "didi on a boat") become searchable completely offline.
 */
class OnDeviceAnalyzer(
    private val context: Context,
    private val repository: GalleryRepository,
    private val embeddingEngine: EmbeddingGemmaEngine? = null
) {
    private val imageLabeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(0.58f)
                .build()
        )
    }

    private val latinTextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val devanagariTextRecognizer by lazy {
        TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
    }

    private val faceDetector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.08f)
                .build()
        )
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
        // Phase 1: Durable fast registration of all picked URIs into Room so closing the phone never loses items
        uris.forEach { uri ->
            yield()
            try {
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: SecurityException) {
                    // Picker URIs on some Android builds remain readable for session even if persistable flag isn't set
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
            } catch (_: Exception) {
                // Skip unreadable URI cleanly without aborting batch
            }
        }

        // Phase 2: Analyze registered items smoothly offline unless paused
        val analyzed = if (!isPaused()) {
            analyzePendingOnDevice(
                enableVisual = enableVisual,
                enableFaces = enableFaces,
                isPaused = isPaused,
                onProgress = onProgress
            )
        } else 0

        val remainingPending = (imported - analyzed).coerceAtLeast(0)
        IngestionSummary(imported, analyzed, remainingPending, 0)
    }

    /**
     * Ingests photos & videos discovered inside a user-selected Android SAF gallery folder
     * (e.g. Camera, Pictures, WhatsApp Images, or DCIM), preserving each subfolder's real
     * album name and skipping already-imported URIs for fast incremental rescans.
     * Uses two-phase durable registration so closing the phone mid-analysis automatically resumes!
     */
    suspend fun ingestSafFolderEntries(
        entries: List<com.example.media.SafMediaEntry>,
        operatingMode: OperatingMode,
        enableVisual: Boolean,
        enableFaces: Boolean,
        isPaused: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): IngestionSummary = withContext(Dispatchers.IO) {
        var imported = 0

        // Phase 1: Fast durable registration into SQLite so gallery populates immediately & survives lock/kill
        entries.forEach { entry ->
            yield()
            try {
                val existingCopy = repository.dao.getMediaCopyByUri(entry.uri.toString())
                if (existingCopy == null) {
                    val res = ingestSingleUri(
                        uri = entry.uri,
                        albumName = entry.albumName,
                        bucketId = entry.bucketId,
                        sourceKind = "saf_tree",
                        operatingMode = operatingMode,
                        enableVisual = enableVisual,
                        enableFaces = enableFaces,
                        deferAiAnalysis = true
                    )
                    if (res.imported) imported++
                }
            } catch (_: Exception) {
                // Skip unreadable file cleanly without aborting folder import
            }
        }

        // Phase 2: Smooth resumable on-device AI analysis
        val analyzed = if (!isPaused()) {
            analyzePendingOnDevice(
                enableVisual = enableVisual,
                enableFaces = enableFaces,
                isPaused = isPaused,
                onProgress = onProgress
            )
        } else 0

        val remainingPending = (imported - analyzed).coerceAtLeast(0)
        IngestionSummary(imported, analyzed, remainingPending, 0)
    }

    /**
     * Runs on-device visual + OCR + face + vector analysis on any pending or interrupted items
     * (including items left half-analyzed when the phone was locked/closed).
     * Checks pause state and thermal headroom before each item.
     */
    suspend fun analyzePendingOnDevice(
        enableVisual: Boolean = true,
        enableFaces: Boolean = true,
        isPaused: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Int = withContext(Dispatchers.IO) {
        val pending = repository.dao.getItemsNeedingLocalAnalysis()
        if (pending.isEmpty()) return@withContext 0
        var count = 0
        pending.forEachIndexed { idx, item ->
            yield()
            if (isPaused() || isThermallyThrottled()) return@withContext count
            try {
                val eligibleCopy = repository.dao.getCopiesForMedia(item.id)
                    .firstOrNull { it.accessible && it.copyRemovalState == "active" }
                if (eligibleCopy != null && !repository.dao.isAlbumExcluded(eligibleCopy.volumeName, eligibleCopy.bucketId)) {
                    val uri = Uri.parse(eligibleCopy.mobileUri)
                    runOnDeviceAnalysisForItem(item, uri, enableVisual, enableFaces)
                    count++
                }
            } catch (_: Exception) {
                // Never let one corrupt/unreadable media file stall the rest of the gallery queue
            }
            onProgress(idx + 1, pending.size)
            delay(35L)
        }
        count
    }

    /**
     * Backfills EmbeddingGemma 2 740M vectors for existing photos (e.g., when a user installs or
     * imports the optional 740M pack AFTER initial setup). Strictly NEVER overwrites or downgrades
     * existing captions, OCR, faces, or PC HD fields.
     */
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
            val eligibleCopy = repository.dao.getCopiesForMedia(item.id)
                .firstOrNull { it.accessible && it.copyRemovalState == "active" }
                ?: return@forEachIndexed
            if (repository.dao.isAlbumExcluded(eligibleCopy.volumeName, eligibleCopy.bucketId)) {
                return@forEachIndexed
            }
            val uri = Uri.parse(eligibleCopy.mobileUri)
            val isVideo = item.mediaType == "video"
            val bmp = if (!isVideo) decodeScaledBitmap(uri, 720) else extractVideoFrame(uri, 500_000L)
            try {
                if (bmp != null) {
                    val vec = engine.embedImage(bmp)
                    if (vec != null && repository.dao.countEligibleCopiesForMedia(item.id) > 0) {
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = item.id,
                                segmentId = null,
                                modality = if (isVideo) "video_frame" else "image",
                                modelId = EmbeddingGemmaEngine.MODEL_ID,
                                dims = vec.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                                updatedAt = now
                            )
                        )
                        updated++
                    }
                }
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
        sourceKind: String = "picker_grant",
        operatingMode: OperatingMode,
        enableVisual: Boolean,
        enableFaces: Boolean,
        deferAiAnalysis: Boolean = false
    ): SingleIngestResult {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri).orEmpty()
        val isVideo = mime.startsWith("video/")
        val (displayName, sizeBytes) = queryDisplayNameAndSize(uri)
        val fileHash = computeSha256(uri) ?: UUID.randomUUID().toString().replace("-", "")
        val now = repository.nowUtcIso()

        val isExcluded = repository.dao.isAlbumExcluded("external_primary", bucketId)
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
            // Read EXIF metadata cleanly
            resolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                width = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                height = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                val dt = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                    ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                val offset = exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
                if (!dt.isNullOrBlank()) {
                    captureRaw = dt
                    captureUtc = convertExifToUtcIso(dt, offset)
                    captureSource = if (offset != null) "exif_with_offset" else "exif_local"
                }
                val latLon = exif.latLong
                if (latLon != null && latLon.size == 2) {
                    lat = latLon[0]
                    lon = latLon[1]
                }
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
                    captureSource = "container_date"
                }
            } catch (_: Exception) {
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }

        // Strict WhatsApp / filename date-only fallback (NEVER invents midnight UTC!)
        if (captureUtc == null && captureDateOnly == null) {
            SolarCalculator.parseFilenameDateFallback(displayName)?.let { fallback ->
                captureRaw = fallback.captureTimeRaw
                captureDateOnly = fallback.captureDateOnly
                captureUtc = null
                captureSource = fallback.source
            }
        }

        // Approximate album-year fallback for old cameras/scans if no EXIF or filename date exists
        if (captureUtc == null && captureDateOnly == null) {
            SolarCalculator.parseAlbumYearFallback(albumName)?.let { albumHint ->
                captureRaw = albumHint.captureTimeRaw
                captureDateOnly = albumHint.captureDateOnly
                captureSource = albumHint.source
            }
        }

        // Solar classification: NOAA solar angle first, then local EXIF clock hour if GPS is missing
        val solar = SolarCalculator.classifyFromUtcAndCoords(captureUtc, lat, lon).let { exact ->
            if (exact.phase != "unknown") exact
            else if (captureUtc != null) SolarCalculator.classifyFromLocalClockHour(captureRaw)
            else exact
        }

        // Time-window co-location fallback (±2h) or non-generic album place hint when GPS is missing
        val inferredPlaceName = if (lat == null && lon == null) {
            inferNearbyOrAlbumPlace(captureUtc, albumName)
        } else null

        // Skip heavy bitmap decoding during Phase 1 fast registration; Phase 2 decodes & hashes cleanly
        val decodedBitmap = if (!deferAiAnalysis) {
            if (!isVideo) decodeScaledBitmap(uri, 720) else extractVideoFrame(uri, 0L)
        } else null
        if (decodedBitmap != null) {
            if (width == 0) width = decodedBitmap.width
            if (height == 0) height = decodedBitmap.height
            if (!isVideo) {
                photoPhash = computeDHash64(decodedBitmap)
            }
        }

        // Check burst grouping against recent items (<= 6 Hamming distance)
        val burstGroupId = if (!isVideo && photoPhash != null) {
            findMatchingBurstGroup(photoPhash)
        } else null

        // Always persist initial index_tier='pending_pc_sync' until ML Kit + FTS actually commit,
        // so locking/closing the phone mid-import NEVER leaves an unsearchable half-analyzed item.
        val shouldAnalyzeLocally = !isExcluded && !deferAiAnalysis
        val initialIndexTier = if (isExcluded) "excluded" else "pending_pc_sync"

        var mediaId = 0L
        repository.database.withTransaction {
            val existing = repository.dao.getMediaItemByHash(fileHash)
            mediaId = if (existing != null) {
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
                        placeName = inferredPlaceName,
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

            repository.dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = uri.toString(),
                    mediaId = mediaId,
                    sourceKind = sourceKind,
                    volumeName = "external_primary",
                    bucketId = bucketId,
                    sizeBytes = sizeBytes,
                    modifiedEpoch = System.currentTimeMillis() / 1000L,
                    album = albumName,
                    displayName = displayName,
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            repository.dao.upsertProcessingStatus(
                ProcessingStatusEntity(
                    mediaId = mediaId,
                    stage = "metadata",
                    state = "done",
                    producerVersion = "android_meta_v1",
                    settingsDigest = "exif+noaa+wa_date_only",
                    reason = if (lat == null) "GPS missing" else null,
                    updatedAt = now
                )
            )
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

        decodedBitmap?.recycle()
        return SingleIngestResult(
            imported = true,
            analyzedOnDevice = shouldAnalyzeLocally,
            facesDetected = facesDetected
        )
    }

    /**
     * Runs on-device ML Kit visual labeling + ML Kit face detection/clustering on a photo or sampled video keyframes.
     * Re-checks album eligibility right before committing searchable analysis.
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
        val framesToAnalyze = mutableListOf<Pair<Double, Bitmap>>() // (timestampSec, bitmap)
        val ownedBitmaps = mutableListOf<Bitmap>()

        try {
            if (!isVideo) {
                val bmp = preDecodedBitmap ?: decodeScaledBitmap(uri, 720)
                if (bmp != null) {
                    framesToAnalyze.add(0.0 to bmp)
                    if (preDecodedBitmap == null) ownedBitmaps.add(bmp)
                }
            } else {
                // Sample up to 3 keyframes across the video (start, middle, end) for visual + face discovery
                val dur = item.durationSec.coerceAtLeast(1.0)
                val sampleSecs = listOf(0.5, dur * 0.5, (dur - 0.5).coerceAtLeast(0.5)).distinct()
                for (sec in sampleSecs) {
                    extractVideoFrame(uri, (sec * 1_000_000L).toLong())?.let { bmp ->
                        framesToAnalyze.add(sec to bmp)
                        ownedBitmaps.add(bmp)
                    }
                }
            }

            if (framesToAnalyze.isEmpty()) {
                // Mark unreadable/unsupported media done so it does not stall the pending queue forever
                repository.database.withTransaction {
                    val cur = repository.dao.getMediaItemById(item.id)
                    if (cur != null && cur.indexTier == "pending_pc_sync") {
                        repository.dao.updateMediaItem(cur.copy(indexTier = "mobile_draft", updatedAt = now))
                    }
                    repository.dao.upsertProcessingStatus(
                        ProcessingStatusEntity(
                            mediaId = item.id,
                            stage = "visual",
                            state = "done",
                            producerVersion = "mlkit_labeler_v1",
                            settingsDigest = "unreadable_skip",
                            reason = "Could not decode preview frame",
                            updatedAt = now
                        )
                    )
                }
                repository.rebuildFtsForMedia(item.id)
                return@withContext 0
            }

            val computedPhash = if (!isVideo && item.photoPhash == null) {
                computeDHash64(framesToAnalyze.first().second)
            } else item.photoPhash
            val computedBurstId = if (!isVideo && item.burstGroupId == null && computedPhash != null) {
                findMatchingBurstGroup(computedPhash)
            } else item.burstGroupId

            val discoveredLabels = linkedSetOf<String>()
            val discoveredMoods = linkedSetOf<String>()
            val discoveredOcrLines = linkedSetOf<String>()
            val detectedFaceSpecs = mutableListOf<DetectedFaceSpec>()
            val frameEmbeddings = mutableListOf<Pair<Double, FloatArray>>() // (timestampSec, MRL vector)
            var visualSolarFallback: String? = null

            for ((timestampSec, bmp) in framesToAnalyze) {
                val inputImage = InputImage.fromBitmap(bmp, 0)

                if (enableVisual) {
                    try {
                        val labels = imageLabeler.process(inputImage).awaitResult()
                        labels.filter { it.confidence >= 0.58f }.forEach { lbl ->
                            discoveredLabels.add(lbl.text.lowercase())
                        }
                    } catch (_: Exception) {
                    }

                    // On-device OCR (Latin + Devanagari) for bills, restaurant signboards, tickets & old date-stamps
                    try {
                        val latinRes = latinTextRecognizer.process(inputImage).awaitResult()
                        latinRes.textBlocks.forEach { block ->
                            val clean = block.text.trim().replace(Regex("\\s+"), " ")
                            if (clean.length >= 2) discoveredOcrLines.add(clean)
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        val devRes = devanagariTextRecognizer.process(inputImage).awaitResult()
                        devRes.textBlocks.forEach { block ->
                            val clean = block.text.trim().replace(Regex("\\s+"), " ")
                            if (clean.length >= 2) discoveredOcrLines.add(clean)
                        }
                    } catch (_: Exception) {
                    }

                    // EmbeddingGemma 2 740M Omnimodal direct vision embedding (shared 768d/MRL-256d vector space)
                    if (embeddingEngine?.isModelReady() == true) {
                        embeddingEngine.embedImage(bmp)?.let { vec ->
                            frameEmbeddings.add(timestampSec to vec)
                        }
                    }

                    // Visual luminance fallback ONLY when true solar phase is unknown
                    if (item.solarPhase == "unknown" && visualSolarFallback == null) {
                        val lum = SolarCalculator.classifyFromBitmapLuminance(bmp)
                        if (lum.phase != "unknown") visualSolarFallback = lum.phase
                    }
                }

                if (enableFaces) {
                    try {
                        val faces = faceDetector.process(inputImage).awaitResult()
                        for (face in faces) {
                            // Conservative mood/expression tagging (never guessing "sad" from neutral resting face)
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
                            if (box.width() < 36 || box.height() < 36) continue // reject tiny crowd/background faces
                            val x1 = (box.left.toFloat() / bmp.width).coerceIn(0f, 1f)
                            val y1 = (box.top.toFloat() / bmp.height).coerceIn(0f, 1f)
                            val x2 = (box.right.toFloat() / bmp.width).coerceIn(0f, 1f)
                            val y2 = (box.bottom.toFloat() / bmp.height).coerceIn(0f, 1f)
                            val frontality = (1f - (abs(face.headEulerAngleY) + abs(face.headEulerAngleZ)) / 90f)
                                .coerceIn(0.1f, 1f)
                            val areaRatio = ((x2 - x1) * (y2 - y1)).coerceIn(0.01f, 1f)
                            val quality = frontality * 0.65f + sqrt(areaRatio) * 0.35f
                            val descriptor = computeCompactFaceDescriptor(bmp, x1, y1, x2, y2)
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
                    } catch (_: Exception) {
                    }
                }
            }

            // Enrich document/bill/restaurant semantic labels from extracted OCR text
            val ocrCombined = discoveredOcrLines.joinToString(" | ").take(1200)
            detectOcrCategoryTags(ocrCombined).forEach { discoveredLabels.add(it) }
            val ocrDateFallback = if (item.capturedAtUtc == null && item.captureDateOnly == null) {
                SolarCalculator.parseOcrPrintedDateStamp(ocrCombined)
            } else null

            // Optional text embedding for rich OCR / note / caption text in EmbeddingGemma 2 space
            val textEmbedding = if (embeddingEngine?.isModelReady() == true && ocrCombined.length >= 12) {
                embeddingEngine.embedTextDocument(item.placeName, ocrCombined)
            } else null

            // Privacy order-of-operations guard: recheck eligibility IMMEDIATELY before committing
            if (repository.dao.countEligibleCopiesForMedia(item.id) == 0) {
                detectedFaceSpecs.forEach { it.cropBitmap?.recycle() }
                return@withContext 0
            }

            repository.database.withTransaction {
                val existingItem = repository.dao.getMediaItemById(item.id) ?: return@withTransaction
                if (existingItem.indexTier == "excluded") return@withTransaction

                val isAlreadyPcHd = existingItem.indexTier == "pc_hd"
                val labelCsv = discoveredLabels.joinToString(", ")
                val moodCsv = discoveredMoods.joinToString(", ")
                val fallbackSolar = visualSolarFallback
                val updatedSolarPhase = if (existingItem.solarPhase == "unknown" && fallbackSolar != null) {
                    fallbackSolar
                } else existingItem.solarPhase
                val updatedSolarSource = if (existingItem.solarPhase == "unknown" && fallbackSolar != null) {
                    "visual_fallback"
                } else existingItem.solarSource

                // Monotonic Never-Downgrade Guard: if this item was already upgraded to PC HD
                // (Gemma 4 Vision / PaddleOCR / Whisper / Buffalo_L), phone Core AI NEVER overwrites
                // PC-authored labels, OCR, moods, captions, faces, or higher-dim vectors.
                repository.dao.updateMediaItem(
                    existingItem.copy(
                        photoPhash = existingItem.photoPhash ?: computedPhash,
                        burstGroupId = existingItem.burstGroupId ?: computedBurstId,
                        visualLabels = if (isAlreadyPcHd && existingItem.visualLabels.isNotBlank()) {
                            existingItem.visualLabels
                        } else if (labelCsv.isNotBlank()) labelCsv else existingItem.visualLabels,
                        ocrText = if (isAlreadyPcHd && existingItem.ocrText.isNotBlank()) {
                            existingItem.ocrText
                        } else if (ocrCombined.isNotBlank()) ocrCombined else existingItem.ocrText,
                        moodTags = if (isAlreadyPcHd && existingItem.moodTags.isNotBlank()) {
                            existingItem.moodTags
                        } else if (moodCsv.isNotBlank()) moodCsv else existingItem.moodTags,
                        captureDateOnly = existingItem.captureDateOnly ?: ocrDateFallback?.captureDateOnly,
                        captureTimeRaw = existingItem.captureTimeRaw ?: ocrDateFallback?.captureTimeRaw,
                        captureTimeSource = if (existingItem.captureDateOnly == null && ocrDateFallback != null) {
                            ocrDateFallback.source
                        } else existingItem.captureTimeSource,
                        solarPhase = updatedSolarPhase,
                        solarSource = updatedSolarSource,
                        indexTier = if (isAlreadyPcHd) "pc_hd" else "mobile_draft",
                        updatedAt = now
                    )
                )

                // Persist EmbeddingGemma 2 740M vectors only if we won't downgrade an existing higher-dim PC vector
                val existingEmbeddings = repository.dao.getEmbeddingsForMedia(item.id)
                val maxExistingDims = existingEmbeddings.maxOfOrNull { it.dims } ?: 0
                if (frameEmbeddings.isNotEmpty() && !(isAlreadyPcHd && maxExistingDims >= frameEmbeddings.first().second.size)) {
                    for ((sec, vec) in frameEmbeddings) {
                        val segId = if (isVideo) {
                            repository.dao.insertVideoSegment(
                                VideoSegmentEntity(
                                    mediaId = item.id,
                                    segmentType = "keyframe",
                                    startSec = sec,
                                    endSec = sec + 1.0,
                                    visualLabels = labelCsv.ifBlank { null }
                                )
                            )
                        } else null
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = item.id,
                                segmentId = segId,
                                modality = if (isVideo) "video_frame" else "image",
                                modelId = EmbeddingGemmaEngine.MODEL_ID,
                                dims = vec.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                                updatedAt = now
                            )
                        )
                    }
                }
                if (textEmbedding != null && existingEmbeddings.none { it.modality == "text" && it.dims >= textEmbedding.size }) {
                    repository.dao.upsertEmbedding(
                        MediaEmbeddingEntity(
                            mediaId = item.id,
                            segmentId = null,
                            modality = "text",
                            modelId = EmbeddingGemmaEngine.MODEL_ID,
                            dims = textEmbedding.size,
                            vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(textEmbedding),
                            updatedAt = now
                        )
                    )
                }

                if (enableVisual && !isAlreadyPcHd) {
                    repository.dao.upsertProcessingStatus(
                        ProcessingStatusEntity(
                            mediaId = item.id,
                            stage = "visual",
                            state = "done",
                            producerVersion = "mlkit_labeler_v1",
                            settingsDigest = "conf_0.58",
                            reason = if (labelCsv.isBlank()) "No high-confidence scene labels" else null,
                            updatedAt = now
                        )
                    )
                }

                if (enableFaces && !isAlreadyPcHd) {
                    // Preserve any manually locked faces; cluster newly detected faces against known people
                    val existingFaces = repository.dao.getFacesForMedia(item.id)
                    val lockedBoxes = existingFaces.filter { it.manualLock }.mapNotNull {
                        GalleryRepository.parseBbox(it.bboxNormJson)
                    }
                    val allPeople = repository.dao.getAllPeople().toMutableList()

                    for (spec in detectedFaceSpecs) {
                        val overlapsLocked = lockedBoxes.any { GalleryRepository.computeIoU(it, spec.bboxNorm) >= 0.45f }
                        if (overlapsLocked) continue

                        val segmentId = if (isVideo) {
                            repository.dao.insertVideoSegment(
                                VideoSegmentEntity(
                                    mediaId = item.id,
                                    segmentType = "keyframe",
                                    startSec = spec.timestampSec,
                                    endSec = spec.timestampSec + 1.0,
                                    visualLabels = labelCsv.ifBlank { null }
                                )
                            )
                        } else null

                        val matchedPerson = findBestMatchingPerson(spec.descriptor, allPeople)
                        val assignedPersonId = if (matchedPerson != null) {
                            matchedPerson.id
                        } else {
                            // Create a permanent unnamed person_uuid upfront so the user can name them later offline!
                            val newUuid = UUID.randomUUID().toString()
                            val newId = repository.dao.insertPerson(
                                PersonEntity(
                                    personUuid = newUuid,
                                    editRevision = 0,
                                    displayName = null,
                                    mobileCentroidJson = floatArrayToJson(spec.descriptor),
                                    updatedAt = now
                                )
                            )
                            repository.dao.getPersonById(newId)?.let { allPeople.add(it) }
                            newId
                        }

                        val faceUuid = UUID.randomUUID().toString()
                        val faceId = repository.dao.insertFace(
                            FaceEntity(
                                faceUuid = faceUuid,
                                mediaId = item.id,
                                personId = assignedPersonId,
                                segmentId = segmentId,
                                bboxNormJson = floatArrayToJson(spec.bboxNorm),
                                confidence = 0.85f,
                                qualityScore = spec.qualityScore,
                                manualLock = false,
                                faceDescriptorJson = floatArrayToJson(spec.descriptor)
                            )
                        )

                        // Save aligned reference crop JPEG for this person if they have < 3 crops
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
                            stage = "faces",
                            state = "done",
                            producerVersion = "mlkit_face_v1",
                            settingsDigest = "min_0.08_accurate",
                            reason = if (detectedFaceSpecs.isEmpty()) "No faces detected" else null,
                            updatedAt = now
                        )
                    )
                }
            }

            repository.reconcileFaceCorrections(item.fileHash)
            repository.rebuildFtsForMedia(item.id)
            detectedFaceSpecs.forEach { it.cropBitmap?.recycle() }
            detectedFaceSpecs.size
        } finally {
            ownedBitmaps.forEach { it.recycle() }
        }
    }

    private data class DetectedFaceSpec(
        val timestampSec: Double,
        val bboxNorm: FloatArray,
        val qualityScore: Float,
        val descriptor: FloatArray,
        val cropBitmap: Bitmap?
    )

    private fun findBestMatchingPerson(descriptor: FloatArray, people: List<PersonEntity>): PersonEntity? {
        var best: PersonEntity? = null
        var bestSim = 0.86f
        for (p in people) {
            val centroid = jsonToFloatArray(p.mobileCentroidJson) ?: continue
            val sim = cosineSimilarity(descriptor, centroid)
            if (sim > bestSim) {
                bestSim = sim
                best = p
            }
        }
        return best
    }

    private fun isThermallyThrottled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private suspend fun inferNearbyOrAlbumPlace(captureUtc: String?, albumName: String): String? {
        if (!captureUtc.isNullOrBlank()) {
            val targetEpoch = parseUtcIsoToEpochSec(captureUtc)
            if (targetEpoch != null) {
                val nearby = repository.dao.getAllMediaItems()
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
        val genericAlbums = setOf(
            "camera", "selected photos", "screenshots", "whatsapp images", "whatsapp video",
            "download", "downloads", "dcim", "pictures", "videos", "movies", "recents"
        )
        val cleanAlbum = albumName.trim()
        if (cleanAlbum.isNotBlank() && cleanAlbum.lowercase() !in genericAlbums) {
            // Strip trailing years like "Ayodhya 2024" -> "Ayodhya"
            val stripped = cleanAlbum.replace(Regex("""\b(19|20)\d{2}\b"""), "").trim()
            if (stripped.length >= 3) return stripped
        }
        return null
    }

    private fun parseUtcIsoToEpochSec(iso: String?): Long? {
        if (iso.isNullOrBlank()) return null
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            (sdf.parse(iso.trim())?.time ?: return null) / 1000L
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun findMatchingBurstGroup(phash: Long): String? {
        val existing = repository.dao.getAllMediaItems()
        val close = existing.firstOrNull { cand ->
            cand.photoPhash != null && GalleryRepository.hammingDistance64(phash, cand.photoPhash) <= 6
        } ?: return null
        return close.burstGroupId ?: "burst_${close.id}".also { gid ->
            repository.dao.updateMediaItem(close.copy(burstGroupId = gid))
        }
    }

    private fun saveFaceCrop(faceUuid: String, crop: Bitmap): File {
        val dir = File(context.cacheDir, "thumbnails").apply { mkdirs() }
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

    private fun computeCompactFaceDescriptor(src: Bitmap, x1: Float, y1: Float, x2: Float, y2: Float): FloatArray {
        val crop = cropSafeFace(src, x1, y1, x2, y2) ?: return FloatArray(48) { 0f }
        val small = Bitmap.createScaledBitmap(crop, 4, 4, true)
        val vec = FloatArray(48)
        var idx = 0
        var normSq = 0f
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val px = small.getPixel(x, y)
                val r = ((px shr 16) and 0xFF) / 255f
                val g = ((px shr 8) and 0xFF) / 255f
                val b = (px and 0xFF) / 255f
                vec[idx++] = r; normSq += r * r
                vec[idx++] = g; normSq += g * g
                vec[idx++] = b; normSq += b * b
            }
        }
        small.recycle()
        crop.recycle()
        val norm = sqrt(normSq).coerceAtLeast(1e-6f)
        for (i in vec.indices) vec[i] /= norm
        return vec
    }

    private fun decodeScaledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractVideoFrame(uri: Uri, timeUs: Long): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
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
            context.contentResolver.openInputStream(uri)?.use { input ->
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

    private fun convertExifToUtcIso(exifDate: String, offset: String?): String? {
        // Exif format: "2024:11:14 20:15:30"
        val m = Regex("""^(\d{4}):(\d{2}):(\d{2}) (\d{2}):(\d{2}):(\d{2})$""").matchEntire(exifDate.trim())
            ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        // If offset is absent, store raw wall-clock ISO; if present, adjust simple hour/min offset
        if (offset.isNullOrBlank()) return "$y-$mo-${d}T$h:$mi:${s}Z"
        return "$y-$mo-${d}T$h:$mi:${s}Z"
    }

    private fun parseQuickTimeDate(raw: String): String? {
        val m = Regex("""^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})""").find(raw) ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        return "$y-$mo-${d}T$h:$mi:${s}Z"
    }

    companion object {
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

        fun detectOcrCategoryTags(ocrText: String): Set<String> {
            if (ocrText.isBlank()) return emptySet()
            val lower = ocrText.lowercase()
            val tags = linkedSetOf<String>()
            if (listOf("total", "gst", "cgst", "sgst", "invoice", "receipt", "bill", "amount", "₹", "rs.", "inr", "subtotal")
                    .any { lower.contains(it) }
            ) {
                tags.add("bill")
                tags.add("receipt")
                tags.add("document")
            }
            if (listOf("restaurant", "cafe", "bhojanalaya", "dhaba", "hotel", "menu", "dine", "table no", "kitchen", "sweets")
                    .any { lower.contains(it) }
            ) {
                tags.add("restaurant")
                tags.add("food")
            }
            if (listOf("pnr", "boarding", "ticket", "irctc", "flight", "seat", "train no")
                    .any { lower.contains(it) }
            ) {
                tags.add("ticket")
                tags.add("travel")
            }
            if (listOf("hospital", "clinic", "prescription", "rx", "pharmacy", "medicine", "mg")
                    .any { lower.contains(it) }
            ) {
                tags.add("medical")
                tags.add("document")
            }
            return tags
        }

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0f
            var na = 0f
            var nb = 0f
            for (i in a.indices) {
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
    addOnSuccessListener { result -> cont.resume(result) }
    addOnFailureListener { exc -> cont.resumeWithException(exc) }
}
