package com.example.ui.screens

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.ClosedCaptionDisabled
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.example.R
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoSegmentEntity
import com.example.media.ClipExportResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaViewerScreen(
    entry: TimelineMediaItem?,
    initialTimestampSec: Double?,
    segments: List<VideoSegmentEntity>,
    faces: List<FaceEntity>,
    allPeople: List<PersonWithCount>,
    memoryNote: MemoryNoteEntity?,
    processingStatuses: List<ProcessingStatusEntity>,
    similarOriginal: MediaItemEntity?,
    captionsDefaultOn: Boolean,
    onBack: () -> Unit,
    onSaveNote: (fileHash: String, body: String) -> Unit,
    onClearNote: (fileHash: String) -> Unit,
    onAddUtterance: (mediaId: Long, startSec: Double, endSec: Double, text: String) -> Unit,
    onReassignFace: (faceId: Long, newPersonId: Long?) -> Unit,
    onCreateAndAssignPerson: (mediaId: Long, faceId: Long?, name: String, relationship: String?, isSelf: Boolean, aliases: List<String>) -> Unit,
    onRemoveFromGallery: (mobileUri: String) -> Unit,
    onMarkSystemTrashed: (mobileUri: String) -> Unit,
    onExportVideoMoment: suspend (Uri, Long, Long) -> ClipExportResult,
    onLaunchShareIntent: (Uri, String) -> Unit,
    siblingMediaIds: List<Long> = emptyList(),
    onNavigateToMedia: (Long) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    if (entry == null || entry.item == null) {
        Box(
            modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("This item is no longer available.")
                Spacer(Modifier.height(12.dp))
                Button(onClick = onBack) { Text("Go Back") }
            }
        }
        return
    }

    val item = entry.item
    val copy = entry.copy
    val isVideo = item.mediaType == "video"
    val peopleById = remember(allPeople) { allPeople.associateBy { it.person.id } }
    val utterances = remember(segments) {
        segments.filter { it.segmentType == "utterance" && !it.transcript.isNullOrBlank() }
    }

    var showFaceOverlay by remember { mutableStateOf(false) }
    var showNoteSheet by remember { mutableStateOf(false) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showShareMomentSheet by remember { mutableStateOf(false) }
    var showAddCaptionDialog by remember { mutableStateOf(false) }
    var showConfirmRemoveDialog by remember { mutableStateOf(false) }
    var trashErrorMessage by remember { mutableStateOf<String?>(null) }
    var editingFace by remember { mutableStateOf<FaceEntity?>(null) }
    var creatingNewPersonForFace by remember { mutableStateOf<FaceEntity?>(null) }
    var showCreateTagWithoutFace by remember { mutableStateOf(false) }
    var captionsEnabled by remember(captionsDefaultOn) { mutableStateOf(captionsDefaultOn) }
    var showNoCaptionsHint by remember(item.id) { mutableStateOf(false) }
    var currentVideoPosMs by remember(item.id) { mutableLongStateOf(((initialTimestampSec ?: 0.0) * 1000.0).toLong()) }
    var photoScale by remember(item.id) { mutableFloatStateOf(1f) }
    var photoOffset by remember(item.id) { mutableStateOf(Offset.Zero) }

    val currentIndex = remember(siblingMediaIds, item.id) { siblingMediaIds.indexOf(item.id) }
    val prevMediaId = remember(siblingMediaIds, currentIndex) {
        if (currentIndex > 0) siblingMediaIds[currentIndex - 1] else null
    }
    val nextMediaId = remember(siblingMediaIds, currentIndex) {
        if (currentIndex in 0 until siblingMediaIds.lastIndex) siblingMediaIds[currentIndex + 1] else null
    }

    LaunchedEffect(showNoCaptionsHint) {
        if (showNoCaptionsHint) {
            delay(2600)
            showNoCaptionsHint = false
        }
    }

    // System Trash launcher (API 30+ MediaStore-backed copies ONLY)
    val trashLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            onMarkSystemTrashed(copy.mobileUri)
            onBack()
        }
    }

    // Media3 ExoPlayer for videos with exact millisecond seek (no surprise autoplay unless jumping to a search moment)
    val exoPlayer = remember(copy.mobileUri, isVideo) {
        if (!isVideo) null else ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.parse(copy.mobileUri)))
            prepare()
            if (initialTimestampSec != null && initialTimestampSec > 0.0) {
                seekTo((initialTimestampSec * 1000.0).toLong())
            }
            playWhenReady = initialTimestampSec != null && initialTimestampSec > 0.0
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(exoPlayer, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                exoPlayer?.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer?.release() }
    }

    // Sync live subtitle overlay position without spinning tightly when paused
    LaunchedEffect(exoPlayer) {
        if (exoPlayer == null) return@LaunchedEffect
        while (true) {
            if (exoPlayer.isPlaying) {
                currentVideoPosMs = exoPlayer.currentPosition
                delay(200)
            } else {
                val pos = exoPlayer.currentPosition
                if (pos != currentVideoPosMs) currentVideoPosMs = pos
                delay(650)
            }
        }
    }

    // Explicit Captions availability state
    val captionsAvailabilityLabel = when {
        utterances.isNotEmpty() -> "Captions Ready"
        item.transcriptStatus == "pending" -> "Captions Pending (waiting for PC/speech sync)"
        item.transcriptStatus == "silent" -> "No Speech Detected"
        else -> "Captions Unavailable (no speech transcript yet)"
    }

    val activeSubtitleText = remember(currentVideoPosMs, utterances, captionsEnabled) {
        if (!captionsEnabled || utterances.isEmpty()) null
        else {
            val sec = currentVideoPosMs / 1000.0
            utterances.firstOrNull { sec >= it.startSec - 0.3 && sec <= it.endSec + 0.5 }?.transcript
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        // Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("viewer_back_button")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
            }
            Column(modifier = Modifier.weight(1f)) {
                val dateTitle = item.capturedAtUtc?.take(10) ?: item.captureDateOnly ?: copy.album
                val posSuffix = if (currentIndex >= 0 && siblingMediaIds.size > 1) {
                    "${currentIndex + 1} / ${siblingMediaIds.size}"
                } else null
                val subtitle = listOfNotNull(
                    item.placeName?.takeIf { it.isNotBlank() },
                    posSuffix
                ).joinToString(" · ")
                Text(
                    text = dateTitle,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (isVideo) {
                IconButton(
                    onClick = {
                        if (utterances.isEmpty()) {
                            showNoCaptionsHint = true
                        } else {
                            captionsEnabled = !captionsEnabled
                        }
                    },
                    modifier = Modifier.testTag("viewer_captions_toggle")
                ) {
                    Icon(
                        imageVector = if (captionsEnabled && utterances.isNotEmpty()) {
                            Icons.Filled.ClosedCaption
                        } else {
                            Icons.Filled.ClosedCaptionDisabled
                        },
                        contentDescription = stringResource(R.string.cd_captions_toggle),
                        tint = if (captionsEnabled && utterances.isNotEmpty()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
            Box {
                IconButton(
                    onClick = { showMoreMenu = true },
                    modifier = Modifier.testTag("viewer_more_button")
                ) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.cd_more_options))
                }
                DropdownMenu(expanded = showMoreMenu, onDismissRequest = { showMoreMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Match Evidence & Info") },
                        leadingIcon = { Icon(Icons.Filled.Info, null) },
                        onClick = {
                            showMoreMenu = false
                            showInfoSheet = true
                        }
                    )
                    if (isVideo) {
                        DropdownMenuItem(
                            text = { Text("Add Spoken Caption at ${formatDurationSec(currentVideoPosMs / 1000.0)}") },
                            leadingIcon = { Icon(Icons.Filled.RecordVoiceOver, null) },
                            onClick = {
                                showMoreMenu = false
                                showAddCaptionDialog = true
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Remove from AI Gallery") },
                        leadingIcon = { Icon(Icons.Filled.DeleteOutline, null) },
                        onClick = {
                            showMoreMenu = false
                            showConfirmRemoveDialog = true
                        }
                    )
                    // System Trash ONLY shown for MediaStore-backed copies on API 30+ where OS honors retention
                    if (copy.sourceKind == "mediastore" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        DropdownMenuItem(
                            text = { Text("Move device file to Trash") },
                            leadingIcon = { Icon(Icons.Filled.DeleteOutline, null) },
                            onClick = {
                                showMoreMenu = false
                                try {
                                    val pi = MediaStore.createTrashRequest(
                                        context.contentResolver,
                                        listOf(Uri.parse(copy.mobileUri)),
                                        true
                                    )
                                    trashLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                                } catch (e: Exception) {
                                    trashErrorMessage = e.localizedMessage
                                        ?: "Android could not open the system Trash prompt for this file. Your file was not modified."
                                }
                            }
                        )
                    }
                }
            }
        }

        // Main Media Canvas (Photo + Face Overlay OR Media3 Video + Live Subtitles)
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            val boxW = maxWidth
            val boxH = maxHeight

            if (isVideo && exoPlayer != null) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            player = exoPlayer
                            useController = true
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // Live Captions Overlay (never obstructs video with a permanent "unavailable" banner on open!)
                if (captionsEnabled && !activeSubtitleText.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.80f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 16.dp, vertical = 68.dp)
                            .testTag("live_subtitle_overlay")
                    ) {
                        Text(
                            text = activeSubtitleText,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                } else if (showNoCaptionsHint) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 10.dp)
                            .testTag("captions_status_badge")
                    ) {
                        Text(
                            text = captionsAvailabilityLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            } else {
                // Pinch-to-zoom + pan + double-tap zoom + swipe prev/next when unzoomed
                val currentPhotoScale by rememberUpdatedState(photoScale)
                val gestureModifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .pointerInput(item.id) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (photoScale > 1.1f) {
                                    photoScale = 1f
                                    photoOffset = Offset.Zero
                                } else {
                                    photoScale = 2.4f
                                }
                            }
                        )
                    }
                    .pointerInput(item.id, prevMediaId, nextMediaId) {
                        var totalDragX = 0f
                        var swipeEligible = false
                        detectHorizontalDragGestures(
                            onDragStart = {
                                swipeEligible = currentPhotoScale <= 1.05f
                                totalDragX = 0f
                            },
                            onHorizontalDrag = { _, dragAmount ->
                                if (swipeEligible && currentPhotoScale <= 1.05f) {
                                    totalDragX += dragAmount
                                } else {
                                    swipeEligible = false
                                }
                            },
                            onDragEnd = {
                                if (swipeEligible && currentPhotoScale <= 1.05f) {
                                    if (totalDragX > 120f && prevMediaId != null) {
                                        onNavigateToMedia(prevMediaId)
                                    } else if (totalDragX < -120f && nextMediaId != null) {
                                        onNavigateToMedia(nextMediaId)
                                    }
                                }
                                totalDragX = 0f
                                swipeEligible = false
                            }
                        )
                    }
                    .pointerInput(item.id) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val newScale = (photoScale * zoom).coerceIn(1f, 4f)
                            photoScale = newScale
                            if (newScale <= 1.02f) {
                                photoOffset = Offset.Zero
                            } else {
                                val maxX = (size.width * (newScale - 1f)) / 2f
                                val maxY = (size.height * (newScale - 1f)) / 2f
                                photoOffset = Offset(
                                    x = (photoOffset.x + pan.x).coerceIn(-maxX, maxX),
                                    y = (photoOffset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                        }
                    }

                Box(modifier = gestureModifier) {
                    AsyncImage(
                        model = Uri.parse(copy.mobileUri),
                        contentDescription = copy.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = photoScale,
                                scaleY = photoScale,
                                translationX = photoOffset.x,
                                translationY = photoOffset.y
                            )
                    )

                    if (showFaceOverlay && photoScale <= 1.05f) {
                        // Project normalized image coordinates onto actual ContentScale.Fit rect
                        val imgRatio = if (item.width > 0 && item.height > 0) {
                            item.width.toFloat() / item.height.toFloat()
                        } else {
                            (boxW.value / boxH.value).coerceAtLeast(0.1f)
                        }
                        val boxRatio = (boxW.value / boxH.value).coerceAtLeast(0.1f)
                        val fittedW = if (imgRatio > boxRatio) boxW else boxH * imgRatio
                        val fittedH = if (imgRatio > boxRatio) boxW / imgRatio else boxH
                        val fitOffsetX = (boxW - fittedW) / 2f
                        val fitOffsetY = (boxH - fittedH) / 2f

                        faces.forEach { face ->
                            val bbox = GalleryRepository.parseBbox(face.bboxNormJson)
                            if (bbox != null) {
                                val leftDp = fitOffsetX + fittedW * bbox[0]
                                val topDp = fitOffsetY + fittedH * bbox[1]
                                val widthDp = (fittedW * (bbox[2] - bbox[0])).coerceAtLeast(48.dp)
                                val heightDp = (fittedH * (bbox[3] - bbox[1])).coerceAtLeast(48.dp)
                                val label = face.personId?.let { peopleById[it]?.person?.displayName } ?: "Tap to name"
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .offset(x = leftDp, y = topDp)
                                        .size(width = widthDp, height = heightDp)
                                        .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp))
                                        .clickable { editingFace = face }
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        shape = RoundedCornerShape(6.dp),
                                        modifier = Modifier.align(Alignment.BottomCenter)
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Accessible prev/next arrows for easy browsing without relying only on swipe
                    if (photoScale <= 1.05f && prevMediaId != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.38f),
                            shape = CircleShape,
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .padding(start = 8.dp)
                        ) {
                            IconButton(
                                onClick = { onNavigateToMedia(prevMediaId) },
                                modifier = Modifier.testTag("viewer_prev_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                    contentDescription = "Previous photo",
                                    tint = MaterialTheme.colorScheme.inverseOnSurface
                                )
                            }
                        }
                    }
                    if (photoScale <= 1.05f && nextMediaId != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.38f),
                            shape = CircleShape,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 8.dp)
                        ) {
                            IconButton(
                                onClick = { onNavigateToMedia(nextMediaId) },
                                modifier = Modifier.testTag("viewer_next_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = "Next photo",
                                    tint = MaterialTheme.colorScheme.inverseOnSurface
                                )
                            }
                        }
                    }
                }
            }
        }

        // Video Timeline Jump Markers (Separate Heard vs Seen evidence)
        if (isVideo && (utterances.isNotEmpty() || faces.isNotEmpty())) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                items(utterances, key = { it.id }) { seg ->
                    AssistChip(
                        onClick = { exoPlayer?.seekTo((seg.startSec * 1000.0).toLong()) },
                        leadingIcon = { Icon(Icons.Filled.RecordVoiceOver, null, Modifier.size(16.dp)) },
                        label = { Text("Heard \"${seg.transcript?.take(22)}\" · ${formatDurationSec(seg.startSec)}") }
                    )
                }
                items(faces.filter { it.personId != null }, key = { it.id }) { face ->
                    val name = peopleById[face.personId]?.person?.displayName ?: "Person"
                    val segTime = face.segmentId?.let { sid -> segments.firstOrNull { it.id == sid }?.startSec }
                    AssistChip(
                        onClick = { segTime?.let { exoPlayer?.seekTo((it * 1000.0).toLong()) } },
                        leadingIcon = { Icon(Icons.Filled.Person, null, Modifier.size(16.dp)) },
                        label = {
                            Text(
                                if (segTime != null) "$name seen · ${formatDurationSec(segTime)}"
                                else "$name seen"
                            )
                        }
                    )
                }
            }
        }

        // Edit-Copy Tag Banner (if photo_phash matches an earlier tagged original)
        if (similarOriginal != null) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Looks like an edit of an earlier tagged photo",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            if (faces.isNotEmpty()) {
                                showFaceOverlay = true
                            } else {
                                onNavigateToMedia(similarOriginal.id)
                            }
                        }
                    ) {
                        Text(if (faces.isNotEmpty()) "Review Tags" else "View Original")
                    }
                }
            }
        }

        // Memory Note inline preview if authored
        if (!memoryNote?.body.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showNoteSheet = true }
            ) {
                Text(
                    text = "Memory Note: ${memoryNote?.body}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        // Bottom Action Strip (explicit labeled buttons — zero hidden gestures for seniors!)
        Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ViewerActionButton(
                    icon = Icons.Filled.EditNote,
                    label = "Note",
                    contentDesc = stringResource(R.string.cd_memory_note),
                    testTag = "viewer_note_button",
                    onClick = { showNoteSheet = true }
                )
                ViewerActionButton(
                    icon = Icons.Filled.Person,
                    label = if (faces.isNotEmpty()) "People (${faces.size})" else "Tag Person",
                    contentDesc = stringResource(R.string.cd_people_tags),
                    testTag = "viewer_people_button",
                    onClick = {
                        if (faces.isNotEmpty()) showFaceOverlay = !showFaceOverlay
                        else showCreateTagWithoutFace = true
                    }
                )
                ViewerActionButton(
                    icon = Icons.Filled.Share,
                    label = "Share",
                    contentDesc = stringResource(R.string.cd_share),
                    testTag = "viewer_share_button",
                    onClick = {
                        if (isVideo) {
                            exoPlayer?.pause()
                            showShareMomentSheet = true
                        } else {
                            onLaunchShareIntent(Uri.parse(copy.mobileUri), "image/*")
                        }
                    }
                )
                ViewerActionButton(
                    icon = Icons.Filled.Info,
                    label = "Info",
                    contentDesc = stringResource(R.string.cd_media_info),
                    testTag = "viewer_info_button",
                    onClick = { showInfoSheet = true }
                )
            }
        }
    }

    // --- Memory Note Bottom Sheet (with confirmed Clear Note) ---
    if (showNoteSheet) {
        var draftNote by remember(memoryNote) { mutableStateOf(memoryNote?.body.orEmpty()) }
        var confirmClear by remember { mutableStateOf(false) }

        ModalBottomSheet(onDismissRequest = { showNoteSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Personal Memory Note", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "Add context only you know (e.g., \"Gifted Gita to Ananya\"). Searchable offline right away.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = draftNote,
                    onValueChange = { draftNote = it },
                    label = { Text("Story behind this moment") },
                    minLines = 3,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("memory_note_input")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (!memoryNote?.body.isNullOrBlank()) {
                        TextButton(onClick = { confirmClear = true }) {
                            Text("Clear Note")
                        }
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { showNoteSheet = false }) { Text("Cancel") }
                        Button(
                            onClick = {
                                onSaveNote(item.fileHash, draftNote)
                                showNoteSheet = false
                            },
                            modifier = Modifier.testTag("save_memory_note_button")
                        ) {
                            Text("Save")
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }

        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("Delete the note you wrote?") },
                text = { Text("This clears the note and prevents older sync batches or backups from restoring it automatically.") },
                confirmButton = {
                    Button(onClick = {
                        onClearNote(item.fileHash)
                        confirmClear = false
                        showNoteSheet = false
                    }) { Text("Clear Note") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmClear = false }) { Text("Keep") }
                }
            )
        }
    }

    // --- Face Reassignment Sheet ---
    editingFace?.let { face ->
        ModalBottomSheet(onDismissRequest = { editingFace = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val currName = face.personId?.let { peopleById[it]?.person?.displayName } ?: "Unnamed person"
                Text("Face Tag: $currName", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "Manual changes stay locked even after future PC upgrades.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FilledTonalButton(
                    onClick = {
                        creatingNewPersonForFace = face
                        editingFace = null
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.PersonAdd, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Create New Person")
                }
                if (allPeople.isNotEmpty()) {
                    Text("Or assign to someone you already named:", style = MaterialTheme.typography.labelLarge)
                    LazyColumn(modifier = Modifier.height(180.dp)) {
                        items(allPeople.filter { !it.person.isIgnored }, key = { it.person.id }) { pwc ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onReassignFace(face.id, pwc.person.id)
                                        editingFace = null
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = pwc.person.displayName ?: "Unnamed (${pwc.photoCount})",
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f)
                                )
                                pwc.person.relationship?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                TextButton(
                    onClick = {
                        onReassignFace(face.id, null)
                        editingFace = null
                    },
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text("Remove tag from this face")
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (creatingNewPersonForFace != null || showCreateTagWithoutFace) {
        ModalBottomSheet(onDismissRequest = {
            creatingNewPersonForFace = null
            showCreateTagWithoutFace = false
        }) {
            PersonEditorSheetContent(
                initialName = "",
                initialRelationship = null,
                initialIsSelf = false,
                initialAliases = emptyList(),
                onSave = { name, rel, isSelf, aliases ->
                    onCreateAndAssignPerson(item.id, creatingNewPersonForFace?.id, name, rel, isSelf, aliases)
                    creatingNewPersonForFace = null
                    showCreateTagWithoutFace = false
                },
                onCancel = {
                    creatingNewPersonForFace = null
                    showCreateTagWithoutFace = false
                }
            )
        }
    }

    // --- Info & Match Evidence Sheet ---
    if (showInfoSheet) {
        ModalBottomSheet(onDismissRequest = { showInfoSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Details & Match Evidence", style = MaterialTheme.typography.titleLarge)
                Text("File: ${copy.displayName}", style = MaterialTheme.typography.bodyMedium)
                Text("Album: ${copy.album}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Capture date source: ${item.captureTimeSource.replace('_', ' ')}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (item.visualLabels.isNotBlank()) {
                    Text("Visual labels: ${item.visualLabels}", style = MaterialTheme.typography.bodyMedium)
                }
                if (!item.caption.isNullOrBlank()) {
                    Text("Scene description: ${item.caption}", style = MaterialTheme.typography.bodyMedium)
                }
                val formattedLighting = when (item.solarPhase) {
                    "unknown" -> "Not measured"
                    else -> item.solarPhase.replace('_', ' ').replaceFirstChar { it.uppercase() }
                }
                Text(
                    text = "Lighting: $formattedLighting",
                    style = MaterialTheme.typography.bodySmall
                )
                if (item.moodTags.isNotBlank()) {
                    Text(
                        text = "Mood & Expression: ${item.moodTags}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (item.ocrText.isNotBlank()) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Text Found in Photo", style = MaterialTheme.typography.labelLarge)
                        TextButton(
                            onClick = {
                                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as? android.content.ClipboardManager
                                clipboard?.setPrimaryClip(
                                    android.content.ClipData.newPlainText("Photo Text", item.ocrText)
                                )
                            }
                        ) {
                            Text("Copy")
                        }
                    }
                    Text(
                        text = item.ocrText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isVideo) {
                    Text("Captions: $captionsAvailabilityLabel", style = MaterialTheme.typography.bodySmall)
                }
                if (processingStatuses.isNotEmpty()) {
                    HorizontalDivider()
                    Text("Analysis Status", style = MaterialTheme.typography.labelLarge)
                    processingStatuses.forEach { st ->
                        Text(
                            text = "• ${st.stage}: ${st.state}${st.reason?.let { " ($it)" }.orEmpty()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (showConfirmRemoveDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmRemoveDialog = false },
            title = { Text("Remove from AI Gallery?") },
            text = {
                Text("This hides the item from AI Gallery without deleting your original file. You can restore it anytime from Removed & Trash.")
            },
            confirmButton = {
                Button(onClick = {
                    showConfirmRemoveDialog = false
                    onRemoveFromGallery(copy.mobileUri)
                    onBack()
                }) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmRemoveDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    trashErrorMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { trashErrorMessage = null },
            title = { Text("System Trash Unavailable") },
            text = { Text(msg) },
            confirmButton = {
                Button(onClick = { trashErrorMessage = null }) {
                    Text("OK")
                }
            }
        )
    }

    // --- Add Spoken Caption Dialog (for offline video quote annotation) ---
    if (showAddCaptionDialog) {
        var captionText by remember { mutableStateOf("") }
        val startSec = (currentVideoPosMs / 1000.0).coerceAtLeast(0.0)
        AlertDialog(
            onDismissRequest = { showAddCaptionDialog = false },
            title = { Text("Add Spoken Quote at ${formatDurationSec(startSec)}") },
            text = {
                OutlinedTextField(
                    value = captionText,
                    onValueChange = { captionText = it },
                    label = { Text("What was said? (e.g. lovely days)") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = captionText.isNotBlank(),
                    onClick = {
                        onAddUtterance(item.id, startSec, startSec + 4.0, captionText)
                        showAddCaptionDialog = false
                    }
                ) { Text("Save Caption") }
            },
            dismissButton = {
                TextButton(onClick = { showAddCaptionDialog = false }) { Text("Cancel") }
            }
        )
    }

    // --- Safe Video Share Moment Sheet (Export -> Preview Actual Exported File -> Share Verified Clip) ---
    if (showShareMomentSheet && isVideo) {
        val totalSec = item.durationSec.toFloat().coerceAtLeast(2f)
        val anchorSec = (initialTimestampSec?.toFloat() ?: (currentVideoPosMs / 1000f)).coerceIn(0f, totalSec)
        val defaultStart = (anchorSec - 4f).coerceAtLeast(0f)
        val defaultEnd = (anchorSec + 6f).coerceAtMost(totalSec).coerceAtLeast((defaultStart + 1f).coerceAtMost(totalSec))

        var trimRange by remember { mutableStateOf(defaultStart..defaultEnd) }
        var isExporting by remember { mutableStateOf(false) }
        var exportedClip by remember { mutableStateOf<ClipExportResult.Success?>(null) }
        var exportError by remember { mutableStateOf<String?>(null) }

        val previewPlayer = remember(exportedClip?.exportedFile?.absolutePath) {
            exportedClip?.let { clip ->
                ExoPlayer.Builder(context).build().apply {
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(clip.exportedFile)))
                    prepare()
                    playWhenReady = false
                }
            }
        }
        DisposableEffect(previewPlayer) {
            onDispose { previewPlayer?.release() }
        }

        ModalBottomSheet(onDismissRequest = { showShareMomentSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Share Video Safely", style = MaterialTheme.typography.titleLarge)

                // Option 1: Frame-Accurate Moment Clip (Export -> Preview Actual Export -> Share)
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.ContentCut, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                            Spacer(Modifier.width(8.dp))
                            val clipLen = (trimRange.endInclusive - trimRange.start).toInt().coerceAtLeast(1)
                            Text(
                                text = "Share this moment (${formatDurationSec(trimRange.start.toDouble())} – ${formatDurationSec(trimRange.endInclusive.toDouble())} · ${clipLen}s)",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                        RangeSlider(
                            value = trimRange,
                            onValueChange = {
                                trimRange = it
                                exportedClip = null // Require re-export so preview ALWAYS matches exact shared file!
                                exportError = null
                            },
                            valueRange = 0f..totalSec
                        )

                        if (previewPlayer != null && exportedClip != null) {
                            Text(
                                text = "Previewing the exact exported clip (${formatDurationSec(exportedClip!!.durationMs / 1000.0)}) — verify audio & edges before sending:",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            AndroidView(
                                factory = { ctx ->
                                    PlayerView(ctx).apply {
                                        player = previewPlayer
                                        useController = true
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp)
                            )
                            Button(
                                onClick = {
                                    onLaunchShareIntent(exportedClip!!.contentUri, "video/mp4")
                                    showShareMomentSheet = false
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("share_verified_clip_button")
                            ) {
                                Text("Share Verified Clip")
                            }
                        } else {
                            if (exportError != null) {
                                Text(
                                    text = exportError!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            Button(
                                enabled = !isExporting,
                                onClick = {
                                    isExporting = true
                                    exportError = null
                                    scope.launch {
                                        val res = onExportVideoMoment(
                                            Uri.parse(copy.mobileUri),
                                            (trimRange.start * 1000L).toLong(),
                                            (trimRange.endInclusive * 1000L).toLong()
                                        )
                                        isExporting = false
                                        when (res) {
                                            is ClipExportResult.Success -> exportedClip = res
                                            is ClipExportResult.Failure -> exportError = res.message
                                        }
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("prepare_clip_button")
                            ) {
                                if (isExporting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Exporting exact frame clip...")
                                } else {
                                    Text("Prepare & Preview Exact Clip")
                                }
                            }
                        }
                    }
                }

                // Option 2: Share Full Video (Explicit duration & file-size warning!)
                val sizeMb = (copy.sizeBytes / (1024.0 * 1024.0))
                val sizeText = if (sizeMb >= 0.5) " (${"%.1f".format(sizeMb)} MB)" else ""
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Share full video · ${formatDurationSec(item.durationSec)}$sizeText",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "Sends the entire unedited recording.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                onLaunchShareIntent(Uri.parse(copy.mobileUri), "video/*")
                                showShareMomentSheet = false
                            },
                            modifier = Modifier.testTag("share_full_video_button")
                        ) {
                            Text("Share Full")
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun ViewerActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    contentDesc: String,
    testTag: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag(testTag)
    ) {
        Icon(icon, contentDescription = contentDesc)
        Spacer(Modifier.height(2.dp))
        Text(text = label, style = MaterialTheme.typography.labelMedium)
    }
}
