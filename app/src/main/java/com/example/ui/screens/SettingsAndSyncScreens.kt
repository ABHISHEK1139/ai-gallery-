package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ai.EmbeddingModelStatus
import com.example.data.prefs.AppThemeMode
import com.example.media.MediaAccessLevel
import com.example.media.SafFolderScanner
import com.example.sync.PcConnectionUiState
import com.example.ui.GalleryViewModel
import com.example.ui.theme.LocalGallerySemanticColors
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PcSyncControlCenterScreen(
    viewModel: GalleryViewModel,
    onBack: () -> Unit,
    onChooseAlbums: () -> Unit
) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val pcSyncUi by viewModel.pcSyncUi.collectAsStateWithLifecycle()
    val pairedPcs by viewModel.pairedPcs.collectAsStateWithLifecycle()
    val syncCounts by viewModel.syncCounts.collectAsStateWithLifecycle()
    val pinProbe by viewModel.activePinProbe.collectAsStateWithLifecycle()
    val pinPcName by viewModel.activePinPcName.collectAsStateWithLifecycle()
    val selfHealStatus by viewModel.selfHealStatus.collectAsStateWithLifecycle()
    val semantic = LocalGallerySemanticColors.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val reducedMotion = prefs.reducedMotionEnabled

    var showQrScanner by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var showCompanionSetupDialog by remember { mutableStateOf(false) }
    var pinHost by remember { mutableStateOf("") }
    var pinPort by remember { mutableStateOf("8765") }
    var pinCode by remember { mutableStateOf("") }
    var pinName by remember { mutableStateOf("Home PC") }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) showQrScanner = true
        else viewModel.showMessage("Camera permission is needed to scan the PC QR code. You can also pair with a PIN.")
    }

    val primaryPc = pairedPcs.firstOrNull()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("pc_sync_back_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(
                    "PC & Sync",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val isCompactWidth = maxWidth < 370.dp
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("pc_sync_scroll")
            ) {
            // 1. Truthful 7-State Status Hero Card
            item {
                val (badgeColor, badgeBg) = when (pcSyncUi.uiState) {
                    PcConnectionUiState.UP_TO_DATE -> semantic.ready to semantic.readyContainer
                    PcConnectionUiState.NO_PC_CONNECTED -> MaterialTheme.colorScheme.outline to MaterialTheme.colorScheme.surfaceContainerHigh
                    PcConnectionUiState.CLEANUP_PENDING, PcConnectionUiState.PC_AVAILABLE -> semantic.warning to semantic.warningContainer
                    else -> MaterialTheme.colorScheme.primary to MaterialTheme.colorScheme.primaryContainer
                }
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(badgeBg)
                            ) {
                                Icon(
                                    imageVector = when (pcSyncUi.uiState) {
                                        PcConnectionUiState.UP_TO_DATE -> Icons.Filled.CheckCircle
                                        PcConnectionUiState.NO_PC_CONNECTED -> Icons.Filled.CloudOff
                                        else -> Icons.Filled.Computer
                                    },
                                    contentDescription = null,
                                    tint = badgeColor
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pcSyncUi.uiState.title,
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("pc_sync_state_title")
                                )
                                Text(
                                    text = pcSyncUi.statusSubtitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // Honest disconnect message while PC is still processing
                        if (pcSyncUi.disconnectedWhileProcessing) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = semantic.warningContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Filled.Warning, contentDescription = null, tint = semantic.warning)
                                    Text(
                                        text = "Your PC is processing the received items. Reconnect to collect results.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }

                        // Subtle inline self-healing status (only when Android or PC recovered items)
                        val combinedHealNote = listOfNotNull(
                            selfHealStatus,
                            pcSyncUi.pcSelfHealingSummary?.takeIf { it != "PC healthy" }
                        ).joinToString(" · ")
                        if (combinedHealNote.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = semantic.readyContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("pc_sync_self_heal_banner")
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Filled.CheckCircle,
                                        contentDescription = "Auto-recovery status",
                                        tint = semantic.ready,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = combinedHealNote,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }

                        // Contextual Primary Actions
                        if (primaryPc == null) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Button(
                                    onClick = {
                                        val hasCam = ContextCompat.checkSelfPermission(
                                            context, Manifest.permission.CAMERA
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (hasCam) showQrScanner = true
                                        else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("pc_sync_scan_qr_button")
                                ) {
                                    Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Scan QR", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = { showPinDialog = true },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("pc_sync_enter_pin_button")
                                ) {
                                    Icon(Icons.Filled.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Use PIN", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        } else if (primaryPc.certMismatchBlocked) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Filled.Warning,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Text(
                                        text = "This PC's security certificate changed. Sync is paused for safety — re-pair with the PC to continue.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Button(
                                    onClick = {
                                        viewModel.forgetPc(primaryPc.pcId)
                                        val hasCam = ContextCompat.checkSelfPermission(
                                            context, Manifest.permission.CAMERA
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (hasCam) showQrScanner = true
                                        else cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("pc_sync_repair_qr_button")
                                ) {
                                    Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Re-pair QR", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = {
                                        pinHost = primaryPc.hostHint
                                        pinPort = primaryPc.port.toString()
                                        pinName = primaryPc.pcName
                                        viewModel.forgetPc(primaryPc.pcId)
                                        showPinDialog = true
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("pc_sync_repair_pin_button")
                                ) {
                                    Icon(Icons.Filled.Pin, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Re-pair PIN", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        } else {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                if (pcSyncUi.isSyncing) {
                                    OutlinedButton(
                                        onClick = { viewModel.pauseSync() },
                                        contentPadding = PaddingValues(horizontal = if (isCompactWidth) 10.dp else 14.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("pc_sync_pause_button")
                                    ) {
                                        Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Pause transfer", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                } else {
                                    Button(
                                        onClick = { viewModel.syncNow(primaryPc.pcId) },
                                        contentPadding = PaddingValues(horizontal = if (isCompactWidth) 10.dp else 14.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("pc_sync_now_button")
                                    ) {
                                        Icon(Icons.Filled.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Sync now", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                if (syncCounts.failedCount > 0) {
                                    OutlinedButton(
                                        onClick = { viewModel.retryFailedItems() },
                                        contentPadding = PaddingValues(horizontal = if (isCompactWidth) 10.dp else 14.dp, vertical = 8.dp),
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("pc_sync_retry_failed_button")
                                    ) {
                                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            "Retry (${syncCounts.failedCount})",
                                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Waiting / Processing / Ready Summary Cards
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SyncCountCard("Waiting", syncCounts.waitingCount, Modifier.weight(1f))
                    SyncCountCard("Processing", syncCounts.processingCount, Modifier.weight(1f))
                    SyncCountCard("Ready", syncCounts.readyCount, Modifier.weight(1f))
                }
            }

            // 3. Separate Transfer Progress vs 5-Stage PC Analysis Progress
            if (pcSyncUi.isSyncing || pcSyncUi.uiState in setOf(
                    PcConnectionUiState.TRANSFERRING,
                    PcConnectionUiState.ANALYZING_ON_PC,
                    PcConnectionUiState.RECEIVING_RESULTS,
                    PcConnectionUiState.CLEANUP_PENDING
                )
            ) {
                item(key = "pc_sync_progress_card") {
                    val smoothTransfer by animateFloatAsState(
                        targetValue = pcSyncUi.transferFraction.coerceIn(0f, 1f),
                        animationSpec = if (reducedMotion) snap() else tween(260),
                        label = "pc_transfer_fraction"
                    )
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("Transfer progress", style = MaterialTheme.typography.titleSmall, maxLines = 1)
                            LinearProgressIndicator(
                                progress = { smoothTransfer },
                                modifier = Modifier.fillMaxWidth()
                            )

                            HorizontalDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "PC analysis stages",
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                val stageLabel = buildList {
                                    pcSyncUi.currentStage?.takeIf { it.isNotBlank() }?.let { add(it.replace('_', ' ')) }
                                    if (pcSyncUi.activeBatches > 0) {
                                        add("${pcSyncUi.activeBatches} ${if (pcSyncUi.activeBatches == 1) "batch" else "batches"}")
                                    }
                                }.joinToString(" · ")
                                if (stageLabel.isNotBlank()) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = stageLabel,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            StageProgressRow("People", pcSyncUi.stageProgress.peopleFraction, reducedMotion)
                            StageProgressRow("Scenes", pcSyncUi.stageProgress.scenesFraction, reducedMotion)
                            StageProgressRow("Text", pcSyncUi.stageProgress.textFraction, reducedMotion)
                            StageProgressRow("Subtitles", pcSyncUi.stageProgress.subtitlesFraction, reducedMotion)
                            StageProgressRow("Search index (768D)", pcSyncUi.stageProgress.embeddingsFraction, reducedMotion)
                        }
                    }
                }
            }

            // 4. Discovered Local PCs on Wi-Fi
            if (pcSyncUi.discoveredPcs.isNotEmpty() && primaryPc == null) {
                item {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("Found on your Wi-Fi", style = MaterialTheme.typography.titleMedium)
                            pcSyncUi.discoveredPcs.forEach { host ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            host.serviceName,
                                            style = MaterialTheme.typography.bodyLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${host.host}:${host.port}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(
                                        onClick = {
                                            pinHost = host.host
                                            pinPort = host.port.toString()
                                            pinName = host.serviceName
                                            showPinDialog = true
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text("Pair", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. Connected PC Preferences (Auto-sync, Video quality, Choose albums, Forget PC)
            if (primaryPc != null) {
                item {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text(primaryPc.pcName, style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = "${primaryPc.hostHint}:${primaryPc.port}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Auto-sync while charging", style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        "Sync new items automatically on local Wi-Fi while plugged in",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = primaryPc.autoSyncWhileCharging,
                                    onCheckedChange = { viewModel.setAutoSyncWhileCharging(primaryPc.pcId, it) },
                                    modifier = Modifier.testTag("pc_sync_auto_charging_switch")
                                )
                            }

                            HorizontalDivider()
                            Text("Video transfer size", style = MaterialTheme.typography.bodyLarge)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                FilterChip(
                                    selected = primaryPc.videoUploadMode != "original",
                                    onClick = { viewModel.setVideoUploadMode(primaryPc.pcId, "proxy_720p") },
                                    label = { Text("Faster 720p copy", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                                )
                                FilterChip(
                                    selected = primaryPc.videoUploadMode == "original",
                                    onClick = { viewModel.setVideoUploadMode(primaryPc.pcId, "original") },
                                    label = { Text("Original video", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                                )
                            }

                            HorizontalDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = onChooseAlbums,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("pc_sync_choose_albums_button")
                                ) {
                                    Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Choose albums", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(
                                    onClick = { viewModel.forgetPc(primaryPc.pcId) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("pc_sync_forget_button")
                                ) {
                                    Icon(Icons.Filled.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Forget", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }

            // 6. PC Companion Setup Guide
            item {
                OutlinedButton(
                    onClick = { showCompanionSetupDialog = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("pc_sync_setup_guide_button")
                ) {
                    Icon(Icons.Filled.Computer, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("How to set up Home PC Companion", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
            }
        }
    }

    // PC Companion Setup Guide Dialog
    if (showCompanionSetupDialog) {
        AlertDialog(
            onDismissRequest = { showCompanionSetupDialog = false },
            title = { Text("Home PC Companion setup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "1. Open the pc-companion folder on your Windows or Linux PC on the same local Wi-Fi.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "2. Start the companion server (run_backend.bat on Windows, or python -m ai_gallery_pc.server).",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "3. Tap Scan QR or Use PIN above and confirm the security code shown on your PC.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Protocol v3 with full 768D semantic embeddings and automatic pipelined batching is negotiated automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = { showCompanionSetupDialog = false }) { Text("Got it") }
            }
        )
    }

    // QR Scanner Dialog
    if (showQrScanner) {
        AlertDialog(
            onDismissRequest = { showQrScanner = false },
            title = { Text("Scan PC pairing QR") },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp)
                        .clip(RoundedCornerShape(14.dp))
                ) {
                    QrCameraScannerPreview(
                        lifecycleOwner = lifecycleOwner,
                        onQrScanned = { raw ->
                            val ok = viewModel.pairFromQrPayload(raw)
                            if (ok) showQrScanner = false
                            ok
                        }
                    )
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showQrScanner = false }) { Text("Cancel") }
            }
        )
    }

    // PIN Pairing Input Dialog
    if (showPinDialog && pinProbe == null) {
        AlertDialog(
            onDismissRequest = { showPinDialog = false },
            title = { Text("Pair with Home PC PIN") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = pinName,
                        onValueChange = { pinName = it },
                        label = { Text("PC name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pinHost,
                        onValueChange = { pinHost = it },
                        label = { Text("Local IP or hostname (e.g. 192.168.1.24)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = pinPort,
                            onValueChange = { pinPort = it.filter(Char::isDigit).take(5) },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = pinCode,
                            onValueChange = { pinCode = it.filter(Char::isDigit).take(6) },
                            label = { Text("6-digit PIN") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            },
            confirmButton = {
                val parsedPort = pinPort.toIntOrNull()
                val validPort = parsedPort != null && parsedPort in 1..65535
                Button(
                    onClick = {
                        val port = parsedPort ?: 8765
                        viewModel.probePinPairing(pinHost.trim(), port, pinCode.trim(), pinName.trim())
                        showPinDialog = false
                    },
                    enabled = pinHost.isNotBlank() && pinCode.length == 6 && validPort
                ) {
                    Text("Verify PC")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPinDialog = false }) { Text("Cancel") }
            }
        )
    }

    // SAS Fingerprint Verification Confirmation Dialog
    pinProbe?.let { probe ->
        AlertDialog(
            onDismissRequest = { viewModel.cancelPinProbe() },
            title = { Text("Confirm security code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Make sure this code matches what is shown on $pinPcName:")
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = probe.sasCode,
                            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                    Text(
                        text = "${probe.host}:${probe.port}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = { viewModel.confirmPinPairing() }) {
                    Text("Codes match, connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.cancelPinProbe() }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SyncCountCard(label: String, count: Int, modifier: Modifier = Modifier) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = modifier
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isCompactWidth = maxWidth < 110.dp
            Column(
                modifier = Modifier.padding(horizontal = if (isCompactWidth) 10.dp else 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "$count",
                    style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = label,
                    style = if (isCompactWidth) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun StageProgressRow(label: String, fraction: Float, reducedMotion: Boolean = false) {
    val clamped = fraction.coerceIn(0f, 1f)
    val smoothFraction by animateFloatAsState(
        targetValue = clamped,
        animationSpec = if (reducedMotion) snap() else tween(260),
        label = "stage_progress_$label"
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "${(clamped * 100).toInt()}%",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false
            )
        }
        LinearProgressIndicator(
            progress = { smoothFraction },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    viewModel: GalleryViewModel,
    onBack: () -> Unit,
    onOpenPcSync: () -> Unit,
    onOpenAlbums: () -> Unit,
    onOpenRecentlyRemoved: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: () -> Unit,
    onManageMediaAccess: () -> Unit,
    onConnectFolder: () -> Unit
) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val modelStatus by viewModel.embeddingModelStatus.collectAsStateWithLifecycle()
    val restorePreview by viewModel.restorePreview.collectAsStateWithLifecycle()
    val pairedPcs by viewModel.pairedPcs.collectAsStateWithLifecycle()
    val mediaAccessLevel by viewModel.mediaAccessLevel.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("settings_back_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                Text(
                    "Settings",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    ) { innerPadding ->
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("settings_list")
        ) {
            // Group 1: PC connection & storage
            item {
                SettingsSectionCard(title = "PC connection & storage") {
                    SettingsRowItem(
                        icon = Icons.Filled.Computer,
                        title = "PC & Sync",
                        subtitle = pairedPcs.firstOrNull()?.pcName ?: "No Home PC paired yet",
                        onClick = onOpenPcSync,
                        testTag = "settings_pc_sync_row"
                    )
                    HorizontalDivider()
                    SettingsRowItem(
                        icon = Icons.Filled.PhotoLibrary,
                        title = "Photo & video access",
                        subtitle = when (mediaAccessLevel) {
                            MediaAccessLevel.FULL -> "All device photos & videos (auto-sync & delete cleanup active)"
                            MediaAccessLevel.LIMITED -> "Limited access — tap to select more or allow all"
                            MediaAccessLevel.DENIED -> "Not granted — tap to allow access"
                        },
                        onClick = onManageMediaAccess,
                        testTag = "settings_media_access_row"
                    )
                    HorizontalDivider()
                    SettingsRowItem(
                        icon = Icons.Filled.CreateNewFolder,
                        title = "Additional connected folders",
                        subtitle = "${prefs.connectedFolderUris.size} extra folder(s) connected — tap to add",
                        onClick = onConnectFolder,
                        testTag = "settings_connect_folder_row"
                    )
                    val sortedFolders = remember(prefs.connectedFolderUris) {
                        prefs.connectedFolderUris.sorted()
                    }
                    if (sortedFolders.isNotEmpty()) {
                        val settingsContext = LocalContext.current
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                        ) {
                            sortedFolders.forEachIndexed { idx, uriStr ->
                                val folderLabel by produceState(
                                    initialValue = uriStr
                                        .substringAfterLast('/')
                                        .substringAfterLast(':')
                                        .ifBlank { "Connected folder" },
                                    key1 = uriStr
                                ) {
                                    value = withContext(Dispatchers.IO) {
                                        SafFolderScanner.resolveFolderLabel(settingsContext, Uri.parse(uriStr))
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(
                                                Icons.Filled.Folder,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = folderLabel,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(
                                            onClick = { viewModel.disconnectConnectedFolder(uriStr) },
                                            modifier = Modifier
                                                .size(48.dp)
                                                .testTag("settings_disconnect_folder_$idx")
                                        ) {
                                            Icon(
                                                Icons.Filled.LinkOff,
                                                contentDescription = "Disconnect $folderLabel",
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Group 2: Albums & privacy
            item {
                SettingsSectionCard(title = "Albums & privacy") {
                    SettingsRowItem(
                        icon = Icons.Filled.Folder,
                        title = "Album PC permissions",
                        subtitle = "Choose which folders your Home PC may analyze",
                        onClick = onOpenAlbums,
                        testTag = "settings_albums_row"
                    )
                    HorizontalDivider()
                    SettingsRowItem(
                        icon = Icons.Filled.DeleteOutline,
                        title = "Recently removed",
                        subtitle = "Restore items hidden from AI Gallery",
                        onClick = onOpenRecentlyRemoved,
                        testTag = "settings_removed_row"
                    )
                }
            }

            // Group 3: Offline search (optional query-only EmbeddingGemma model)
            item {
                SettingsSectionCard(title = "Offline search") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Optional text-only query model (~165 MB)",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "Your PC handles all photo and video analysis. People, dates, places, text, and speech already search instantly offline—download this compact text-only encoder once to also match conceptual queries against your PC's 768D vectors.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        when {
                            modelStatus.isInstalled -> {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        "Ready offline (${modelStatus.installedSizeMb} MB)",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    OutlinedButton(
                                        onClick = { viewModel.removeEmbeddingModel() },
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("settings_remove_model_button")
                                    ) {
                                        Text("Remove pack", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                            modelStatus.isDownloading -> {
                                if (modelStatus.downloadProgress > 0f) {
                                    LinearProgressIndicator(
                                        progress = { modelStatus.downloadProgress.coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                Text(
                                    text = modelStatus.statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("settings_model_progress_text")
                                )
                            }
                            else -> {
                                modelStatus.lastError?.let { errorText ->
                                    Text(
                                        text = errorText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.testTag("settings_model_error_text")
                                    )
                                }
                                OutlinedButton(
                                    onClick = { viewModel.downloadEmbeddingModel() },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("settings_download_model_button")
                                ) {
                                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        if (modelStatus.lastError != null) "Retry download"
                                        else "Download semantic query pack",
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider()
                    SettingsToggleRow(
                        title = "Hide screenshots in search by default",
                        subtitle = "Still shown when you search for \"screenshots\"",
                        checked = prefs.hideScreenshotsDefault,
                        onCheckedChange = { viewModel.setHideScreenshotsDefault(it) },
                        testTag = "settings_hide_screenshots_switch"
                    )
                    SettingsToggleRow(
                        title = "Show technical search details",
                        subtitle = "Display timing and matching diagnostics on search cards",
                        checked = prefs.showTechnicalSearchDetails,
                        onCheckedChange = { viewModel.setShowTechnicalSearchDetails(it) },
                        testTag = "settings_tech_details_switch"
                    )
                }
            }

            // Group 4: Backup & restore
            item {
                SettingsSectionCard(title = "Backup & restore") {
                    SettingsRowItem(
                        icon = Icons.Filled.Backup,
                        title = "Export backup",
                        subtitle = "Save people names, favorites, relationships, corrections, notes, and manual captions",
                        onClick = onExportBackup,
                        testTag = "settings_export_backup_row"
                    )
                    HorizontalDivider()
                    SettingsRowItem(
                        icon = Icons.Filled.Restore,
                        title = "Restore from backup",
                        subtitle = "Preview changes before merging into your library",
                        onClick = onImportBackup,
                        testTag = "settings_import_backup_row"
                    )
                }
            }

            // Group 5: Appearance & accessibility
            item {
                SettingsSectionCard(title = "Appearance & accessibility") {
                    Text("Theme", style = MaterialTheme.typography.titleSmall)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AppThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = prefs.themeMode == mode,
                                onClick = { viewModel.setThemeMode(mode) },
                                label = {
                                    Text(
                                        when (mode) {
                                            AppThemeMode.SYSTEM -> "System"
                                            AppThemeMode.LIGHT -> "Light"
                                            AppThemeMode.DARK -> "Dark"
                                        },
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            )
                        }
                    }
                    HorizontalDivider()
                    SettingsToggleRow(
                        title = "Large thumbnails",
                        subtitle = "Use a 2-column grid for easier scanning",
                        checked = prefs.largeThumbnailsEnabled,
                        onCheckedChange = { viewModel.setLargeThumbnails(it) },
                        testTag = "settings_large_thumbs_switch"
                    )
                    SettingsToggleRow(
                        title = "Show video captions by default",
                        subtitle = "Display spoken transcripts during video playback",
                        checked = prefs.captionsEnabledDefault,
                        onCheckedChange = { viewModel.setCaptionsDefault(it) },
                        testTag = "settings_captions_default_switch"
                    )
                    SettingsToggleRow(
                        title = "Reduce motion",
                        subtitle = "Minimize visual transitions",
                        checked = prefs.reducedMotionEnabled,
                        onCheckedChange = { viewModel.setReducedMotion(it) },
                        testTag = "settings_reduced_motion_switch"
                    )
                }
            }
        }
    }

    // Backup Restore Preview Dialog
    restorePreview?.let { preview ->
        AlertDialog(
            onDismissRequest = { viewModel.clearRestorePreview() },
            title = { Text("Preview backup restore") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("People records: ${preview.peopleCount}")
                    Text("Memory notes: ${preview.notesLinkedCount + preview.notesWaitingForOriginals}")
                    Text("Face corrections: ${preview.correctionsLinkedCount + preview.correctionsWaitingForOriginals}")
                    Text("Protected captions: ${preview.captionsLinkedCount + preview.captionsWaitingForOriginals}")
                    Text(
                        text = "Newer local edits and tombstones will be preserved automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.applyRestorePreview() },
                    modifier = Modifier.testTag("settings_confirm_restore_button")
                ) {
                    Text("Restore")
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.clearRestorePreview() }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Card(
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SettingsRowItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
@Composable
private fun QrCameraScannerPreview(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    onQrScanned: (String) -> Boolean
) {
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val scanner = remember { BarcodeScanning.getClient() }
    val handled = remember { AtomicBoolean(false) }
    val disposed = remember { AtomicBoolean(false) }
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            try {
                boundProvider?.unbindAll()
            } catch (_: Exception) {
            }
            boundProvider = null
            cameraExecutor.execute {
                try {
                    scanner.close()
                } catch (_: Exception) {
                }
            }
            cameraExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                if (disposed.get()) return@addListener
                try {
                    val provider = future.get()
                    if (disposed.get()) return@addListener
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                        val mediaImage = imageProxy.image
                        if (mediaImage != null && !handled.get() && !disposed.get()) {
                            try {
                                val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                                scanner.process(input)
                                    .addOnSuccessListener { barcodes ->
                                        val raw = barcodes.firstOrNull()?.rawValue
                                        if (!raw.isNullOrBlank() && !disposed.get() && handled.compareAndSet(false, true)) {
                                            if (!onQrScanned(raw)) {
                                                handled.set(false)
                                            }
                                        }
                                    }
                                    .addOnCompleteListener { imageProxy.close() }
                            } catch (_: Exception) {
                                imageProxy.close()
                            }
                        } else {
                            imageProxy.close()
                        }
                    }
                    provider.unbindAll()
                    provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    boundProvider = provider
                } catch (_: Exception) {
                }
            }, ContextCompat.getMainExecutor(ctx))
            previewView
        },
        modifier = Modifier.fillMaxSize()
    )
}
