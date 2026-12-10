package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Collections
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.data.db.TimelineMediaItem
import com.example.media.MediaAccessLevel
import com.example.ui.GalleryViewModel
import com.example.ui.theme.LocalGallerySemanticColors
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Locale

private sealed interface PhotoGridEntry {
    data class DateHeader(val uniqueKey: String, val key: String, val label: String, val count: Int) : PhotoGridEntry
    data class MediaCell(val timelineItem: TimelineMediaItem, val flatIndex: Int) : PhotoGridEntry
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotosScreen(
    viewModel: GalleryViewModel,
    onRequestMediaAccess: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onOpenViewer: (List<TimelineMediaItem>, Int) -> Unit,
    onOpenPcSync: () -> Unit,
    onShareSelected: (List<String>) -> Unit,
    onDeleteFromDevice: ((List<String>) -> Unit)? = null
) {
    val timeline by viewModel.timeline.collectAsStateWithLifecycle()
    val favoriteCount by viewModel.favoriteCount.collectAsStateWithLifecycle()
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val syncCounts by viewModel.syncCounts.collectAsStateWithLifecycle()
    val selectedUris by viewModel.selectedUris.collectAsStateWithLifecycle()
    val mediaAccessLevel by viewModel.mediaAccessLevel.collectAsStateWithLifecycle()
    val isIngesting by viewModel.isIngesting.collectAsStateWithLifecycle()
    val ingestionLabel by viewModel.ingestionLabel.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()

    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    var showMoveAlbumDialog by remember { mutableStateOf(false) }
    var showRemoveChoiceDialog by remember { mutableStateOf(false) }
    var customAlbumName by remember { mutableStateOf("") }
    var selectedTargetBucketId by remember { mutableStateOf<String?>(null) }

    val visibleTimeline = remember(timeline, favoritesOnly) {
        if (favoritesOnly) timeline.filter { it.item?.isFavorite == true } else timeline
    }

    val effectiveColumns = if (prefs.largeThumbnailsEnabled) 2 else prefs.gridColumns.coerceIn(2, 4)
    val inSelectionMode = selectedUris.isNotEmpty()
    BackHandler(enabled = inSelectionMode) {
        viewModel.clearSelection()
    }
    val pendingCount = syncCounts.waitingCount + syncCounts.failedCount
    val showPendingBanner = pendingCount > 0 && pendingCount != prefs.dismissedPendingBannerCount

    val grouped by produceState(
        initialValue = if (visibleTimeline.size <= 300) buildDateGroupedGrid(visibleTimeline) else GroupedGridResult(emptyList()),
        key1 = visibleTimeline
    ) {
        value = if (visibleTimeline.size <= 300) {
            buildDateGroupedGrid(visibleTimeline)
        } else {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                buildDateGroupedGrid(visibleTimeline)
            }
        }
    }
    val dateJumpAnchors = remember(grouped) {
        grouped.entries.mapIndexedNotNull { idx, entry ->
            if (entry is PhotoGridEntry.DateHeader) entry.label to idx else null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AnimatedVisibility(visible = isIngesting) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp)
            ) {
                Text(
                    text = ingestionLabel.ifBlank { "Adding items..." },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }

        // Contextual multi-select action bar (long-press selection)
        AnimatedVisibility(visible = inSelectionMode) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        IconButton(
                            onClick = { viewModel.clearSelection() },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("photos_clear_selection_button")
                        ) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "Clear selection",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        Text(
                            text = "${selectedUris.size} selected",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { onShareSelected(selectedUris.toList()) },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("photos_share_selected_button")
                        ) {
                            Icon(
                                Icons.Filled.Share,
                                contentDescription = "Share selected",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        IconButton(
                            onClick = { showMoveAlbumDialog = true },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("photos_move_album_button")
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.DriveFileMove,
                                contentDescription = "Add to album",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        IconButton(
                            onClick = {
                                val hasDeviceMedia = selectedUris.any { it.startsWith("content://media/") }
                                if (onDeleteFromDevice != null && hasDeviceMedia) {
                                    showRemoveChoiceDialog = true
                                } else {
                                    viewModel.removeSelectedFromApp()
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("photos_remove_selected_button")
                        ) {
                            Icon(
                                Icons.Filled.DeleteOutline,
                                contentDescription = "Remove or delete selected",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }
        }

        if (timeline.isEmpty()) {
            EmptyPhotosState(
                accessLevel = mediaAccessLevel,
                onRequestMediaAccess = onRequestMediaAccess,
                onOpenAppSettings = onOpenAppSettings,
                onRefreshLibrary = { viewModel.syncDeviceMediaLibrary(silent = false) }
            )
        } else {
            // Compact toolbar: Library Refresh (and Manage Access when limited) + Large Thumbnails + Grid Density
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val isCompactWidth = maxWidth < 370.dp
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = if (isCompactWidth) 12.dp else 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (isCompactWidth) 4.dp else 8.dp)
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactWidth) 4.dp else 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (mediaAccessLevel == MediaAccessLevel.LIMITED) {
                            OutlinedButton(
                                onClick = onRequestMediaAccess,
                                contentPadding = PaddingValues(horizontal = if (isCompactWidth) 10.dp else 14.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .heightIn(min = 48.dp)
                                    .testTag("photos_manage_limited_access_button")
                            ) {
                                Icon(
                                    Icons.Filled.PhotoLibrary,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(if (isCompactWidth) 4.dp else 6.dp))
                                Text(
                                    text = "Manage access",
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        } else if (mediaAccessLevel == MediaAccessLevel.DENIED) {
                            OutlinedButton(
                                onClick = onRequestMediaAccess,
                                contentPadding = PaddingValues(horizontal = if (isCompactWidth) 10.dp else 14.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .heightIn(min = 48.dp)
                                    .testTag("photos_allow_access_button")
                            ) {
                                Icon(
                                    Icons.Filled.PhotoLibrary,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(if (isCompactWidth) 4.dp else 6.dp))
                                Text(
                                    text = "Allow access",
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(
                            onClick = { viewModel.syncDeviceMediaLibrary(silent = false) },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("photos_refresh_library_button")
                        ) {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = "Refresh device photos and videos",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(if (isCompactWidth) 2.dp else 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = prefs.largeThumbnailsEnabled,
                            onClick = { viewModel.setLargeThumbnails(!prefs.largeThumbnailsEnabled) },
                            label = {
                                Text(
                                    text = "Large",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier.testTag("photos_large_thumbs_toggle")
                        )
                        IconButton(
                            onClick = {
                                val nextCols = when (effectiveColumns) {
                                    2 -> 3
                                    3 -> 4
                                    else -> 2
                                }
                                if (prefs.largeThumbnailsEnabled) viewModel.setLargeThumbnails(false)
                                viewModel.setGridColumns(nextCols)
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("photos_grid_density_button")
                        ) {
                            Icon(
                                Icons.Filled.GridView,
                                contentDescription = "Change grid size ($effectiveColumns columns)",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Dismissible summary banner for items waiting on PC analysis
            AnimatedVisibility(visible = showPendingBanner) {
                PendingPcSummaryBanner(
                    pendingCount = pendingCount,
                    onOpenPcSync = onOpenPcSync,
                    onDismiss = { viewModel.dismissPendingBanner(pendingCount) }
                )
            }

            // Favorites filter chip + quick date-jump strip
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                item(key = "favorites_filter_chip") {
                    FilterChip(
                        selected = favoritesOnly,
                        onClick = { favoritesOnly = !favoritesOnly },
                        leadingIcon = {
                            Icon(
                                imageVector = if (favoritesOnly) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                                contentDescription = null,
                                tint = if (favoritesOnly) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = {
                            Text(
                                text = if (favoriteCount > 0) "Favorites ($favoriteCount)" else "Favorites",
                                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                                softWrap = false
                            )
                        },
                        modifier = Modifier.testTag("photos_favorites_filter_chip")
                    )
                }
                if (dateJumpAnchors.size > 1) {
                    items(dateJumpAnchors) { (label, targetIndex) ->
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .clickable {
                                    scope.launch { gridState.animateScrollToItem(targetIndex) }
                                }
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
            }

            if (favoritesOnly && visibleTimeline.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 28.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.errorContainer)
                    ) {
                        Icon(
                            Icons.Filled.Favorite,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = "No favorite photos yet",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Open any photo or video and tap the heart icon to save it to Favorites.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(20.dp))
                    OutlinedButton(
                        onClick = { favoritesOnly = false },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("photos_show_all_from_favorites_button")
                    ) {
                        Text("Show all photos", maxLines = 1, softWrap = false)
                    }
                }
            } else {
                // Main photo/video grid — photography is the hero, clean 3.dp gutters
                LazyVerticalGrid(
                    columns = GridCells.Fixed(effectiveColumns),
                    state = gridState,
                    contentPadding = PaddingValues(start = 4.dp, top = 8.dp, end = 4.dp, bottom = 88.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("photos_grid")
                ) {
                    items(
                        items = grouped.entries,
                        span = { entry ->
                            when (entry) {
                                is PhotoGridEntry.DateHeader -> GridItemSpan(effectiveColumns)
                                is PhotoGridEntry.MediaCell -> GridItemSpan(1)
                            }
                        },
                        key = { entry ->
                            when (entry) {
                                is PhotoGridEntry.DateHeader -> "hdr_${entry.uniqueKey}"
                                is PhotoGridEntry.MediaCell -> entry.timelineItem.copy.mobileUri
                            }
                        }
                    ) { entry ->
                        when (entry) {
                            is PhotoGridEntry.DateHeader -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = entry.label,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onBackground,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${entry.count}",
                                        style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }

                            is PhotoGridEntry.MediaCell -> {
                                val item = entry.timelineItem
                                val uri = item.copy.mobileUri
                                val isSelected = uri in selectedUris
                                PhotoGridTile(
                                    item = item,
                                    isSelected = isSelected,
                                    inSelectionMode = inSelectionMode,
                                    onClick = {
                                        if (inSelectionMode) {
                                            viewModel.toggleSelection(uri)
                                        } else {
                                            onOpenViewer(visibleTimeline, entry.flatIndex)
                                        }
                                    },
                                    onLongClick = { viewModel.toggleSelection(uri) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMoveAlbumDialog) {
        AlertDialog(
            onDismissRequest = { showMoveAlbumDialog = false },
            title = { Text("Add to album") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = customAlbumName,
                        onValueChange = {
                            customAlbumName = it
                            selectedTargetBucketId = albums.firstOrNull { album ->
                                album.albumName.equals(it.trim(), ignoreCase = true)
                            }?.bucketId
                        },
                        label = { Text("New or existing album name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("photos_album_name_input")
                    )
                    if (albums.isNotEmpty()) {
                        Text(
                            text = "Or pick an existing album:",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(albums.take(8)) { album ->
                                FilterChip(
                                    selected = selectedTargetBucketId == album.bucketId ||
                                        customAlbumName.equals(album.albumName, ignoreCase = true),
                                    onClick = {
                                        customAlbumName = album.albumName
                                        selectedTargetBucketId = album.bucketId
                                    },
                                    label = { Text(album.albumName, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.moveSelectedToAlbum(customAlbumName, selectedTargetBucketId)
                        customAlbumName = ""
                        selectedTargetBucketId = null
                        showMoveAlbumDialog = false
                    },
                    enabled = customAlbumName.isNotBlank(),
                    modifier = Modifier.testTag("photos_confirm_move_album_button")
                ) {
                    Text("Move")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    selectedTargetBucketId = null
                    showMoveAlbumDialog = false
                }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showRemoveChoiceDialog) {
        val selectedList = selectedUris.toList()
        val deviceMediaCount = selectedList.count { it.startsWith("content://media/") }
        AlertDialog(
            onDismissRequest = { showRemoveChoiceDialog = false },
            title = { Text("Remove ${selectedList.size} selected ${if (selectedList.size == 1) "item" else "items"}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Hide from AI Gallery keeps files safe on your phone (reversible in Recently Removed), or permanently delete $deviceMediaCount device ${if (deviceMediaCount == 1) "file" else "files"} with Android's confirmation.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            showRemoveChoiceDialog = false
                            viewModel.removeSelectedFromApp()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("photos_hide_selected_confirm")
                    ) {
                        Text("Hide from AI Gallery")
                    }
                    Button(
                        onClick = {
                            showRemoveChoiceDialog = false
                            onDeleteFromDevice?.invoke(selectedList)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("photos_delete_selected_device_confirm")
                    ) {
                        Text("Delete from device")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showRemoveChoiceDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun PendingPcSummaryBanner(
    pendingCount: Int,
    onOpenPcSync: () -> Unit,
    onDismiss: () -> Unit
) {
    val semantic = LocalGallerySemanticColors.current
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clickable(onClick = onOpenPcSync)
            .testTag("photos_pending_pc_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(semantic.warningContainer)
                ) {
                    Icon(
                        Icons.Filled.Computer,
                        contentDescription = null,
                        tint = semantic.warning,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Column {
                    Text(
                        text = "$pendingCount new ${if (pendingCount == 1) "item" else "items"} waiting for your PC",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Tap to open PC & Sync",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("photos_dismiss_pending_banner_button")
            ) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = "Dismiss waiting banner",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotoGridTile(
    item: TimelineMediaItem,
    isSelected: Boolean,
    inSelectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val context = LocalContext.current
    val semantic = LocalGallerySemanticColors.current
    val mediaItem = item.item
    val isVideo = mediaItem?.mediaType == "video"
    val isFavorite = mediaItem?.isFavorite == true
    val isPendingPc = mediaItem != null &&
        mediaItem.pcAnalysisState in setOf("pending_pc", "processing", "partial", "failed")

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .then(
                if (isSelected) {
                    Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp))
                } else Modifier
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .semantics {
                contentDescription = buildString {
                    append(if (isVideo) "Video" else "Photo")
                    append(": ")
                    append(item.copy.displayName)
                    if (isFavorite) append(", favorite")
                    if (isPendingPc) append(", waiting for PC analysis")
                }
            }
    ) {
        AsyncImage(
            model = ImageRequest.Builder(context)
                .data(Uri.parse(item.copy.mobileUri))
                .crossfade(true)
                .size(420)
                .build(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )

        if (isFavorite) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.58f))
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(13.dp)
                )
            }
        }

        // Video duration pill in bottom-right corner
        if (isVideo) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = formatDurationMs((mediaItem.durationSec * 1000.0).toLong()),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = MaterialTheme.colorScheme.surface,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // Subtle 8.dp dot ONLY when waiting for PC (never noisy labels covering every photo)
        if (isPendingPc && !inSelectionMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (mediaItem.pcAnalysisState == "failed") MaterialTheme.colorScheme.error
                        else semantic.pendingDot
                    )
            )
        }

        if (inSelectionMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyPhotosState(
    accessLevel: MediaAccessLevel,
    onRequestMediaAccess: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onRefreshLibrary: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(80.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer)
        ) {
            Icon(
                Icons.Outlined.Collections,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(38.dp)
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = when (accessLevel) {
                MediaAccessLevel.DENIED -> "Allow access to your photos & videos"
                MediaAccessLevel.LIMITED -> "Limited photo access active"
                MediaAccessLevel.FULL -> "No photos or videos found yet"
            },
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = when (accessLevel) {
                MediaAccessLevel.DENIED ->
                    "Choose \"Allow all\" to browse your entire library automatically, or \"Allow limited access\" to pick specific photos and videos. Deleted items are cleaned up automatically."
                MediaAccessLevel.LIMITED ->
                    "Choose photos and videos to show here, or switch to full library access anytime."
                MediaAccessLevel.FULL ->
                    "New photos and videos you capture or save on this device will appear here automatically."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
        if (accessLevel != MediaAccessLevel.FULL) {
            Button(
                onClick = onRequestMediaAccess,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .testTag("empty_allow_media_access_button")
            ) {
                Icon(Icons.Filled.PhotoLibrary, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (accessLevel == MediaAccessLevel.LIMITED) "Select photos or allow all"
                    else "Allow photo & video access",
                    maxLines = 2,
                    textAlign = TextAlign.Center
                )
            }
            Spacer(Modifier.height(10.dp))
            TextButton(
                onClick = onOpenAppSettings,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("empty_open_app_settings_button")
            ) {
                Text(
                    "Open system permission settings",
                    maxLines = 2,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            OutlinedButton(
                onClick = onRefreshLibrary,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .testTag("empty_refresh_library_button")
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Refresh library", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private data class GroupedGridResult(val entries: List<PhotoGridEntry>)

private fun buildDateGroupedGrid(items: List<TimelineMediaItem>): GroupedGridResult {
    if (items.isEmpty()) return GroupedGridResult(emptyList())
    val entries = mutableListOf<PhotoGridEntry>()
    val monthFmt = SimpleDateFormat("MMMM yyyy", Locale.US)
    val parseFmt = SimpleDateFormat("yyyy-MM", Locale.US)

    var currentKey: String? = null
    var headerIndex = -1
    var headerSeq = 0
    var countInGroup = 0

    items.forEachIndexed { idx, item ->
        val rawDate = item.item?.capturedAtUtc ?: item.item?.captureDateOnly ?: item.item?.updatedAt
        val key = rawDate?.take(7)?.takeIf { it.length == 7 && it[4] == '-' } ?: "unknown"
        if (key != currentKey) {
            if (headerIndex >= 0) {
                val prev = entries[headerIndex] as PhotoGridEntry.DateHeader
                entries[headerIndex] = prev.copy(count = countInGroup)
            }
            val label = if (key == "unknown") {
                "Earlier"
            } else {
                runCatching { parseFmt.parse(key)?.let { monthFmt.format(it) } }.getOrNull() ?: key
            }
            headerIndex = entries.size
            entries.add(PhotoGridEntry.DateHeader("${key}_${headerSeq++}", key, label, 0))
            currentKey = key
            countInGroup = 0
        }
        entries.add(PhotoGridEntry.MediaCell(item, idx))
        countInGroup++
    }
    if (headerIndex >= 0) {
        val last = entries[headerIndex] as PhotoGridEntry.DateHeader
        entries[headerIndex] = last.copy(count = countInGroup)
    }
    return GroupedGridResult(entries)
}

internal fun formatDurationMs(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}

internal fun formatTimestampSec(sec: Double): String {
    val total = sec.toLong().coerceAtLeast(0L)
    val hrs = total / 3600L
    val mins = (total % 3600L) / 60L
    val rem = total % 60L
    return if (hrs > 0) String.format(Locale.US, "%d:%02d:%02d", hrs, mins, rem)
    else String.format(Locale.US, "%02d:%02d", mins, rem)
}
