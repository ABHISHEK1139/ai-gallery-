package com.example.ui.screens

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoMomentEntity
import com.example.ui.GalleryViewModel
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

internal data class FittedImageRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

internal fun computeFittedImageRect(
    containerW: Float,
    containerH: Float,
    imageW: Int,
    imageH: Int
): FittedImageRect {
    if (containerW <= 0f || containerH <= 0f) return FittedImageRect(0f, 0f, 0f, 0f)
    if (imageW <= 0 || imageH <= 0) return FittedImageRect(0f, 0f, containerW, containerH)
    val imageAspect = imageW.toFloat() / imageH.toFloat()
    val containerAspect = containerW / containerH
    return if (imageAspect > containerAspect) {
        val fittedH = containerW / imageAspect
        FittedImageRect(0f, (containerH - fittedH) / 2f, containerW, fittedH)
    } else {
        val fittedW = containerH * imageAspect
        FittedImageRect((containerW - fittedW) / 2f, 0f, fittedW, containerH)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MediaViewerScreen(
    items: List<TimelineMediaItem>,
    initialIndex: Int,
    initialTimestampSec: Double?,
    viewModel: GalleryViewModel,
    onBack: () -> Unit,
    onShare: (String) -> Unit,
    onOpenPerson: (Long) -> Unit,
    onOpenPcSync: () -> Unit,
    onDeleteFromDevice: ((String) -> Unit)? = null
) {
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val safeInitial = initialIndex.coerceIn(0, items.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { items.size })
    val currentPageSafe = pagerState.currentPage.coerceIn(0, items.lastIndex)
    val current = items[currentPageSafe]
    val mediaItem = current.item
    val mediaId = mediaItem?.id ?: -1L
    val isVideo = mediaItem?.mediaType == "video"

    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val people by viewModel.confirmedPeople.collectAsStateWithLifecycle()
    val peopleById = remember(people) { people.associateBy { it.person.id } }
    val faces by remember(mediaId) { viewModel.observeFacesForMedia(mediaId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val visibleFaces = remember(faces) { faces.filter { it.reviewState != "rejected" } }
    val moments by remember(mediaId) { viewModel.observeMomentsForMedia(mediaId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val note by remember(mediaItem?.fileHash) {
        viewModel.observeMemoryNote(mediaItem?.fileHash.orEmpty())
    }.collectAsStateWithLifecycle(initialValue = null)
    val isFavoriteLive by remember(mediaId) {
        viewModel.observeIsFavorite(mediaId)
    }.collectAsStateWithLifecycle(initialValue = mediaItem?.isFavorite ?: false)
    val isFavorite = isFavoriteLive ?: (mediaItem?.isFavorite ?: false)

    var chromeVisible by remember { mutableStateOf(true) }
    var showFaceBoxes by remember { mutableStateOf(false) }
    var showDetailsSheet by remember { mutableStateOf(false) }
    var showMomentsSheet by remember { mutableStateOf(false) }
    var showRemoveChoiceDialog by remember { mutableStateOf(false) }
    var captionsEnabled by remember(prefs.captionsEnabledDefault) { mutableStateOf(prefs.captionsEnabledDefault) }
    var initialSeekConsumed by remember(safeInitial, initialTimestampSec) { mutableStateOf(false) }
    var seekRequestSec by remember(currentPageSafe) {
        mutableStateOf(
            if (currentPageSafe == safeInitial && !initialSeekConsumed) initialTimestampSec else null
        )
    }
    var currentVideoPosMs by remember(currentPageSafe) { mutableLongStateOf(0L) }
    var reassigningFace by remember { mutableStateOf<FaceEntity?>(null) }
    var showAddCaptionDialog by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            val pageItem = items.getOrNull(page) ?: return@HorizontalPager
            val pageIsVideo = pageItem.item?.mediaType == "video"
            if (pageIsVideo) {
                VideoViewerPage(
                    mobileUri = pageItem.copy.mobileUri,
                    isActivePage = page == currentPageSafe,
                    chromeVisible = chromeVisible,
                    seekRequestSec = if (page == currentPageSafe) seekRequestSec else null,
                    onSeekConsumed = {
                        seekRequestSec = null
                        if (page == safeInitial) initialSeekConsumed = true
                    },
                    onPositionChanged = { pos -> if (page == currentPageSafe) currentVideoPosMs = pos },
                    moments = if (page == currentPageSafe) moments else emptyList(),
                    showCaptions = captionsEnabled,
                    onToggleChrome = { chromeVisible = !chromeVisible }
                )
            } else {
                ZoomablePhotoPage(
                    mobileUri = pageItem.copy.mobileUri,
                    isActivePage = page == currentPageSafe,
                    contentDescription = pageItem.copy.displayName,
                    faces = if (page == currentPageSafe) visibleFaces else emptyList(),
                    peopleById = peopleById,
                    showFaceBoxes = page == currentPageSafe && showFaceBoxes,
                    mediaWidth = pageItem.item?.width ?: 0,
                    mediaHeight = pageItem.item?.height ?: 0,
                    onFaceBoxTap = { face -> reassigningFace = face },
                    onTap = { chromeVisible = !chromeVisible }
                )
            }
        }

        // Restrained top bar
        if (chromeVisible) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.56f))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("viewer_back_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(
                        text = mediaItem?.captureDateOnly ?: current.copy.album,
                        style = MaterialTheme.typography.titleSmall,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    mediaItem?.placeName?.takeIf { it.isNotBlank() }?.let { place ->
                        Text(
                            text = place,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.8f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (mediaId > 0L) {
                    IconButton(
                        onClick = { viewModel.toggleFavorite(mediaId) },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("viewer_favorite_button")
                    ) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
                            contentDescription = if (isFavorite) "Remove from Favorites" else "Add to Favorites",
                            tint = if (isFavorite) MaterialTheme.colorScheme.error else Color.White
                        )
                    }
                }
                if (!isVideo && visibleFaces.isNotEmpty()) {
                    IconButton(
                        onClick = { showFaceBoxes = !showFaceBoxes },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("viewer_face_boxes_toggle")
                    ) {
                        Icon(
                            Icons.Filled.Face,
                            contentDescription = if (showFaceBoxes) "Hide face boxes" else "Show face boxes",
                            tint = if (showFaceBoxes) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.8f)
                        )
                    }
                }
                if (isVideo) {
                    IconButton(
                        onClick = { captionsEnabled = !captionsEnabled },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("viewer_captions_toggle")
                    ) {
                        Icon(
                            Icons.Filled.ClosedCaption,
                            contentDescription = if (captionsEnabled) "Hide captions" else "Show captions",
                            tint = if (captionsEnabled) MaterialTheme.colorScheme.primary else Color.White.copy(alpha = 0.7f)
                        )
                    }
                }
            }

            // Restrained bottom action bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.58f))
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ViewerBottomAction(
                    icon = Icons.Filled.Share,
                    label = "Share",
                    testTag = "viewer_share_button",
                    onClick = { onShare(current.copy.mobileUri) }
                )
                ViewerBottomAction(
                    icon = Icons.Filled.Info,
                    label = "Details",
                    testTag = "viewer_details_button",
                    onClick = { showDetailsSheet = true }
                )
                if (isVideo) {
                    ViewerBottomAction(
                        icon = Icons.Filled.Timeline,
                        label = "Moments",
                        testTag = "viewer_moments_button",
                        onClick = { showMomentsSheet = true }
                    )
                }
                ViewerBottomAction(
                    icon = Icons.Filled.DeleteOutline,
                    label = "Remove",
                    testTag = "viewer_remove_button",
                    onClick = { showRemoveChoiceDialog = true }
                )
            }
        }
    }

    if (showRemoveChoiceDialog) {
        val canDeleteFromDevice = onDeleteFromDevice != null &&
            current.copy.mobileUri.startsWith("content://media/")
        AlertDialog(
            onDismissRequest = { showRemoveChoiceDialog = false },
            title = { Text("Remove this item?") },
            text = {
                Text(
                    text = if (canDeleteFromDevice) {
                        "Hide it from AI Gallery (original file stays untouched and can be restored anytime), or permanently delete it from your device."
                    } else {
                        "Hide this item from AI Gallery? The original file on your phone stays untouched and can be restored anytime from Recently Removed."
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = {
                            showRemoveChoiceDialog = false
                            viewModel.removeSingleItemFromApp(current.copy.mobileUri)
                            onBack()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("viewer_hide_from_app_confirm")
                    ) {
                        Text("Hide from AI Gallery")
                    }
                    if (canDeleteFromDevice) {
                        OutlinedButton(
                            onClick = {
                                showRemoveChoiceDialog = false
                                onDeleteFromDevice?.invoke(current.copy.mobileUri)
                            },
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("viewer_delete_from_device_button")
                        ) {
                            Text("Delete from device")
                        }
                    }
                    TextButton(
                        onClick = { showRemoveChoiceDialog = false },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text("Cancel")
                    }
                }
            }
        )
    }

    // Details bottom sheet
    if (showDetailsSheet && mediaItem != null) {
        var noteDraft by remember(mediaItem.fileHash) { mutableStateOf(note?.body.orEmpty()) }
        var hasUserEditedNote by remember(mediaItem.fileHash) { mutableStateOf(false) }
        LaunchedEffect(mediaItem.fileHash, note?.body) {
            if (!hasUserEditedNote) {
                noteDraft = note?.body.orEmpty()
            }
        }
        val peopleById = remember(people) { people.associateBy { it.person.id } }

        ModalBottomSheet(
            onDismissRequest = { showDetailsSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Details", style = MaterialTheme.typography.headlineSmall)

                DetailInfoRow("File", current.copy.displayName)
                DetailInfoRow("Album", current.copy.album)
                mediaItem.captureDateOnly?.takeIf { it.isNotBlank() }?.let { DetailInfoRow("Date", it) }
                mediaItem.placeName?.takeIf { it.isNotBlank() }?.let { DetailInfoRow("Location", it) }
                DetailInfoRow(
                    "PC analysis",
                    when (mediaItem.pcAnalysisState) {
                        "ready" -> "Analyzed by Home PC"
                        "processing" -> "Analyzing on Home PC"
                        "partial" -> "Partially analyzed"
                        "failed" -> "Needs retry on Home PC"
                        "excluded" -> "Excluded from PC analysis"
                        else -> "Waiting for Home PC"
                    }
                )

                // Visible People chips with tap-to-open and reassign
                val visibleFaces = faces.filter { it.reviewState != "rejected" }
                if (visibleFaces.isNotEmpty()) {
                    HorizontalDivider()
                    Text("People in this item", style = MaterialTheme.typography.titleMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        visibleFaces.forEach { face ->
                            val personName = face.personId?.let { peopleById[it]?.person?.displayName } ?: "Unknown person"
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                AssistChip(
                                    onClick = {
                                        if (face.personId != null) {
                                            showDetailsSheet = false
                                            onOpenPerson(face.personId)
                                        } else {
                                            reassigningFace = face
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Filled.Person, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    label = { Text(personName) }
                                )
                                IconButton(
                                    onClick = { reassigningFace = face },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        Icons.Filled.Edit,
                                        contentDescription = "Reassign $personName",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (mediaItem.sceneDescription.isNotBlank()) {
                    HorizontalDivider()
                    Text("Scene summary", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = mediaItem.sceneDescription,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (mediaItem.ocrText.isNotBlank()) {
                    HorizontalDivider()
                    Text("Text found", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = mediaItem.ocrText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider()
                Text("Memory note", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = noteDraft,
                    onValueChange = {
                        noteDraft = it
                        hasUserEditedNote = true
                    },
                    placeholder = { Text("Add a personal note to find this memory later...") },
                    minLines = 2,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("viewer_memory_note_input")
                )
                Button(
                    onClick = {
                        viewModel.saveMemoryNote(mediaItem.fileHash, noteDraft)
                        hasUserEditedNote = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("viewer_save_note_button")
                ) {
                    Text("Save note")
                }

                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            viewModel.reportIncorrectResult(mediaItem.id)
                            showDetailsSheet = false
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("viewer_report_incorrect_button")
                    ) {
                        Icon(Icons.Filled.Flag, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Report incorrect", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    if (mediaItem.pcAnalysisState != "ready") {
                        OutlinedButton(
                            onClick = {
                                showDetailsSheet = false
                                onOpenPcSync()
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Text("PC & Sync", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    // Video Moments bottom sheet
    if (showMomentsSheet && mediaItem != null && isVideo) {
        val peopleByUuid = remember(people) { people.associateBy { it.person.personUuid } }
        ModalBottomSheet(
            onDismissRequest = { showMomentsSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "Moments (${moments.size})",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = { showAddCaptionDialog = true },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("viewer_add_manual_caption_button")
                    ) {
                        Icon(Icons.Filled.AddComment, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add caption", maxLines = 1, softWrap = false)
                    }
                }

                if (moments.isEmpty()) {
                    Text(
                        text = "No PC video moments yet. Sync this video with your Home PC or add a protected caption.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.height(340.dp)
                    ) {
                        items(moments, key = { it.id }) { m ->
                            val label = when {
                                !m.transcript.isNullOrBlank() -> "\"${m.transcript}\""
                                !m.actorPersonUuid.isNullOrBlank() -> {
                                    val name = peopleByUuid[m.actorPersonUuid]?.person?.displayName ?: "Person"
                                    "$name appears"
                                }
                                !m.sceneCaption.isNullOrBlank() -> m.sceneCaption
                                !m.visualLabels.isNullOrBlank() -> m.visualLabels
                                else -> m.momentType
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        seekRequestSec = m.startSec
                                        showMomentsSheet = false
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${formatTimestampSec(m.startSec)} – ${formatTimestampSec(m.endSec)}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            viewModel.exportVideoClip(
                                                sourceUri = Uri.parse(current.copy.mobileUri),
                                                startSec = m.startSec,
                                                endSec = m.endSec,
                                                title = current.copy.displayName
                                            )
                                        },
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(
                                            Icons.Filled.ContentCut,
                                            contentDescription = "Export clip",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    // Reassign face dialog
    reassigningFace?.let { face ->
        ReassignFaceDialog(
            people = people,
            onAssign = { targetId ->
                viewModel.reassignFace(face.id, targetId)
                reassigningFace = null
            },
            onRemoveMatch = {
                viewModel.reassignFace(face.id, null)
                reassigningFace = null
            },
            onDismiss = { reassigningFace = null }
        )
    }

    // Add protected manual caption dialog
    if (showAddCaptionDialog && mediaItem != null) {
        var captionText by remember { mutableStateOf("") }
        val startSec = (currentVideoPosMs / 1000.0).coerceAtLeast(0.0)
        AlertDialog(
            onDismissRequest = { showAddCaptionDialog = false },
            title = { Text("Add caption at ${formatTimestampSec(startSec)}") },
            text = {
                OutlinedTextField(
                    value = captionText,
                    onValueChange = { captionText = it },
                    label = { Text("Spoken quote or note") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.addManualVideoCaption(mediaItem.id, startSec, startSec + 4.0, captionText)
                        showAddCaptionDialog = false
                    },
                    enabled = captionText.isNotBlank()
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddCaptionDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun ZoomablePhotoPage(
    mobileUri: String,
    isActivePage: Boolean,
    contentDescription: String,
    faces: List<FaceEntity>,
    peopleById: Map<Long, PersonWithCount>,
    showFaceBoxes: Boolean,
    mediaWidth: Int,
    mediaHeight: Int,
    onFaceBoxTap: (FaceEntity) -> Unit,
    onTap: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    var scale by remember(mobileUri) { mutableFloatStateOf(1f) }
    var offset by remember(mobileUri) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(isActivePage) {
        if (!isActivePage && scale != 1f) {
            scale = 1f
            offset = Offset.Zero
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(mobileUri) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                            offset = Offset.Zero
                        }
                    }
                )
            }
            .pointerInput(mobileUri) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val canceled = event.changes.any { it.isConsumed }
                        if (!canceled) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val pointerCount = event.changes.count { it.pressed }
                            if (pointerCount > 1 || scale > 1.01f) {
                                val nextScale = (scale * zoomChange).coerceIn(1f, 4f)
                                val maxX = ((nextScale - 1f) * size.width) / 2f
                                val maxY = ((nextScale - 1f) * size.height) / 2f
                                val prevX = offset.x
                                val nextOffset = if (nextScale > 1.01f) {
                                    Offset(
                                        x = (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                        y = (offset.y + panChange.y).coerceIn(-maxY, maxY)
                                    )
                                } else {
                                    Offset.Zero
                                }
                                val atHorizontalEdge = pointerCount == 1 &&
                                    kotlin.math.abs(panChange.x) > kotlin.math.abs(panChange.y) &&
                                    ((prevX >= maxX - 1f && panChange.x > 0f) || (prevX <= -maxX + 1f && panChange.x < 0f))
                                scale = nextScale
                                offset = nextOffset
                                if (!atHorizontalEdge) {
                                    event.changes.forEach { change ->
                                        if (change.positionChanged()) change.consume()
                                    }
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val fittedRect = remember(containerW, containerH, mediaWidth, mediaHeight) {
            computeFittedImageRect(containerW, containerH, mediaWidth, mediaHeight)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(
                    scaleX = scale,
                    scaleY = scale,
                    translationX = offset.x,
                    translationY = offset.y
                )
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(Uri.parse(mobileUri))
                    .crossfade(true)
                    .build(),
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )

            // Interactive face bounding boxes mapped onto the fitted photo bounds
            if (showFaceBoxes && faces.isNotEmpty() && fittedRect.width > 0f && fittedRect.height > 0f) {
                val primaryColor = MaterialTheme.colorScheme.primary
                faces.forEach { face ->
                    val bbox = remember(face.bboxNormJson) { GalleryRepository.parseBbox(face.bboxNormJson) }
                        ?: return@forEach
                    val x1 = bbox[0].coerceIn(0f, 1f)
                    val y1 = bbox[1].coerceIn(0f, 1f)
                    val x2 = bbox[2].coerceIn(x1 + 0.02f, 1f)
                    val y2 = bbox[3].coerceIn(y1 + 0.02f, 1f)

                    val boxLeftPx = fittedRect.left + x1 * fittedRect.width
                    val boxTopPx = fittedRect.top + y1 * fittedRect.height
                    val boxWidthDp = with(density) { ((x2 - x1) * fittedRect.width).toDp().coerceAtLeast(48.dp) }
                    val boxHeightDp = with(density) { ((y2 - y1) * fittedRect.height).toDp().coerceAtLeast(48.dp) }
                    val personName = face.personId?.let { peopleById[it]?.person?.displayName } ?: "Tag"
                    val isNamed = face.personId != null

                    Box(
                        modifier = Modifier
                            .offset { IntOffset(boxLeftPx.roundToInt(), boxTopPx.roundToInt()) }
                            .size(width = boxWidthDp, height = boxHeightDp)
                            .clip(RoundedCornerShape(10.dp))
                            .border(
                                width = 2.dp,
                                color = if (isNamed) Color.White.copy(alpha = 0.92f) else primaryColor,
                                shape = RoundedCornerShape(10.dp)
                            )
                            .clickable { onFaceBoxTap(face) }
                            .testTag("viewer_face_box_${face.id}")
                    ) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = Color.Black.copy(alpha = 0.72f),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 2.dp, start = 2.dp, end = 2.dp)
                        ) {
                            Text(
                                text = personName,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoViewerPage(
    mobileUri: String,
    isActivePage: Boolean,
    chromeVisible: Boolean,
    seekRequestSec: Double?,
    onSeekConsumed: () -> Unit,
    onPositionChanged: (Long) -> Unit,
    moments: List<VideoMomentEntity>,
    showCaptions: Boolean,
    onToggleChrome: () -> Unit
) {
    val context = LocalContext.current
    // Only allocate hardware MediaCodec ExoPlayer on the currently active page so rapid swiping
    // across adjacent videos never exhausts device decoder slots.
    if (!isActivePage) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(onClick = onToggleChrome),
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(Uri.parse(mobileUri))
                    .crossfade(true)
                    .build(),
                contentDescription = "Video preview",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = "Video",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp)
                )
            }
        }
        return
    }

    val player = remember(mobileUri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.parse(mobileUri)))
            prepare()
        }
    }
    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember(mobileUri) { mutableStateOf(false) }
    var currentPosMs by remember(mobileUri) { mutableLongStateOf(0L) }
    var durationMs by remember(mobileUri) { mutableLongStateOf(0L) }
    var isScrubbing by remember(mobileUri) { mutableStateOf(false) }
    var scrubFraction by remember(mobileUri) { mutableFloatStateOf(0f) }
    var activeCaption by remember { mutableStateOf<String?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(player, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                player.pause()
                isPlaying = false
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.release()
        }
    }

    LaunchedEffect(seekRequestSec) {
        if (seekRequestSec != null) {
            player.seekTo((seekRequestSec * 1000.0).toLong().coerceAtLeast(0L))
            player.play()
            isPlaying = true
            onSeekConsumed()
        }
    }

    LaunchedEffect(player, moments) {
        while (true) {
            val posMs = player.currentPosition.coerceAtLeast(0L)
            val durMs = player.duration.takeIf { it > 0L } ?: 0L
            isPlaying = player.isPlaying
            if (!isScrubbing) {
                currentPosMs = posMs
                if (durMs > 0L) {
                    durationMs = durMs
                    scrubFraction = (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
                }
            }
            onPositionChanged(posMs)
            val sec = posMs / 1000.0
            activeCaption = moments.firstOrNull {
                !it.transcript.isNullOrBlank() && sec in it.startSec..(it.endSec + 0.4)
            }?.transcript
            delay(250L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onToggleChrome),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    useController = false
                }
            },
            update = { it.player = player },
            modifier = Modifier.fillMaxSize()
        )

        // Center transport cluster (-10s, Play/Pause, +10s)
        if (chromeVisible || !isPlaying) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        val target = (player.currentPosition - 10_000L).coerceAtLeast(0L)
                        player.seekTo(target)
                        currentPosMs = target
                    },
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.5f))
                        .testTag("viewer_video_replay_10")
                ) {
                    Icon(
                        Icons.Filled.Replay10,
                        contentDescription = "Back 10 seconds",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }

                IconButton(
                    onClick = {
                        if (player.isPlaying) {
                            player.pause()
                        } else {
                            if (player.playbackState == androidx.media3.common.Player.STATE_ENDED) {
                                player.seekTo(0L)
                            }
                            player.play()
                        }
                        isPlaying = player.isPlaying
                    },
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.56f))
                        .testTag("viewer_video_play_pause")
                ) {
                    Icon(
                        if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause video" else "Play video",
                        tint = Color.White,
                        modifier = Modifier.size(34.dp)
                    )
                }

                IconButton(
                    onClick = {
                        val maxDur = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                        val target = (player.currentPosition + 10_000L).coerceAtMost(maxDur)
                        player.seekTo(target)
                        currentPosMs = target
                    },
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.5f))
                        .testTag("viewer_video_forward_10")
                ) {
                    Icon(
                        Icons.Filled.Forward10,
                        contentDescription = "Forward 10 seconds",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }

        // Live captions pill
        if (showCaptions && !activeCaption.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color.Black.copy(alpha = 0.75f),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = if (chromeVisible) 144.dp else 44.dp, start = 20.dp, end = 20.dp)
            ) {
                Text(
                    text = activeCaption.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        // Video scrubber bar + elapsed/total duration + mute toggle
        if (chromeVisible) {
            val displayedPosMs = if (isScrubbing && durationMs > 0L) {
                (scrubFraction * durationMs).toLong()
            } else {
                currentPosMs
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 72.dp, start = 12.dp, end = 12.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text(
                    text = formatTimestampSec(displayedPosMs / 1000.0),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false
                )
                Slider(
                    value = scrubFraction.coerceIn(0f, 1f),
                    onValueChange = { frac ->
                        isScrubbing = true
                        scrubFraction = frac
                    },
                    onValueChangeFinished = {
                        val targetMs = if (durationMs > 0L) (scrubFraction * durationMs).toLong() else 0L
                        player.seekTo(targetMs)
                        currentPosMs = targetMs
                        isScrubbing = false
                    },
                    enabled = durationMs > 0L,
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                        inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("viewer_video_seekbar")
                )
                Text(
                    text = formatTimestampSec(durationMs / 1000.0),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    color = Color.White.copy(alpha = 0.8f),
                    maxLines = 1,
                    softWrap = false
                )
                IconButton(
                    onClick = {
                        isMuted = !isMuted
                        player.volume = if (isMuted) 0f else 1f
                    },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("viewer_video_mute_toggle")
                ) {
                    Icon(
                        imageVector = if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = if (isMuted) "Unmute video" else "Mute video",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewerBottomAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    testTag: String,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag(testTag)
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(2.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DetailInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun ReassignFaceDialog(
    people: List<PersonWithCount>,
    onAssign: (Long) -> Unit,
    onRemoveMatch: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Who is in this photo?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Your change locks this face and tells your PC to re-check similar matches.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.height(220.dp)
                ) {
                    items(people, key = { it.person.id }) { pwc ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onAssign(pwc.person.id) }
                        ) {
                            Text(
                                text = pwc.person.displayName ?: "Unnamed",
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = onRemoveMatch) {
                Text("Not this person")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
