package com.example.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.example.data.ExternalDeletionResult
import com.example.data.GalleryRepository
import com.example.data.db.MediaCopyEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import kotlin.coroutines.coroutineContext

enum class MediaAccessLevel {
    FULL,
    LIMITED,
    DENIED
}

data class MediaStoreScanEntry(
    val uri: Uri,
    val isVideo: Boolean,
    val displayName: String,
    val mimeType: String,
    val albumName: String,
    val bucketId: String,
    val volumeName: String,
    val sizeBytes: Long,
    val modifiedEpochSec: Long,
    val dateTakenMs: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long
)

data class LibraryReconcileSummary(
    val accessLevel: MediaAccessLevel,
    val addedOrUpdatedCount: Int = 0,
    val movedCount: Int = 0,
    val unchangedCount: Int = 0,
    val deletionResult: ExternalDeletionResult = ExternalDeletionResult()
)

/**
 * Manages Android 14+ Selected Photos Access ("Allow limited access" / "Allow all" / "Don't allow"),
 * fast incremental MediaStore syncing for 5,000–20,000-item libraries, and automatic cleanup of
 * photos/videos that have been deleted by other apps.
 */
class MediaLibrarySyncManager(
    private val context: Context,
    private val repository: GalleryRepository,
    private val ingestor: MediaMetadataIngestor
) {
    private val reconcileMutex = Mutex()
    @Volatile
    private var lastExternalUriCheckMs: Long = 0L

    /**
     * Runs a fast incremental scan of device photos & videos from MediaStore (when permitted)
     * and purges local database data for any photo or video deleted externally by another app.
     */
    suspend fun syncAndReconcile(
        forceExternalUriCheck: Boolean = false,
        onProgress: (label: String) -> Unit = {}
    ): LibraryReconcileSummary = reconcileMutex.withLock {
        withContext(Dispatchers.IO) {
            val access = evaluateMediaAccessLevel(context)
            var addedOrUpdated = 0
            var moved = 0
            var unchanged = 0
            val missingUris = mutableListOf<String>()

            val allExistingCopies = repository.dao.getAllMediaCopies()
            val mediaStoreCopiesByUri = allExistingCopies
                .filter { it.sourceKind == "mediastore" }
                .associateBy { it.mobileUri }

            if (access != MediaAccessLevel.DENIED) {
                val canQueryImages = hasImageReadAccess(context)
                val canQueryVideos = hasVideoReadAccess(context)
                val liveEntries = mutableListOf<MediaStoreScanEntry>()
                var imageQueryOk = false
                var videoQueryOk = false

                if (canQueryImages) {
                    val images = queryMediaStoreCollection(isVideo = false)
                    if (images != null) {
                        imageQueryOk = true
                        liveEntries.addAll(images)
                    }
                }
                if (canQueryVideos) {
                    val videos = queryMediaStoreCollection(isVideo = true)
                    if (videos != null) {
                        videoQueryOk = true
                        liveEntries.addAll(videos)
                    }
                }

                val liveUriSet = HashSet<String>(liveEntries.size * 2)
                val toIngest = mutableListOf<MediaStoreScanEntry>()

                for (entry in liveEntries) {
                    coroutineContext.ensureActive()
                    val uriStr = entry.uri.toString()
                    liveUriSet.add(uriStr)

                    val existing = mediaStoreCopiesByUri[uriStr]
                    if (existing != null &&
                        existing.mediaId != null &&
                        existing.sizeBytes == entry.sizeBytes &&
                        existing.modifiedEpoch == entry.modifiedEpochSec &&
                        existing.accessible
                    ) {
                        // Fast path: content untouched; only update album/filename if moved in another app
                        if (existing.album != entry.albumName ||
                            existing.bucketId != entry.bucketId ||
                            existing.volumeName != entry.volumeName ||
                            existing.displayName != entry.displayName
                        ) {
                            updateCopyMetadataInPlace(existing, entry)
                            moved++
                        } else {
                            unchanged++
                        }
                    } else {
                        toIngest.add(entry)
                    }
                }

                // Ingest only newly added or modified files (skipping unchanged items for 20k speed)
                val totalNew = toIngest.size
                var sinceLastBump = 0
                toIngest.forEachIndexed { index, entry ->
                    coroutineContext.ensureActive()
                    if (index == 0 || (index + 1) % 10 == 0 || index + 1 == totalNew) {
                        onProgress("Syncing ${index + 1} of $totalNew items...")
                    }
                    val ok = ingestor.ingestMediaStoreEntry(
                        uri = entry.uri,
                        displayName = entry.displayName,
                        mimeType = entry.mimeType,
                        albumName = entry.albumName,
                        bucketId = entry.bucketId,
                        volumeName = entry.volumeName,
                        sizeBytes = entry.sizeBytes,
                        lastModifiedMs = entry.modifiedEpochSec * 1000L,
                        dateTakenMs = entry.dateTakenMs,
                        knownWidth = entry.width,
                        knownHeight = entry.height,
                        knownDurationMs = entry.durationMs,
                        bumpRevision = false
                    )
                    if (ok) {
                        addedOrUpdated++
                        sinceLastBump++
                        if (sinceLastBump >= 50) {
                            repository.bumpLibraryRevision()
                            sinceLastBump = 0
                        }
                    }
                }

                // Detect MediaStore originals deleted by other apps (or revoked in Limited Access)
                // Strictly check only collections whose MediaStore query actually succeeded.
                for ((uriStr, _) in mediaStoreCopiesByUri) {
                    if (uriStr in liveUriSet) continue
                    val isVideoUri = uriStr.contains("/video/", ignoreCase = true)
                    val isImageUri = uriStr.contains("/images/", ignoreCase = true)
                    val shouldVerifyMissing = when {
                        isVideoUri -> videoQueryOk
                        isImageUri -> imageQueryOk
                        else -> imageQueryOk && videoQueryOk
                    }
                    if (shouldVerifyMissing) {
                        missingUris.add(uriStr)
                    }
                }
            }

            // Detect externally deleted legacy picker_grant / saf_tree originals (throttled to avoid
            // opening thousands of ContentResolver descriptors on every app foreground resume)
            val nowMs = System.currentTimeMillis()
            val shouldCheckExternalUris = forceExternalUriCheck ||
                lastExternalUriCheckMs == 0L ||
                (nowMs - lastExternalUriCheckMs) >= 5L * 60L * 1000L
            if (shouldCheckExternalUris) {
                val nonMediaStoreCopies = allExistingCopies.filter { it.sourceKind != "mediastore" }
                for (copy in nonMediaStoreCopies) {
                    coroutineContext.ensureActive()
                    if (isUriDeletedExternally(context, Uri.parse(copy.mobileUri))) {
                        missingUris.add(copy.mobileUri)
                    }
                }
                lastExternalUriCheckMs = System.currentTimeMillis()
            }

            val deletionResult = if (missingUris.isNotEmpty()) {
                onProgress("Cleaning up ${missingUris.size} removed items...")
                repository.purgeExternallyDeletedCopies(missingUris)
            } else {
                ExternalDeletionResult()
            }

            if ((addedOrUpdated > 0 || moved > 0) && deletionResult.removedCopyCount == 0) {
                repository.bumpLibraryRevision()
            }

            LibraryReconcileSummary(
                accessLevel = access,
                addedOrUpdatedCount = addedOrUpdated,
                movedCount = moved,
                unchangedCount = unchanged,
                deletionResult = deletionResult
            )
        }
    }

    private suspend fun updateCopyMetadataInPlace(
        existing: MediaCopyEntity,
        entry: MediaStoreScanEntry
    ) {
        repository.database.withTransaction {
            repository.dao.upsertMediaCopy(
                existing.copy(
                    volumeName = entry.volumeName,
                    bucketId = entry.bucketId,
                    album = entry.albumName,
                    displayName = entry.displayName,
                    accessible = true
                )
            )
            existing.mediaId?.let { mediaId ->
                val item = repository.dao.getMediaItemById(mediaId)
                if (item != null) {
                    val eligible = repository.dao.countEligibleCopiesForMedia(mediaId)
                    if (eligible == 0 && item.pcAnalysisState != "excluded") {
                        repository.dao.updateMediaItem(
                            item.copy(pcAnalysisState = "excluded", updatedAt = repository.nowUtcIso())
                        )
                    } else if (eligible > 0 && item.pcAnalysisState == "excluded") {
                        val hasExistingPcResults = item.sceneDescription.isNotBlank() ||
                            item.visualLabels.isNotBlank() ||
                            item.ocrText.isNotBlank()
                        val restoredState = if (hasExistingPcResults) "ready" else "pending_pc"
                        repository.dao.updateMediaItem(
                            item.copy(pcAnalysisState = restoredState, updatedAt = repository.nowUtcIso())
                        )
                    }
                }
                repository.rebuildFtsForMediaInTx(mediaId)
            }
        }
    }

    private fun queryMediaStoreCollection(isVideo: Boolean): List<MediaStoreScanEntry>? {
        val collectionUri = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val projectionList = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projectionList.add(MediaStore.MediaColumns.VOLUME_NAME)
        }
        if (isVideo) {
            projectionList.add(MediaStore.Video.VideoColumns.DURATION)
        }

        val selection = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                "${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                "${MediaStore.MediaColumns.IS_PENDING} = 0"
            else -> null
        }

        val results = mutableListOf<MediaStoreScanEntry>()
        return try {
            context.contentResolver.query(
                collectionUri,
                projectionList.toTypedArray(),
                selection,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val takenCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_TAKEN)
                val widthCol = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                val bucketIdCol = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_ID)
                val bucketNameCol = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
                val volumeCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
                } else -1
                val durationCol = if (isVideo) {
                    cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION)
                } else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val contentUri = ContentUris.withAppendedId(collectionUri, id)
                    val displayName = if (nameCol >= 0 && !cursor.isNull(nameCol)) {
                        cursor.getString(nameCol).orEmpty().ifBlank { "media_$id" }
                    } else "media_$id"
                    val mimeType = if (mimeCol >= 0 && !cursor.isNull(mimeCol)) {
                        cursor.getString(mimeCol).orEmpty()
                    } else if (isVideo) "video/mp4" else "image/jpeg"
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    val modifiedSec = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                    val takenMs = if (takenCol >= 0 && !cursor.isNull(takenCol)) cursor.getLong(takenCol) else 0L
                    val width = if (widthCol >= 0 && !cursor.isNull(widthCol)) cursor.getInt(widthCol) else 0
                    val height = if (heightCol >= 0 && !cursor.isNull(heightCol)) cursor.getInt(heightCol) else 0
                    val rawBucketName = if (bucketNameCol >= 0 && !cursor.isNull(bucketNameCol)) {
                        cursor.getString(bucketNameCol).orEmpty().trim()
                    } else ""
                    val albumName = rawBucketName.ifBlank { "Camera" }
                    val rawBucketId = if (bucketIdCol >= 0 && !cursor.isNull(bucketIdCol)) {
                        cursor.getString(bucketIdCol).orEmpty().trim()
                    } else ""
                    val bucketId = rawBucketId.ifBlank { SafFolderScanner.deriveLegacyBucketId(albumName) }
                    val volumeName = if (volumeCol >= 0 && !cursor.isNull(volumeCol)) {
                        cursor.getString(volumeCol).orEmpty().ifBlank { "external_primary" }
                    } else "external_primary"
                    val durationMs = if (durationCol >= 0 && !cursor.isNull(durationCol)) {
                        cursor.getLong(durationCol)
                    } else 0L

                    results.add(
                        MediaStoreScanEntry(
                            uri = contentUri,
                            isVideo = isVideo,
                            displayName = displayName,
                            mimeType = mimeType,
                            albumName = albumName,
                            bucketId = bucketId,
                            volumeName = volumeName,
                            sizeBytes = size,
                            modifiedEpochSec = modifiedSec,
                            dateTakenMs = takenMs,
                            width = width,
                            height = height,
                            durationMs = durationMs
                        )
                    )
                }
            }
            results
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Registers a live ContentObserver on MediaStore images & videos so photos/videos added or
     * deleted by other apps trigger automatic incremental reconciliation.
     */
    fun registerMediaObserver(onMediaChanged: () -> Unit): ContentObserver {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onMediaChanged()
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onMediaChanged()
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
            context.contentResolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                true,
                observer
            )
        }
        return observer
    }

    fun unregisterMediaObserver(observer: ContentObserver) {
        runCatching {
            context.contentResolver.unregisterContentObserver(observer)
        }
    }

    companion object {
        /**
         * Permissions to request via [androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions].
         * On Android 14+ (API 34+), requesting READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, and
         * READ_MEDIA_VISUAL_USER_SELECTED displays the native OS dialog:
         * "Allow limited access" / "Allow all" / "Don't allow".
         */
        fun requiredMediaPermissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        fun hasImageReadAccess(context: Context): Boolean = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                isGranted(context, Manifest.permission.READ_MEDIA_IMAGES) ||
                    isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                isGranted(context, Manifest.permission.READ_MEDIA_IMAGES)
            else -> isGranted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        fun hasVideoReadAccess(context: Context): Boolean = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                isGranted(context, Manifest.permission.READ_MEDIA_VIDEO) ||
                    isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)
            else -> isGranted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        fun evaluateMediaAccessLevel(context: Context): MediaAccessLevel = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                val fullImages = isGranted(context, Manifest.permission.READ_MEDIA_IMAGES)
                val fullVideos = isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)
                val limited = isGranted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                when {
                    fullImages || fullVideos -> MediaAccessLevel.FULL
                    limited -> MediaAccessLevel.LIMITED
                    else -> MediaAccessLevel.DENIED
                }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                val images = isGranted(context, Manifest.permission.READ_MEDIA_IMAGES)
                val videos = isGranted(context, Manifest.permission.READ_MEDIA_VIDEO)
                if (images || videos) MediaAccessLevel.FULL else MediaAccessLevel.DENIED
            }
            else -> {
                if (isGranted(context, Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    MediaAccessLevel.FULL
                } else {
                    MediaAccessLevel.DENIED
                }
            }
        }

        private fun isGranted(context: Context, permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

        /**
         * Returns true ONLY when the target content URI is definitively missing / deleted
         * (e.g., deleted externally by another app). Does NOT treat transient errors as deleted.
         */
        fun isUriDeletedExternally(context: Context, uri: Uri): Boolean {
            return try {
                val cursor = context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )
                if (cursor == null) {
                    // Fallback check via descriptor before declaring deleted
                    return try {
                        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { false } ?: true
                    } catch (_: FileNotFoundException) {
                        true
                    } catch (_: IllegalArgumentException) {
                        true
                    } catch (_: SecurityException) {
                        false
                    }
                }
                cursor.use { c ->
                    if (!c.moveToFirst()) return true
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx) && c.getLong(sizeIdx) < 0L) return true
                    false
                }
            } catch (_: FileNotFoundException) {
                true
            } catch (_: IllegalArgumentException) {
                true
            } catch (_: SecurityException) {
                // Do not wipe on temporary/revoked SAF permission unless user explicitly revoked
                false
            } catch (_: Throwable) {
                false
            }
        }
    }
}
