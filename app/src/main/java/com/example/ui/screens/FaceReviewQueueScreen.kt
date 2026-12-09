package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.ViewCarousel
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.data.GalleryRepository
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.UncertainFaceReviewItem
import com.example.domain.RelationshipRules
import com.example.ui.GalleryViewModel
import com.example.ui.components.FaceCropImage
import com.example.ui.theme.LocalGallerySemanticColors
import org.json.JSONArray
import kotlin.math.roundToInt

private enum class ReviewQueueViewMode { FOCUS, LIST }

private data class NormalizedFaceBox(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

private fun parseNormalizedBbox(rawJson: String): NormalizedFaceBox? {
    return runCatching {
        val arr = JSONArray(rawJson)
        if (arr.length() < 4) return null
        val x1 = arr.optDouble(0, -1.0).toFloat()
        val y1 = arr.optDouble(1, -1.0).toFloat()
        val x2 = arr.optDouble(2, -1.0).toFloat()
        val y2 = arr.optDouble(3, -1.0).toFloat()
        if (x1 < 0f || y1 < 0f || x2 <= x1 || y2 <= y1 || x2 > 1.05f || y2 > 1.05f) {
            null
        } else {
            NormalizedFaceBox(
                x1 = x1.coerceIn(0f, 1f),
                y1 = y1.coerceIn(0f, 1f),
                x2 = x2.coerceIn(0f, 1f),
                y2 = y2.coerceIn(0f, 1f)
            )
        }
    }.getOrNull()
}

private fun resolveSuggestedPerson(
    item: UncertainFaceReviewItem,
    confirmedPeople: List<PersonWithCount>
): PersonWithCount? {
    return confirmedPeople.firstOrNull { pwc ->
        (item.face.suggestedPersonUuid != null && pwc.person.personUuid == item.face.suggestedPersonUuid) ||
            (item.face.personId != null && pwc.person.id == item.face.personId)
    }
}

private fun formatTimestampLabel(startSec: Double): String {
    val totalSec = startSec.roundToInt().coerceAtLeast(0)
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "$mins:${secs.toString().padStart(2, '0')}"
}

/**
 * Dedicated Face Review Queue screen for triaging uncertain face identity matches
 * and managing Phone-to-PC identity name synchronization.
 */
@Composable
fun FaceReviewQueueScreen(
    viewModel: GalleryViewModel,
    initialPersonId: Long? = null,
    onBack: () -> Unit,
    onOpenPerson: (Long) -> Unit,
    onOpenPcSync: () -> Unit
) {
    val uncertainFaces by viewModel.uncertainFaces.collectAsStateWithLifecycle()
    val confirmedPeople by viewModel.confirmedPeople.collectAsStateWithLifecycle()
    val unnamedGroups by viewModel.unnamedPcGroups.collectAsStateWithLifecycle()
    val peoplePendingSync by viewModel.peoplePendingSync.collectAsStateWithLifecycle()
    val pairedPcs by viewModel.pairedPcs.collectAsStateWithLifecycle()
    val isIdentitySyncing by viewModel.isIdentitySyncing.collectAsStateWithLifecycle()
    val pcSyncUi by viewModel.pcSyncUi.collectAsStateWithLifecycle()

    var selectedPersonFilterId by rememberSaveable(initialPersonId) { mutableStateOf(initialPersonId) }
    var viewMode by rememberSaveable { mutableStateOf(ReviewQueueViewMode.FOCUS) }
    var focusIndex by rememberSaveable { mutableIntStateOf(0) }
    var reassignTargetFaceId by remember { mutableStateOf<Long?>(null) }

    val filterPeopleGroups = remember(uncertainFaces, confirmedPeople) {
        val countsByPersonId = linkedMapOf<Long, Pair<PersonWithCount, Int>>()
        for (item in uncertainFaces) {
            val suggested = resolveSuggestedPerson(item, confirmedPeople) ?: continue
            val prev = countsByPersonId[suggested.person.id]
            countsByPersonId[suggested.person.id] = suggested to ((prev?.second ?: 0) + 1)
        }
        countsByPersonId.values.sortedByDescending { it.second }
    }

    val filteredQueue = remember(uncertainFaces, confirmedPeople, selectedPersonFilterId) {
        val pid = selectedPersonFilterId
        if (pid == null) {
            uncertainFaces
        } else {
            uncertainFaces.filter { item ->
                val suggested = resolveSuggestedPerson(item, confirmedPeople)
                suggested?.person?.id == pid || item.face.personId == pid
            }
        }
    }

    // Reset filter cleanly if all items for that person were reviewed
    val activeQueue = if (filteredQueue.isEmpty() && selectedPersonFilterId != null && uncertainFaces.isNotEmpty()) {
        uncertainFaces
    } else {
        filteredQueue
    }
    val safeFocusIndex = if (activeQueue.isEmpty()) 0 else focusIndex.coerceIn(0, activeQueue.lastIndex)

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                FaceReviewTopBar(
                    uncertainCount = uncertainFaces.size,
                    pendingSyncCount = peoplePendingSync.size,
                    isSyncing = isIdentitySyncing || pcSyncUi.isSyncing,
                    hasPairedPc = pairedPcs.isNotEmpty(),
                    onBack = onBack,
                    onSyncNames = { viewModel.syncIdentityNamesNow() }
                )
            }
        ) { innerPadding ->
            Box(
                contentAlignment = Alignment.TopCenter,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = 28.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 720.dp)
                        .navigationBarsPadding()
                        .testTag("face_review_queue_list")
                ) {
                    // 1. PC-Phone Name & Identity Sync Status Card
                    item(key = "sync_status_card") {
                        IdentitySyncStatusCard(
                            pairedPcs = pairedPcs,
                            peoplePendingSync = peoplePendingSync,
                            isSyncing = isIdentitySyncing || pcSyncUi.isSyncing,
                            onSyncNamesNow = { viewModel.syncIdentityNamesNow() },
                            onOpenPcSync = onOpenPcSync,
                            onOpenPerson = onOpenPerson
                        )
                    }

                    // 2. Filter & View Mode Toolbar (when uncertain items exist)
                    if (uncertainFaces.isNotEmpty()) {
                        item(key = "filter_and_mode_row") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Uncertain matches (${activeQueue.size})",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onBackground
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(
                                            selected = viewMode == ReviewQueueViewMode.FOCUS,
                                            onClick = { viewMode = ReviewQueueViewMode.FOCUS },
                                            label = { Text("Focus") },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Filled.ViewCarousel,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("face_review_mode_focus")
                                        )
                                        FilterChip(
                                            selected = viewMode == ReviewQueueViewMode.LIST,
                                            onClick = { viewMode = ReviewQueueViewMode.LIST },
                                            label = { Text("Queue") },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Filled.ViewAgenda,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            },
                                            modifier = Modifier
                                                .heightIn(min = 48.dp)
                                                .testTag("face_review_mode_list")
                                        )
                                    }
                                }

                                if (filterPeopleGroups.isNotEmpty()) {
                                    LazyRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        item {
                                            FilterChip(
                                                selected = selectedPersonFilterId == null || filteredQueue.isEmpty(),
                                                onClick = {
                                                    selectedPersonFilterId = null
                                                    focusIndex = 0
                                                },
                                                label = { Text("All (${uncertainFaces.size})") },
                                                modifier = Modifier
                                                    .heightIn(min = 48.dp)
                                                    .testTag("face_review_filter_all")
                                            )
                                        }
                                        items(filterPeopleGroups, key = { it.first.person.id }) { (pwc, count) ->
                                            val isSelected = selectedPersonFilterId == pwc.person.id && filteredQueue.isNotEmpty()
                                            FilterChip(
                                                selected = isSelected,
                                                onClick = {
                                                    selectedPersonFilterId = if (isSelected) null else pwc.person.id
                                                    focusIndex = 0
                                                },
                                                label = { Text("${pwc.person.displayName ?: "Person"} ($count)") },
                                                modifier = Modifier
                                                    .heightIn(min = 48.dp)
                                                    .testTag("face_review_filter_person_${pwc.person.id}")
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Main Triage Area: Focus Card OR Full Queue List
                        if (viewMode == ReviewQueueViewMode.FOCUS) {
                            val current = activeQueue.getOrNull(safeFocusIndex)
                            if (current != null) {
                                item(key = "focus_card") {
                                    AnimatedContent(
                                        targetState = current,
                                        transitionSpec = { fadeIn() togetherWith fadeOut() },
                                        label = "face_focus_card"
                                    ) { reviewItem ->
                                        val suggested = resolveSuggestedPerson(reviewItem, confirmedPeople)
                                        FocusFaceReviewCard(
                                            item = reviewItem,
                                            suggestedPerson = suggested,
                                            positionIndex = safeFocusIndex,
                                            totalCount = activeQueue.size,
                                            onConfirm = { viewModel.reviewUncertainFace(reviewItem.face.id, approve = true) },
                                            onReassign = { reassignTargetFaceId = reviewItem.face.id },
                                            onReject = { viewModel.reviewUncertainFace(reviewItem.face.id, approve = false) },
                                            onPrevious = {
                                                focusIndex = if (safeFocusIndex > 0) safeFocusIndex - 1 else activeQueue.lastIndex
                                            },
                                            onSkipNext = {
                                                focusIndex = if (safeFocusIndex < activeQueue.lastIndex) safeFocusIndex + 1 else 0
                                            }
                                        )
                                    }
                                }
                            }
                        } else {
                            items(activeQueue, key = { it.face.id }) { reviewItem ->
                                val suggested = resolveSuggestedPerson(reviewItem, confirmedPeople)
                                QueueListFaceCard(
                                    item = reviewItem,
                                    suggestedPerson = suggested,
                                    onConfirm = { viewModel.reviewUncertainFace(reviewItem.face.id, approve = true) },
                                    onReassign = { reassignTargetFaceId = reviewItem.face.id },
                                    onReject = { viewModel.reviewUncertainFace(reviewItem.face.id, approve = false) }
                                )
                            }
                        }
                    } else {
                        // 4. All Caught Up Empty State
                        item(key = "caught_up_card") {
                            FaceReviewCaughtUpCard(
                                unnamedGroupCount = unnamedGroups.size,
                                onBackToPeople = onBack
                            )
                        }
                    }
                }
            }
        }

        // Reassign / Create-New-Person Bottom Sheet Overlay
        reassignTargetFaceId?.let { targetFaceId ->
            BackHandler { reassignTargetFaceId = null }
            ReassignOrCreatePersonSheet(
                confirmedPeople = confirmedPeople,
                onDismiss = { reassignTargetFaceId = null },
                onSelectExisting = { personId ->
                    reassignTargetFaceId = null
                    viewModel.reassignFace(targetFaceId, personId)
                },
                onCreateAndAssign = { name, relationship, isSelf ->
                    reassignTargetFaceId = null
                    viewModel.assignFaceToNewPerson(
                        faceId = targetFaceId,
                        displayName = name,
                        relationship = relationship,
                        isSelf = isSelf
                    )
                }
            )
        }
    }
}

