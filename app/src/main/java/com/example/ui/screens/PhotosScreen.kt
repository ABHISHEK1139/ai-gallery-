package com.example.ui.screens

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import com.example.R
import com.example.data.db.PersonWithCount
import com.example.data.db.TimelineMediaItem
import com.example.data.prefs.OperatingMode
import com.example.data.prefs.UserPreferences
import com.example.ui.IngestProgressState

@Composable
fun PhotosScreen(
    timeline: List<TimelineMediaItem>,
    people: List<PersonWithCount>,
    preferences: UserPreferences,
    ingestProgress: IngestProgressState,
    pickerGrantCount: Int,
    onAddPhotosClick: () -> Unit,
    onOpenPairPc: () -> Unit,
    onOpenMedia: (mediaId: Long) -> Unit,
    onQuickNamePerson: (personId: Long, name: String, relationship: String, isSelf: Boolean) -> Unit,
    onDismissFaceNudge: (personId: Long) -> Unit,
    onDismissTryCard: () -> Unit,
    onAnalyzePendingNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoImageLoader = remember(context) {
        ImageLoader.Builder(context)
            .components { add(VideoFrameDecoder.Factory()) }
            .build()
    }

    val columns = if (preferences.easyViewEnabled) 2 else 4
    val pendingCount = remember(timeline) {
        timeline.count { it.item?.indexTier == "pending_pc_sync" }
    }
    val hasIndexedItems = remember(timeline) {
        timeline.any { it.item?.indexTier in setOf("mobile_draft", "pc_hd") }
    }
    // Single gentle Lazy Face Nudge per session for an unnamed recurring person
    val nudgeCandidate = remember(people) {
        people.firstOrNull {
            !it.person.isIgnored &&
                it.person.displayName.isNullOrBlank() &&
                it.person.nudgeDismissedUntilUtc == null &&
                it.photoCount >= 2
        }
    }

    val groupedByDate = remember(timeline) {
        timeline.groupBy { entry ->
            val rawDate = entry.item?.capturedAtUtc?.take(10)
                ?: entry.item?.captureDateOnly
                ?: "Recent Memories"
            val place = entry.item?.placeName?.takeIf { it.isNotBlank() }
            if (place != null) "$rawDate · $place" else rawDate
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier
            .fillMaxSize()
            .testTag("photos_timeline_grid"),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (preferences.easyViewEnabled) 10.dp else 4.dp),
        verticalArrangement = Arrangement.spacedBy(if (preferences.easyViewEnabled) 10.dp else 4.dp)
    ) {
        // 1. Live ingestion / indexing progress bar
        if (ingestProgress.isRunning) {
            item(span = { GridItemSpan(columns) }) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = ingestProgress.statusText.ifBlank { "Organizing photos..." },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(Modifier.height(8.dp))
                        val progress = if (ingestProgress.total > 0) {
                            ingestProgress.done.toFloat() / ingestProgress.total.toFloat()
                        } else 0f
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "${ingestProgress.done} of ${ingestProgress.total} items",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
        }

        // 2. Compact library bar (only shown once photos are added; Welcome Card handles empty state)
        if (timeline.isNotEmpty()) {
            item(span = { GridItemSpan(columns) }) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${timeline.size} memories",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val subtitle = when {
                                pickerGrantCount > 4500 -> "Near 5,000 item limit"
                                pendingCount > 0 -> "$pendingCount organizing..."
                                else -> "Private & offline"
                            }
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onAddPhotosClick,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("add_photos_scope_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AddPhotoAlternate,
                                contentDescription = "Add photos and folders",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Add", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // 3. Pending action chip for Phone-Only / Hybrid if items are waiting
        if (pendingCount > 0 && preferences.operatingMode != OperatingMode.PC_ASSISTED && !ingestProgress.isRunning) {
            item(span = { GridItemSpan(columns) }) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "$pendingCount new items ready for offline analysis",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onAnalyzePendingNow,
                            modifier = Modifier.testTag("analyze_pending_now_button")
                        ) {
                            Text("Analyze Now")
                        }
                    }
                }
            }
        }

        // 4. Value-first Try-Before-Setup welcome card when library is empty or nothing indexed yet
        if (timeline.isEmpty() || (!hasIndexedItems && !preferences.dismissedTryAlbumCard)) {
            item(span = { GridItemSpan(columns) }) {
                WelcomeOnboardingCard(
                    hasItems = timeline.isNotEmpty(),
                    onAddPhotosClick = onAddPhotosClick,
                    onOpenPairPc = onOpenPairPc,
                    onDismiss = onDismissTryCard
                )
            }
        }

        // 5. Lazy Face Nudge card (at most 1 per session)
        if (nudgeCandidate != null) {
            item(span = { GridItemSpan(columns) }) {
                LazyFaceNudgeCard(
                    candidate = nudgeCandidate,
                    onQuickSave = onQuickNamePerson,
                    onSkip = { onDismissFaceNudge(nudgeCandidate.person.id) }
                )
            }
        }

        // 6. Date-grouped photo & video timeline
        groupedByDate.forEach { (sectionHeader, sectionItems) ->
            item(span = { GridItemSpan(columns) }) {
                Text(
                    text = sectionHeader,
                    style = if (preferences.easyViewEnabled) {
                        MaterialTheme.typography.titleMedium
                    } else {
                        MaterialTheme.typography.titleSmall
                    },
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp, start = 4.dp)
                )
            }
            items(sectionItems, key = { it.copy.mobileUri }) { entry ->
                TimelineThumbnailCard(
                    entry = entry,
                    easyView = preferences.easyViewEnabled,
                    imageLoader = videoImageLoader,
                    onClick = { entry.item?.id?.let(onOpenMedia) }
                )
            }
        }

        item(span = { GridItemSpan(columns) }) {
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun WelcomeOnboardingCard(
    hasItems: Boolean,
    onAddPhotosClick: () -> Unit,
    onOpenPairPc: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Column {
            Image(
                painter = painterResource(id = R.drawable.img_gallery_hero_modern_1796542804534),
                contentDescription = "Private offline photo gallery hero art",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(168.dp)
            )
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = if (hasItems) "Try smart search on your memories" else "Your private, offline family gallery",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Select whole folders like Camera or WhatsApp, and search naturally without uploading to the cloud.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(Modifier.height(14.dp))
                val fontScale = LocalDensity.current.fontScale
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val stackButtons = maxWidth < 330.dp || fontScale > 1.15f
                    if (stackButtons) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Button(
                                onClick = onAddPhotosClick,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("try_one_album_button")
                            ) {
                                Text(
                                    text = if (hasItems) "Add Folder or Photos" else "Select Folder / Photos",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenPairPc,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("welcome_pair_pc_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Computer,
                                    contentDescription = "Pair with Home PC",
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("Pair PC", maxLines = 1, softWrap = false)
                            }
                        }
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Button(
                                onClick = onAddPhotosClick,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .weight(1.25f)
                                    .testTag("try_one_album_button")
                            ) {
                                Text(
                                    text = if (hasItems) "Add Folder" else "Add Folder",
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            OutlinedButton(
                                onClick = onOpenPairPc,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("welcome_pair_pc_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Computer,
                                    contentDescription = "Pair with Home PC",
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text("Pair PC", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
                if (hasItems) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text("Not now", maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun LazyFaceNudgeCard(
    candidate: PersonWithCount,
    onQuickSave: (personId: Long, name: String, relationship: String, isSelf: Boolean) -> Unit,
    onSkip: () -> Unit
) {
    var selectedRel by remember { mutableStateOf<String?>(null) }
    var enteredName by remember { mutableStateOf("") }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("lazy_face_nudge_card")
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    if (candidate.coverUri != null) {
                        AsyncImage(
                            model = Uri.parse(candidate.coverUri),
                            contentDescription = "Face preview",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Face,
                            contentDescription = "Unnamed face",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Seen in ${candidate.photoCount} photos — Who is this?",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Text(
                        text = "One tap lets you search by name or relationship.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            val quickChips = listOf(
                "me" to "Me",
                "sister" to "Sister",
                "brother" to "Brother",
                "mom" to "Mom",
                "dad" to "Dad",
                "friend" to "Friend"
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(quickChips.size) { idx ->
                    val (key, label) = quickChips[idx]
                    AssistChip(
                        onClick = {
                            if (key == "me") {
                                onQuickSave(candidate.person.id, "Me", "me", true)
                            } else {
                                selectedRel = key
                            }
                        },
                        label = { Text(label) }
                    )
                }
                item {
                    TextButton(onClick = onSkip) {
                        Text("Skip")
                    }
                }
            }
            AnimatedVisibility(visible = selectedRel != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = enteredName,
                        onValueChange = { enteredName = it },
                        label = { Text("Name (e.g. Ananya)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val rel = selectedRel ?: "friend"
                            onQuickSave(
                                candidate.person.id,
                                enteredName.ifBlank { rel.replaceFirstChar { it.uppercase() } },
                                rel,
                                rel == "me"
                            )
                            selectedRel = null
                            enteredName = ""
                        }
                    ) {
                        Text("Save")
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineThumbnailCard(
    entry: TimelineMediaItem,
    easyView: Boolean,
    imageLoader: ImageLoader,
    onClick: () -> Unit
) {
    val item = entry.item
    val isVideo = item?.mediaType == "video"
    val isPending = item?.indexTier == "pending_pc_sync"

    Card(
        shape = RoundedCornerShape(if (easyView) 16.dp else 8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("timeline_item_${item?.id ?: entry.copy.mobileUri.hashCode()}")
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(if (easyView) 1.05f else 1f)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current)
                        .data(Uri.parse(entry.copy.mobileUri))
                        .crossfade(true)
                        .build(),
                    imageLoader = imageLoader,
                    contentDescription = entry.copy.displayName.ifBlank { "Gallery photo" },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )

                // Video duration badge
                if (isVideo) {
                    Surface(
                        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PlayArrow,
                                contentDescription = "Video",
                                tint = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = formatDurationSec(item?.durationSec ?: 0.0),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.inverseOnSurface
                            )
                        }
                    }
                }

                // Solar phase badge (Night / Day)
                val solar = item?.solarPhase
                if (solar == "night" || solar == "twilight" || solar == "golden_hour") {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                        shape = CircleShape,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                    ) {
                        Icon(
                            imageVector = if (solar == "night" || solar == "twilight") {
                                Icons.Filled.NightsStay
                            } else {
                                Icons.Filled.WbSunny
                            },
                            contentDescription = if (solar == "night") "Night photo" else "Golden hour photo",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(4.dp)
                                .size(14.dp)
                        )
                    }
                }

                // Clear pending smart search badge in PC-Assisted mode
                if (isPending) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.92f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Schedule,
                                contentDescription = "Pending smart search",
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(12.dp)
                            )
                            if (easyView) {
                                Spacer(Modifier.width(3.dp))
                                Text(
                                    text = "Pending",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                        }
                    }
                }
            }

            if (easyView) {
                Column(modifier = Modifier.padding(10.dp)) {
                    val captionOrNote = entry.noteBody?.takeIf { it.isNotBlank() }
                        ?: item?.placeName?.takeIf { it.isNotBlank() }
                        ?: item?.visualLabels?.split(",")?.firstOrNull()?.trim()?.takeIf { it.isNotBlank() }
                        ?: entry.copy.album
                    Text(
                        text = captionOrNote,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val dateLabel = item?.capturedAtUtc?.take(10) ?: item?.captureDateOnly ?: "Saved photo"
                    Text(
                        text = dateLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

fun formatDurationSec(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val mins = total / 60
    val secs = total % 60
    return "%d:%02d".format(mins, secs)
}
