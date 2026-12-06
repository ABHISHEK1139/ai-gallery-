package com.example.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest

data class SafMediaEntry(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val albumName: String,
    val bucketId: String,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L
)

data class SafFolderScanResult(
    val rootFolderName: String,
    val treeUri: Uri,
    val entries: List<SafMediaEntry>,
    val scanSucceeded: Boolean = true
)

/**
 * Zero-permission Storage Access Framework (SAF) folder scanner.
 * Lets the user select an entire gallery folder (e.g., Camera, Pictures, WhatsApp Images,
 * or DCIM) with one tap and recursively discovers all photos & videos inside, preserving
 * real subfolder album names without requesting broad storage permissions.
 */
object SafFolderScanner {

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng")
    private val VIDEO_EXTENSIONS = setOf("mp4", "mov", "mkv", "webm", "3gp", "avi", "m4v")

    fun persistTreePermission(context: Context, treeUri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Some OEM document providers keep read access for the session without persistable flag
        }
    }

    /**
     * Derives a collision-free, deterministic bucket ID from the provider authority, tree URI,
     * and parent document ID so two separate "Camera" folders (or non-ASCII/Hindi folder names)
     * never collide in album exclusion or album browsing.
     */
    fun deriveStableBucketId(authority: String?, treeUriString: String, parentDocId: String): String {
        val raw = "${authority.orEmpty()}|$treeUriString|$parentDocId"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "saf_$hash"
    }

    fun resolveFolderLabel(context: Context, treeUri: Uri): String {
        return try {
            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            var label: String? = null
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    label = cursor.getString(0)
                }
            }
            label?.takeIf { it.isNotBlank() }
                ?: treeDocId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Gallery Folder" }
        } catch (_: Exception) {
            treeUri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { "Gallery Folder" }
                ?: "Gallery Folder"
        }
    }

    suspend fun scanFolderTree(
        context: Context,
        treeUri: Uri,
        maxDepth: Int = 5
    ): SafFolderScanResult = withContext(Dispatchers.IO) {
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return@withContext SafFolderScanResult(
                rootFolderName = resolveFolderLabel(context, treeUri),
                treeUri = treeUri,
                entries = emptyList(),
                scanSucceeded = false
            )
        }
        val rootName = resolveFolderLabel(context, treeUri)
        val results = mutableListOf<SafMediaEntry>()
        val visitedDirs = mutableSetOf<String>()
        val treeUriStr = treeUri.toString()
        val authority = treeUri.authority
        var rootQuerySucceeded = false

        fun walk(dirDocId: String, currentAlbumName: String, depth: Int) {
            if (depth > maxDepth || !visitedDirs.add(dirDocId)) return
            val childrenUri = try {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            } catch (_: Exception) {
                return
            }
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            try {
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    if (depth == 0) rootQuerySucceeded = true
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    while (cursor.moveToNext()) {
                        val childId = if (idIdx >= 0) cursor.getString(idIdx) else null
                        val childName = (if (nameIdx >= 0) cursor.getString(nameIdx) else null).orEmpty()
                        val childMime = (if (mimeIdx >= 0) cursor.getString(mimeIdx) else null).orEmpty()
                        val childSize = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                        val childMod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                        if (childId.isNullOrBlank()) continue
                        if (childName.startsWith(".")) continue // Skip hidden .thumbnails / .trashed folders

                        if (childMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            val nextAlbum = childName.ifBlank { currentAlbumName }
                            walk(childId, nextAlbum, depth + 1)
                        } else if (isSupportedMedia(childMime, childName)) {
                            val docUri = try {
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                            } catch (_: Exception) {
                                continue
                            }
                            val cleanAlbum = currentAlbumName.ifBlank { rootName }
                            val bucket = deriveStableBucketId(authority, treeUriStr, dirDocId)
                            results.add(
                                SafMediaEntry(
                                    uri = docUri,
                                    displayName = childName.ifBlank { "media_item" },
                                    mimeType = childMime,
                                    albumName = cleanAlbum,
                                    bucketId = bucket,
                                    sizeBytes = childSize,
                                    lastModifiedMs = childMod
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {
                // Skip unreadable subfolder gracefully without aborting scan
            }
        }

        walk(rootDocId, rootName, 0)
        SafFolderScanResult(
            rootFolderName = rootName,
            treeUri = treeUri,
            entries = results,
            scanSucceeded = rootQuerySucceeded
        )
    }

    internal fun isSupportedMedia(mimeType: String, fileName: String): Boolean {
        if (mimeType.startsWith("image/", ignoreCase = true) || mimeType.startsWith("video/", ignoreCase = true)) {
            return true
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS || ext in VIDEO_EXTENSIONS
    }
}