@Composable
private fun FaceReviewTopBar(
    uncertainCount: Int,
    pendingSyncCount: Int,
    isSyncing: Boolean,
    hasPairedPc: Boolean,
    onBack: () -> Unit,
    onSyncNames: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("face_review_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back to People"
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Face Review",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = when {
                            uncertainCount > 0 && pendingSyncCount > 0 ->
                                "$uncertainCount uncertain · $pendingSyncCount pending PC sync"
                            uncertainCount > 0 ->
                                "$uncertainCount uncertain ${if (uncertainCount == 1) "match" else "matches"} waiting"
                            pendingSyncCount > 0 ->
                                "$pendingSyncCount name ${if (pendingSyncCount == 1) "update" else "updates"} ready to sync"
                            else -> "All matches reviewed & synced"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (hasPairedPc) {
                FilledTonalButton(
                    onClick = onSyncNames,
                    enabled = !isSyncing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .padding(end = 6.dp)
                        .testTag("face_review_topbar_sync_button")
                ) {
                    if (isSyncing) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp)
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Sync,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (isSyncing) "Syncing" else "Sync",
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

@Composable
private fun IdentitySyncStatusCard(
    pairedPcs: List<PairedPcEntity>,
    peoplePendingSync: List<PersonEntity>,
    isSyncing: Boolean,
    onSyncNamesNow: () -> Unit,
    onOpenPcSync: () -> Unit,
    onOpenPerson: (Long) -> Unit
) {
    val semantic = LocalGallerySemanticColors.current
    val primaryPc = pairedPcs.firstOrNull()
    val certBlocked = pairedPcs.any { it.certMismatchBlocked }
    val hasPending = peoplePendingSync.isNotEmpty()
    var showPendingNames by rememberSaveable { mutableStateOf(false) }

    val containerColor = when {
        certBlocked -> MaterialTheme.colorScheme.errorContainer
        hasPending -> semantic.warningContainer
        primaryPc != null -> MaterialTheme.colorScheme.surfaceContainerLow
        else -> MaterialTheme.colorScheme.surfaceContainerLow
    }

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("face_review_sync_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
                ) {
                    when {
                        isSyncing -> CircularProgressIndicator(
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(20.dp)
                        )
                        certBlocked -> Icon(
                            Icons.Filled.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        primaryPc == null -> Icon(
                            Icons.Filled.Computer,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        hasPending -> Icon(
                            Icons.Filled.Sync,
                            contentDescription = null,
                            tint = semantic.warning
                        )
                        else -> Icon(
                            Icons.Filled.CloudDone,
                            contentDescription = null,
                            tint = semantic.ready
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            isSyncing -> "Syncing names with PC…"
                            certBlocked -> "PC certificate changed"
                            primaryPc == null -> "No Home PC paired"
                            hasPending -> "${peoplePendingSync.size} ${if (peoplePendingSync.size == 1) "person" else "people"} waiting to sync"
                            else -> "PC-phone names up to date"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = when {
                            certBlocked -> "Re-pair ${primaryPc?.pcName ?: "your PC"} to resume identity sync."
                            primaryPc == null -> "Decisions are saved locally and sync once a PC is paired."
                            hasPending -> "Your face reviews & renames auto-push to ${primaryPc.pcName} over local Wi-Fi."
                            else -> "${primaryPc.pcName} · Identity ledger v${primaryPc.lastSyncedIdentityVersion}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (hasPending) {
                AnimatedVisibility(visible = showPendingNames) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(peoplePendingSync, key = { it.id }) { person ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onOpenPerson(person.id) }
                                    .testTag("pending_sync_person_${person.id}")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        Icons.Filled.Person,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        text = person.displayName ?: "Unnamed",
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (primaryPc == null || certBlocked) {
                    Button(
                        onClick = onOpenPcSync,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("face_review_open_pc_sync_button")
                    ) {
                        Icon(Icons.Filled.Computer, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (certBlocked) "Re-pair PC" else "Open PC & Sync")
                    }
                } else {
                    Button(
                        onClick = onSyncNamesNow,
                        enabled = !isSyncing,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("face_review_sync_names_button")
                    ) {
                        Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (hasPending) "Sync names now" else "Check PC for updates")
                    }
                }

                if (hasPending) {
                    TextButton(
                        onClick = { showPendingNames = !showPendingNames },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("face_review_toggle_pending_names")
                    ) {
                        Text(if (showPendingNames) "Hide list" else "View queued")
                    }
                }
            }
        }
    }
}

@Composable
private fun FocusFaceReviewCard(
    item: UncertainFaceReviewItem,
    suggestedPerson: PersonWithCount?,
    positionIndex: Int,
    totalCount: Int,
    onConfirm: () -> Unit,
    onReassign: () -> Unit,
    onReject: () -> Unit,
    onPrevious: () -> Unit,
    onSkipNext: () -> Unit
) {
    val context = LocalContext.current
    val semantic = LocalGallerySemanticColors.current
    val bbox = remember(item.face.bboxNormJson) { parseNormalizedBbox(item.face.bboxNormJson) }
    val confidencePct = (item.face.confidence * 100f).roundToInt().coerceIn(0, 100)
    val suggestedName = suggestedPerson?.person?.displayName?.takeIf { it.isNotBlank() }
    val bracketColor = MaterialTheme.colorScheme.primary
    val scrimColor = MaterialTheme.colorScheme.scrim

    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("face_review_focus_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Suggested identity header
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer)
                    ) {
                        if (suggestedPerson?.coverUri != null) {
                            val coverBbox = remember(suggestedPerson.coverBboxJson) {
                                GalleryRepository.parseBbox(suggestedPerson.coverBboxJson)
                            }
                            FaceCropImage(
                                mobileUri = suggestedPerson.coverUri,
                                bboxNorm = coverBbox,
                                contentDescription = suggestedName ?: "Suggested person avatar",
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(
                                Icons.Filled.Face,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (suggestedName != null) "Is this $suggestedName?" else "Who is in this photo?",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("face_review_prompt_title")
                        )
                        Text(
                            text = buildString {
                                append("Item ${positionIndex + 1} of $totalCount")
                                if (confidencePct > 0) append(" · $confidencePct% match confidence")
                                if (item.mediaType == "video" && item.face.startSec > 0.0) {
                                    append(" · Video ${formatTimestampLabel(item.face.startSec)}")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Hero preview with aspect-accurate face bounding-box highlight
            var imageAspectRatio by remember(item.mobileUri) { mutableStateOf<Float?>(null) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.25f)
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            ) {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(Uri.parse(item.mobileUri))
                        .crossfade(true)
                        .size(720)
                        .build(),
                    contentDescription = "Uncertain face photo for ${suggestedName ?: "review"}",
                    contentScale = ContentScale.Fit,
                    onSuccess = { success ->
                        val drawable = success.result.drawable
                        val w = drawable.intrinsicWidth
                        val h = drawable.intrinsicHeight
                        if (w > 0 && h > 0) {
                            imageAspectRatio = w.toFloat() / h.toFloat()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                if (bbox != null) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        if (size.width <= 0f || size.height <= 0f) return@Canvas
                        val boxAspect = size.width / size.height
                        val imgAspect = imageAspectRatio ?: boxAspect
                        val renderedWidth: Float
                        val renderedHeight: Float
                        val offsetX: Float
                        val offsetY: Float
                        if (imgAspect > boxAspect) {
                            renderedWidth = size.width
                            renderedHeight = size.width / imgAspect
                            offsetX = 0f
                            offsetY = (size.height - renderedHeight) / 2f
                        } else {
                            renderedHeight = size.height
                            renderedWidth = size.height * imgAspect
                            offsetX = (size.width - renderedWidth) / 2f
                            offsetY = 0f
                        }

                        val left = (offsetX + bbox.x1 * renderedWidth).coerceIn(0f, size.width)
                        val top = (offsetY + bbox.y1 * renderedHeight).coerceIn(0f, size.height)
                        val right = (offsetX + bbox.x2 * renderedWidth).coerceIn(0f, size.width)
                        val bottom = (offsetY + bbox.y2 * renderedHeight).coerceIn(0f, size.height)
                        val bw = (right - left).coerceAtLeast(24f)
                        val bh = (bottom - top).coerceAtLeast(24f)
                        val corner = minOf(bw, bh) * 0.24f
                        val strokeW = 3.5.dp.toPx()

                        // Crisp corner brackets aligned to the actual rendered face rect
                        drawLine(bracketColor, Offset(left, top), Offset(left + corner, top), strokeW, StrokeCap.Round)
                        drawLine(bracketColor, Offset(left, top), Offset(left, top + corner), strokeW, StrokeCap.Round)

                        drawLine(bracketColor, Offset(right, top), Offset(right - corner, top), strokeW, StrokeCap.Round)
                        drawLine(bracketColor, Offset(right, top), Offset(right, top + corner), strokeW, StrokeCap.Round)

                        drawLine(bracketColor, Offset(left, bottom), Offset(left + corner, bottom), strokeW, StrokeCap.Round)
                        drawLine(bracketColor, Offset(left, bottom), Offset(left, bottom - corner), strokeW, StrokeCap.Round)

                        drawLine(bracketColor, Offset(right, bottom), Offset(right - corner, bottom), strokeW, StrokeCap.Round)
                        drawLine(bracketColor, Offset(right, bottom), Offset(right, bottom - corner), strokeW, StrokeCap.Round)
                    }
                }

                // Bottom gradient badge row
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, scrimColor.copy(alpha = 0.62f))
                            )
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = semantic.warningContainer.copy(alpha = 0.92f)
                        ) {
                            Text(
                                text = if (confidencePct > 0) "$confidencePct% match · Needs review" else "Needs review",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f)
                        ) {
                            Text(
                                text = if (item.mediaType == "video") "Video" else "Photo",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }

            // 3 Primary Triage Buttons (all >= 48dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onReject,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 50.dp)
                        .testTag("face_review_reject_button")
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Not them", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }

                if (suggestedName != null) {
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier
                            .weight(1.25f)
                            .heightIn(min = 50.dp)
                            .testTag("face_review_confirm_button")
                    ) {
                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Yes, $suggestedName", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                } else {
                    Button(
                        onClick = onReassign,
                        modifier = Modifier
                            .weight(1.25f)
                            .heightIn(min = 50.dp)
                            .testTag("face_review_assign_primary_button")
                    ) {
                        Icon(Icons.Filled.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Assign name", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            FilledTonalButton(
                onClick = onReassign,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("face_review_reassign_button")
            ) {
                Icon(Icons.Filled.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Someone else (pick or add name)", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            if (totalCount > 1) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onPrevious,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("face_review_prev_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Previous")
                    }
                    Text(
                        text = "${positionIndex + 1} / $totalCount",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(
                        onClick = onSkipNext,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("face_review_skip_button")
                    ) {
                        Text("Skip")
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueListFaceCard(
    item: UncertainFaceReviewItem,
    suggestedPerson: PersonWithCount?,
    onConfirm: () -> Unit,
    onReassign: () -> Unit,
    onReject: () -> Unit
) {
    val context = LocalContext.current
    val suggestedName = suggestedPerson?.person?.displayName?.takeIf { it.isNotBlank() }
    val confidencePct = (item.face.confidence * 100f).roundToInt().coerceIn(0, 100)

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("face_review_queue_item_${item.face.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                val faceBbox = remember(item.face.bboxNormJson) {
                    GalleryRepository.parseBbox(item.face.bboxNormJson)
                }
                FaceCropImage(
                    mobileUri = item.mobileUri,
                    bboxNorm = faceBbox,
                    contentDescription = "Uncertain match thumbnail",
                    modifier = Modifier
                        .size(68.dp)
                        .clip(RoundedCornerShape(14.dp))
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (suggestedName != null) "Suggested: $suggestedName" else "Unassigned uncertain face",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            if (confidencePct > 0) append("$confidencePct% match · ")
                            append(if (item.mediaType == "video") "Video" else "Photo")
                            append(" · Locks & syncs to PC")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (suggestedName != null) {
                    Button(
                        onClick = onConfirm,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("queue_item_confirm_${item.face.id}")
                    ) {
                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Confirm", maxLines = 1, softWrap = false)
                    }
                }
                FilledTonalButton(
                    onClick = onReassign,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("queue_item_reassign_${item.face.id}")
                ) {
                    Icon(Icons.Filled.PersonAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Other", maxLines = 1, softWrap = false)
                }
                OutlinedButton(
                    onClick = onReject,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("queue_item_reject_${item.face.id}")
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Reject match", modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun FaceReviewCaughtUpCard(
    unnamedGroupCount: Int,
    onBackToPeople: () -> Unit
) {
    val semantic = LocalGallerySemanticColors.current
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("face_review_empty_state")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(semantic.readyContainer)
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = semantic.ready,
                    modifier = Modifier.size(34.dp)
                )
            }
            Text(
                text = "All uncertain faces reviewed",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Strict auto-matching only locks high-confidence faces automatically. Any borderline matches from future PC syncs will appear here for quick confirmation.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (unnamedGroupCount > 0) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "$unnamedGroupCount unnamed PC ${if (unnamedGroupCount == 1) "group is" else "groups are"} still waiting for names on the People tab.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            FilledTonalButton(
                onClick = onBackToPeople,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("face_review_back_to_people_button")
            ) {
                Text("Back to People")
            }
        }
    }
}

@Composable
private fun ReassignOrCreatePersonSheet(
    confirmedPeople: List<PersonWithCount>,
    onDismiss: () -> Unit,
    onSelectExisting: (Long) -> Unit,
    onCreateAndAssign: (name: String, relationship: String?, isSelf: Boolean) -> Unit
) {
    var createMode by remember { mutableStateOf(confirmedPeople.isEmpty()) }
    var searchFilter by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }
    var selectedRel by remember { mutableStateOf<String?>(null) }

    val filteredPeople = remember(confirmedPeople, searchFilter) {
        val q = searchFilter.trim().lowercase()
        if (q.isEmpty()) confirmedPeople
        else confirmedPeople.filter { pwc ->
            pwc.person.displayName.orEmpty().lowercase().contains(q) ||
                pwc.person.relationship.orEmpty().lowercase().contains(q)
        }
    }

    Box(
        contentAlignment = Alignment.BottomCenter,
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.45f))
            .clickable(onClick = onDismiss)
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 560.dp)
                .clickable(enabled = false, onClick = {})
                .imePadding()
                .navigationBarsPadding()
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp)
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )

                Text(
                    text = if (createMode) "Add & assign new person" else "Assign face to person",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )

                if (createMode) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("Person's name") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("face_review_new_person_name_input")
                    )
                    Text(
                        text = "Relationship (optional)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                    ) {
                        RelationshipRules.PRESETS.take(8).forEach { preset ->
                            FilterChip(
                                selected = selectedRel.equals(preset.key, ignoreCase = true),
                                onClick = {
                                    selectedRel = if (selectedRel.equals(preset.key, ignoreCase = true)) null else preset.key
                                },
                                label = { Text(preset.label) }
                            )
                        }
                    }
                    if (confirmedPeople.isNotEmpty()) {
                        TextButton(
                            onClick = { createMode = false },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("Choose from existing people instead")
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = searchFilter,
                        onValueChange = { searchFilter = it },
                        placeholder = { Text("Search people…") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("face_review_reassign_search_input")
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        filteredPeople.forEach { pwc ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { onSelectExisting(pwc.person.id) }
                                    .testTag("face_review_pick_person_${pwc.person.id}")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = pwc.person.displayName ?: "Unnamed",
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${pwc.mediaCount} items",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                    FilledTonalButton(
                        onClick = { createMode = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("face_review_create_person_button")
                    ) {
                        Icon(Icons.Filled.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Create new person")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text("Cancel")
                    }
                    if (createMode) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val isSelf = selectedRel.equals("me", ignoreCase = true)
                                onCreateAndAssign(newName.trim(), selectedRel, isSelf)
                            },
                            enabled = newName.isNotBlank(),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("face_review_save_new_person_button")
                        ) {
                            Text("Create & Assign")
                        }
                    }
                }
            }
        }
    }
}
