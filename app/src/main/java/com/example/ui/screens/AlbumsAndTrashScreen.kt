package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import com.example.R
import com.example.data.db.AlbumSummary
import com.example.data.db.TimelineMediaItem

@Composable
fun AlbumsScreen(
    albums: List<AlbumSummary>,
    removedCount: Int,
    onOpenAlbum: (AlbumSummary) -> Unit = {},
    onExcludeAlbum: (AlbumSummary) -> Unit,
    onReincludeAlbum: (AlbumSummary) -> Unit,
    onOpenRemovedItems: () -> Unit,
    onAddPhotosToAlbum: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    var albumPendingExclusion by remember { mutableStateOf<AlbumSummary?>(null) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("albums_list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Removed / Trash safety-net entry
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onOpenRemovedItems)
                    .testTag("open_removed_trash_card")
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "Removed items and Trash",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Removed & Trash Safety Net",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = if (removedCount == 0) "No removed items" else "$removedCount items can be restored anytime",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }

        if (albums.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text("No albums added yet", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Select whole folders like Camera, Pictures, or WhatsApp to see your albums here and control privacy.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = onAddPhotosToAlbum,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Select Gallery Folder", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Your Albums (${albums.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    OutlinedButton(
                        onClick = onAddPhotosToAlbum,
                        modifier = Modifier.testTag("albums_add_folder_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CreateNewFolder,
                            contentDescription = "Add Gallery Folder",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Add Folder", maxLines = 1, softWrap = false)
                    }
                }
            }

            items(albums, key = { "${it.volumeName}:${it.bucketId}" }) { album ->
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenAlbum(album) }
                        .testTag("album_card_${album.bucketId}")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surface),
                            contentAlignment = Alignment.Center
                        ) {
                            if (album.coverUri != null) {
                                AsyncImage(
                                    model = Uri.parse(album.coverUri),
                                    imageLoader = videoImageLoader,
                                    contentDescription = album.albumName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Icon(Icons.Filled.Folder, contentDescription = null)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = album.albumName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${album.itemCount} items · ${if (album.isExcluded) "Excluded from smart gallery" else "${album.indexedCount} searchable"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (album.isExcluded) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Filled.Lock,
                                        contentDescription = "Excluded",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "Hidden from search, faces & PC sync",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = "Exclude",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Switch(
                                checked = album.isExcluded,
                                onCheckedChange = { shouldExclude ->
                                    if (shouldExclude) {
                                        albumPendingExclusion = album
                                    } else {
                                        onReincludeAlbum(album)
                                    }
                                },
                                modifier = Modifier.testTag("exclude_album_switch_${album.bucketId}")
                            )
                        }
                    }
                }
            }
        }
    }

    albumPendingExclusion?.let { target ->
        AlertDialog(
            onDismissRequest = { albumPendingExclusion = null },
            title = { Text("Exclude \"${target.albumName}\"?") },
            text = {
                Text(
                    "Your original files stay untouched on this phone. Smart search entries, captions, transcripts, and face tags for items unique to this album will be removed immediately. Your personal Memory Notes and face corrections remain recoverable."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onExcludeAlbum(target)
                        albumPendingExclusion = null
                    },
                    modifier = Modifier.testTag("confirm_exclude_album_button")
                ) {
                    Text("Exclude & Remove Search Data")
                }
            },
            dismissButton = {
                TextButton(onClick = { albumPendingExclusion = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun AlbumDetailScreen(
    albumName: String,
    isExcluded: Boolean,
    albumPhotos: List<TimelineMediaItem>,
    onBack: () -> Unit,
    onOpenMedia: (mediaId: Long) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("album_detail_back_button")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = albumName,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (isExcluded) "Excluded from smart gallery" else "${albumPhotos.size} items",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (albumPhotos.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (isExcluded) {
                        "This album is excluded from AI Gallery. Turn off Exclude in Albums to browse its items here."
                    } else {
                        "No active items in this album."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("album_detail_grid")
            ) {
                items(albumPhotos, key = { it.copy.mobileUri }) { entry ->
                    val item = entry.item
                    val isVideo = item?.mediaType == "video"
                    Box(
                        modifier = Modifier
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .clickable { item?.id?.let(onOpenMedia) }
                    ) {
                        AsyncImage(
                            model = Uri.parse(entry.copy.mobileUri),
                            imageLoader = videoImageLoader,
                            contentDescription = entry.copy.displayName.ifBlank { "Album item" },
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        if (isVideo) {
                            Surface(
                                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = "Video",
                                        tint = MaterialTheme.colorScheme.inverseOnSurface,
                                        modifier = Modifier.size(12.dp)
                                    )
                                    Text(
                                        text = formatDurationSec(item?.durationSec ?: 0.0),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.inverseOnSurface
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun RemovedItemsScreen(
    removedItems: List<TimelineMediaItem>,
    onBack: () -> Unit,
    onRestoreCopy: (mobileUri: String) -> Unit,
    onForgetPermanently: (mobileUri: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }
    var pendingForgetItem by remember { mutableStateOf<TimelineMediaItem?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
            }
            Column {
                Text("Removed & Trash", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "Restore items removed from AI Gallery anytime",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (removedItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No removed items. Items removed from AI Gallery stay recoverable here without touching your device originals.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(removedItems, key = { it.copy.mobileUri }) { entry ->
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AsyncImage(
                                model = Uri.parse(entry.copy.mobileUri),
                                imageLoader = videoImageLoader,
                                contentDescription = entry.copy.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(10.dp))
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.copy.displayName.ifBlank { "Saved item" },
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1
                                )
                                val statusLabel = if (entry.copy.copyRemovalState == "system_trashed") {
                                    "Moved to Android Trash (30-day OS retention)"
                                } else {
                                    "Removed from AI Gallery · Original untouched"
                                }
                                Text(
                                    text = statusLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { onRestoreCopy(entry.copy.mobileUri) }) {
                                Icon(Icons.Filled.Restore, contentDescription = stringResource(R.string.cd_restore_item))
                            }
                            IconButton(onClick = { pendingForgetItem = entry }) {
                                Icon(Icons.Filled.DeleteForever, contentDescription = stringResource(R.string.cd_delete_item))
                            }
                        }
                    }
                }
            }
        }
    }

    pendingForgetItem?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingForgetItem = null },
            title = { Text("Clear entry from Removed Items?") },
            text = {
                Text(
                    "\"${target.copy.displayName.ifBlank { "This item" }}\" will be removed from AI Gallery's recovery list. Your original file on the phone stays untouched."
                )
            },
            confirmButton = {
                Button(onClick = {
                    onForgetPermanently(target.copy.mobileUri)
                    pendingForgetItem = null
                }) {
                    Text("Clear Entry")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingForgetItem = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}
