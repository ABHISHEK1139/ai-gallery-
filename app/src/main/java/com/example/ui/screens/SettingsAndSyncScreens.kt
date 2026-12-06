package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Environment
import android.os.StatFs
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.ai.EmbeddingModelStatus
import com.example.data.RestorePreview
import com.example.data.db.PairedPcEntity
import com.example.data.prefs.OperatingMode
import com.example.data.prefs.UserPreferences
import com.example.domain.LibraryQualityCounts
import com.example.domain.SettingsConflictGuard
import com.example.sync.PcCompanionScriptGenerator
import com.example.sync.PinCertificateProbe
import com.example.ui.SyncUiState
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    preferences: UserPreferences,
    libraryCount: Int,
    pickerGrantCount: Int,
    embeddedMediaCount: Int,
    qualityCounts: LibraryQualityCounts = LibraryQualityCounts(),
    modeTransitionNotice: String? = null,
    embeddingModelStatus: EmbeddingModelStatus,
    pairedPcs: List<PairedPcEntity>,
    syncState: SyncUiState,
    isLocalIndexingRunning: Boolean = false,
    restorePreview: RestorePreview?,
    onBack: () -> Unit,
    onSelectMode: (OperatingMode) -> Unit,
    onDismissModeTransitionNotice: () -> Unit = {},
    onToggleEasyView: () -> Unit,
    onTogglePauseLocalIndexing: () -> Unit = {},
    onToggleVisual: (Boolean) -> Unit,
    onToggleFaces: (Boolean) -> Unit,
    onAnalyzePendingNow: () -> Unit,
    onDownloadEmbeddingModel: () -> Unit,
    onRemoveEmbeddingModel: () -> Unit,
    onOpenPairPc: () -> Unit,
    onTriggerSync: (PairedPcEntity) -> Unit,
    onRetryProxyTransfer: (PairedPcEntity) -> Unit = onTriggerSync,
    onSendOriginalForProxyFailures: (PairedPcEntity, Set<String>) -> Unit = { _, _ -> },
    onDismissProxyFailures: () -> Unit = {},
    onPauseSync: () -> Unit,
    onUpdateAutoSync: (PairedPcEntity, Boolean) -> Unit,
    onUpdateVideoMode: (PairedPcEntity, String) -> Unit,
    onForgetPc: (String) -> Unit,
    onExportBackupJson: suspend () -> String,
    onPreviewRestoreJson: (String) -> Unit,
    onApplyRestore: () -> Unit,
    onDismissRestore: () -> Unit,
    onAddMorePhotos: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val freeSpaceGb = remember {
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            (stat.availableBytes / (1024.0 * 1024.0 * 1024.0))
        } catch (_: Exception) {
            0.0
        }
    }

    var fileIoError by remember { mutableStateOf<String?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val json = onExportBackupJson()
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(json.toByteArray(Charsets.UTF_8))
                        } ?: throw IllegalStateException("Could not open backup destination.")
                    }
                } catch (e: Exception) {
                    fileIoError = "Backup export failed: ${e.localizedMessage ?: "unable to write file."}"
                }
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val raw = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    }
                    if (!raw.isNullOrBlank()) {
                        onPreviewRestoreJson(raw)
                    } else {
                        fileIoError = "Selected backup file is empty or unreadable."
                    }
                } catch (e: Exception) {
                    fileIoError = "Could not read backup file: ${e.localizedMessage ?: "unknown error."}"
                }
            }
        }
    }

    val exportPcScriptLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/x-python")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val script = PcCompanionScriptGenerator.generateRunnablePythonServer(context)
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(script.toByteArray(Charsets.UTF_8))
                        } ?: throw IllegalStateException("Could not open script destination.")
                    }
                } catch (e: Exception) {
                    fileIoError = "Could not save PC companion script: ${e.localizedMessage ?: "unable to write file."}"
                }
            }
        }
    }

    fileIoError?.let { errMsg ->
        AlertDialog(
            onDismissRequest = { fileIoError = null },
            title = { Text("File Operation Failed") },
            text = { Text(errMsg) },
            confirmButton = {
                TextButton(onClick = { fileIoError = null }) { Text("OK") }
            }
        )
    }

    var architectureTab by remember { mutableIntStateOf(0) }
    var showArchitectureDetails by remember { mutableStateOf(false) }
    var showDeleteOptionalPackDialog by remember { mutableStateOf(false) }
    var showPcSetupGuideDialog by remember { mutableStateOf(false) }

    val orderedModes = remember {
        listOf(OperatingMode.PHONE_ONLY, OperatingMode.HYBRID, OperatingMode.PC_ASSISTED)
    }

    val networkStatus = remember(preferences.operatingMode, embeddingModelStatus.isInstalled, embeddingModelStatus.isDownloading) {
        SettingsConflictGuard.checkNetwork(context)
    }
    val conflictState = remember(
        preferences.operatingMode,
        networkStatus,
        embeddingModelStatus.isInstalled,
        embeddingModelStatus.isDownloading,
        pairedPcs
    ) {
        SettingsConflictGuard.resolve(
            mode = preferences.operatingMode,
            network = networkStatus,
            isOptionalPackInstalled = embeddingModelStatus.isInstalled,
            isOptionalPackDownloading = embeddingModelStatus.isDownloading,
            pairedPcs = pairedPcs
        )
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("settings_screen"),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Clean Library Header Card
            item {
                val heroGradient = Brush.linearGradient(
                    colors = listOf(
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.secondaryContainer
                    )
                )
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .background(heroGradient)
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "$libraryCount Memories",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val folderHint = if (preferences.connectedFolderUris.isNotEmpty()) {
                                "${preferences.connectedFolderUris.size} folder(s) · "
                            } else ""
                            Text(
                                text = "${folderHint}100% private · ${"%.1f".format(freeSpaceGb)} GB free",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.82f)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onAddMorePhotos,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Filled.AddPhotoAlternate, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            // 2. Clean Smart Search Card (Simple Mode + Optional Pack)
            item {
                OutlinedCard(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ),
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
                            SettingsIconBadge(
                                icon = Icons.Filled.AutoAwesome,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Smart Search",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Choose where photos are organized",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // 3-way Mode Selector
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            orderedModes.forEachIndexed { index, mode ->
                                val shortLabel = when (mode) {
                                    OperatingMode.PHONE_ONLY -> "Phone"
                                    OperatingMode.HYBRID -> "Hybrid"
                                    OperatingMode.PC_ASSISTED -> "PC First"
                                }
                                SegmentedButton(
                                    selected = preferences.operatingMode == mode,
                                    onClick = { onSelectMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(index, orderedModes.size),
                                    modifier = Modifier.testTag("mode_option_${mode.key}")
                                ) {
                                    Text(
                                        text = shortLabel,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }

                        Text(
                            text = preferences.operatingMode.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        // Post-Setup Mode Transition Notice (only appears right after changing mode)
                        modeTransitionNotice?.let { notice ->
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("mode_transition_notice")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = notice,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(onClick = onDismissModeTransitionNotice) {
                                        Text("OK")
                                    }
                                }
                            }
                        }

                        // Compact Quality Strip (only shown once the user has photos)
                        if (libraryCount > 0) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                QualityTierBadge(
                                    label = "PC HD",
                                    count = qualityCounts.pcHdCount,
                                    highlighted = qualityCounts.pcHdCount > 0,
                                    modifier = Modifier.weight(1f)
                                )
                                QualityTierBadge(
                                    label = "On Phone",
                                    count = qualityCounts.mobileDraftCount,
                                    highlighted = false,
                                    modifier = Modifier.weight(1f)
                                )
                                QualityTierBadge(
                                    label = "Waiting",
                                    count = qualityCounts.pendingCount,
                                    highlighted = false,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        // Clean 1-row Optional Enhanced Search Pack (Official Google Online Download Only)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Enhanced Search Pack",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (embeddingModelStatus.isInstalled) {
                                        "Installed · ${embeddingModelStatus.installedSizeMb} MB"
                                    } else {
                                        "Official Google download · ~485 MB"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            if (!embeddingModelStatus.isDownloading) {
                                if (embeddingModelStatus.isInstalled) {
                                    OutlinedButton(
                                        enabled = conflictState.canDeleteOptionalPack,
                                        onClick = { showDeleteOptionalPackDialog = true },
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                        modifier = Modifier.testTag("delete_embeddinggemma_button")
                                    ) {
                                        Text("Delete", maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    FilledTonalButton(
                                        enabled = conflictState.canDownloadOptionalPackOnline,
                                        onClick = onDownloadEmbeddingModel,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                        modifier = Modifier.testTag("download_embeddinggemma_button")
                                    ) {
                                        Icon(Icons.Filled.Download, null, Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Download", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }

                        if (embeddingModelStatus.isDownloading) {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = embeddingModelStatus.statusMessage,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                LinearProgressIndicator(
                                    progress = { embeddingModelStatus.downloadProgress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        } else {
                            conflictState.onlineDownloadBlockedReason?.let {
                                Text(
                                    text = "Offline — connect to Wi-Fi to download from Google.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            conflictState.wifiWarningForDownload?.let {
                                Text(
                                    text = "On mobile data — Wi-Fi recommended (~485 MB).",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary
                                )
                            }
                        }

                        if (qualityCounts.pendingCount > 0 && !isLocalIndexingRunning && !preferences.localIndexingPaused) {
                            FilledTonalButton(
                                onClick = onAnalyzePendingNow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Filled.PlayArrow, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Analyze ${qualityCounts.pendingCount} Waiting Items", maxLines = 1, softWrap = false)
                            }
                        }

                        // Paused PC notice when user switched to Phone Only after pairing a PC
                        conflictState.pcPausedInPhoneOnlyNotice?.let {
                            Text(
                                text = "Home PC sync is paused in Phone mode.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // 3. Clean Home PC Card (ONLY visible in Hybrid & PC First modes!)
            if (conflictState.showPcCompanionSection) {
                item {
                    OutlinedCard(
                        shape = RoundedCornerShape(24.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        colors = CardDefaults.outlinedCardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ),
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
                                SettingsIconBadge(
                                    icon = Icons.Filled.Computer,
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Home PC",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Upgrades captions, video subtitles & faces over local Wi-Fi.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            if (pairedPcs.isEmpty()) {
                                ResponsiveActionPair(
                                    first = { btnMod ->
                                        Button(
                                            onClick = onOpenPairPc,
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                            modifier = btnMod.testTag("settings_pair_pc_button")
                                        ) {
                                            Icon(Icons.Filled.QrCodeScanner, null, Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = "Pair PC",
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    },
                                    second = { btnMod ->
                                        OutlinedButton(
                                            onClick = { showPcSetupGuideDialog = true },
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                            modifier = btnMod.testTag("pc_setup_guide_button")
                                        ) {
                                            Text(
                                                text = "Setup Guide",
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                )
                            } else {
                                pairedPcs.forEach { pc ->
                                    if (pc.certMismatchBlocked) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.errorContainer,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Icon(
                                                    Icons.Filled.Warning,
                                                    null,
                                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Spacer(Modifier.width(8.dp))
                                                Text(
                                                    text = "PC security changed. Re-pair before syncing.",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onErrorContainer
                                                )
                                            }
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = pc.pcName,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                text = if (pc.lastSyncUtc != null) {
                                                    "Last synced ${pc.lastSyncedCount} items"
                                                } else "Ready to sync over Wi-Fi",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        TextButton(onClick = { onForgetPc(pc.pcId) }) {
                                            Text("Forget")
                                        }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Auto-sync while charging",
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Switch(
                                            enabled = !pc.certMismatchBlocked,
                                            checked = pc.autoSyncWhileCharging && !pc.certMismatchBlocked,
                                            onCheckedChange = { onUpdateAutoSync(pc, it) }
                                        )
                                    }

                                    if (syncState.isSyncing && syncState.progress != null) {
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(syncState.progress.phaseLabel, style = MaterialTheme.typography.labelMedium)
                                            LinearProgressIndicator(
                                                progress = {
                                                    ((syncState.progress.transferFraction + syncState.progress.processingFraction) / 2f)
                                                        .coerceIn(0f, 1f)
                                                },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }

                                    if (syncState.proxyFailures.isNotEmpty() && syncState.proxyFailurePcId == pc.pcId) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.errorContainer,
                                            shape = RoundedCornerShape(14.dp),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Text(
                                                    text = "720p smaller transfer failed for ${syncState.proxyFailures.size} video(s)",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                Text(
                                                    text = syncState.proxyFailures.take(2).joinToString(", ") { it.displayName } +
                                                        " — paused instead of uploading full originals automatically.",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onErrorContainer
                                                )
                                                ResponsiveActionPair(
                                                    first = { m ->
                                                        Button(
                                                            onClick = { onRetryProxyTransfer(pc) },
                                                            modifier = m.testTag("retry_proxy_transfer_button")
                                                        ) {
                                                            Text("Retry smaller transfer", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        }
                                                    },
                                                    second = { m ->
                                                        OutlinedButton(
                                                            onClick = {
                                                                val hashes = syncState.proxyFailures.map { it.fileHash }.toSet()
                                                                onSendOriginalForProxyFailures(pc, hashes)
                                                            },
                                                            modifier = m.testTag("send_original_override_button")
                                                        ) {
                                                            Text("Send original", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        }
                                                    }
                                                )
                                                TextButton(
                                                    onClick = onDismissProxyFailures,
                                                    modifier = Modifier.align(Alignment.End)
                                                ) {
                                                    Text("Dismiss")
                                                }
                                            }
                                        }
                                    }

                                    ResponsiveActionPair(
                                        first = { btnMod ->
                                            Button(
                                                enabled = !syncState.isSyncing && !pc.certMismatchBlocked,
                                                onClick = { onTriggerSync(pc) },
                                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                                modifier = btnMod.testTag("sync_now_button")
                                            ) {
                                                Icon(Icons.Filled.Sync, null, Modifier.size(18.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text(
                                                    text = "Sync Now",
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        },
                                        second = { btnMod ->
                                            if (syncState.isSyncing) {
                                                OutlinedButton(
                                                    onClick = onPauseSync,
                                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                                    modifier = btnMod
                                                ) {
                                                    Text("Pause", maxLines = 1, softWrap = false)
                                                }
                                            } else {
                                                OutlinedButton(
                                                    onClick = { showPcSetupGuideDialog = true },
                                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                                    modifier = btnMod.testTag("pc_setup_guide_button")
                                                ) {
                                                    Text("Setup Guide", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. Clean Display & Backup Group
            item {
                OutlinedCard(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleEasyView() }
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            SettingsIconBadge(
                                icon = Icons.Filled.ViewAgenda,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                iconTint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Large Layout",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Bigger photos & easier buttons",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = preferences.easyViewEnabled,
                                onCheckedChange = { onToggleEasyView() },
                                modifier = Modifier.testTag("settings_easy_view_switch")
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )

                        // Pause Local Indexing toggle (saves battery & keeps phone smooth while in active use)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onTogglePauseLocalIndexing() }
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            SettingsIconBadge(
                                icon = Icons.Filled.PauseCircle,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                iconTint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Pause Local Indexing",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (preferences.localIndexingPaused) {
                                        "Paused — turn off to resume organizing photos"
                                    } else {
                                        "Pause phone AI work while using your phone"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = preferences.localIndexingPaused,
                                onCheckedChange = { onTogglePauseLocalIndexing() },
                                modifier = Modifier.testTag("settings_pause_local_indexing_switch")
                            )
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(horizontal = 18.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                SettingsIconBadge(
                                    icon = Icons.Filled.Security,
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Backup & Restore",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "Save people names & memory notes",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            ResponsiveActionPair(
                                first = { btnMod ->
                                    FilledTonalButton(
                                        onClick = { exportLauncher.launch("ai_gallery_people_notes_backup.json") },
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                        modifier = btnMod.testTag("export_backup_button")
                                    ) {
                                        Icon(Icons.Filled.Backup, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Back Up", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                },
                                second = { btnMod ->
                                    OutlinedButton(
                                        onClick = { importLauncher.launch(arrayOf("application/json", "text/plain")) },
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                                        modifier = btnMod.testTag("restore_backup_button")
                                    ) {
                                        Icon(Icons.Filled.Restore, null, Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Restore", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // 5. Collapsed Advanced & Technical Details Drawer (Hidden by default so normal users see ZERO jargon)
            item {
                OutlinedCard(
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showArchitectureDetails = !showArchitectureDetails }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Tune,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = "Advanced & AI Details",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            Icon(
                                imageVector = if (showArchitectureDetails) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = if (showArchitectureDetails) "Collapse" else "Expand"
                            )
                        }

                        AnimatedVisibility(visible = showArchitectureDetails) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = "RAM: ~${embeddingModelStatus.deviceRamGb} GB · Indexed: $embeddedMediaCount/$libraryCount · Folders: ${preferences.connectedFolderUris.size}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )

                                // Power-user actions tucked cleanly inside Advanced (full-width so labels never collapse)
                                OutlinedButton(
                                    onClick = { exportPcScriptLauncher.launch("ai_gallery_pc_companion.py") },
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("export_pc_script_button")
                                ) {
                                    Text("Export Home PC App", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }

                                OutlinedButton(
                                    onClick = onAnalyzePendingNow,
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Filled.PlayArrow, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Re-run Offline Indexing", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }

                                if (conflictState.showPcCompanionSection && pairedPcs.isNotEmpty()) {
                                    pairedPcs.forEach { pc ->
                                        val modeTitle = if (pairedPcs.size > 1) {
                                            "PC Video Transfer Mode (${pc.pcName})"
                                        } else {
                                            "PC Video Transfer Mode"
                                        }
                                        Text(
                                            text = modeTitle,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                            SegmentedButton(
                                                selected = pc.videoUploadMode == "original",
                                                onClick = { onUpdateVideoMode(pc, "original") },
                                                shape = SegmentedButtonDefaults.itemShape(0, 2)
                                            ) {
                                                Text("Original", style = MaterialTheme.typography.labelMedium)
                                            }
                                            SegmentedButton(
                                                selected = pc.videoUploadMode == "proxy_720p",
                                                onClick = { onUpdateVideoMode(pc, "proxy_720p") },
                                                shape = SegmentedButtonDefaults.itemShape(1, 2)
                                            ) {
                                                Text("720p Proxy", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                    }
                                }

                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                                TabRow(
                                    selectedTabIndex = architectureTab,
                                    containerColor = MaterialTheme.colorScheme.surface
                                ) {
                                    Tab(
                                        selected = architectureTab == 0,
                                        onClick = { architectureTab = 0 },
                                        text = { Text("Phone", style = MaterialTheme.typography.labelMedium) },
                                        modifier = Modifier.testTag("ai_tab_phone")
                                    )
                                    Tab(
                                        selected = architectureTab == 1,
                                        onClick = { architectureTab = 1 },
                                        text = { Text("PC", style = MaterialTheme.typography.labelMedium) },
                                        modifier = Modifier.testTag("ai_tab_pc")
                                    )
                                    Tab(
                                        selected = architectureTab == 2,
                                        onClick = { architectureTab = 2 },
                                        text = { Text("Sync", style = MaterialTheme.typography.labelMedium) },
                                        modifier = Modifier.testTag("ai_tab_sync")
                                    )
                                }

                                Column(
                                    modifier = Modifier.padding(bottom = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    when (architectureTab) {
                                        0 -> {
                                            AiRoleRow("Core AI (Always On)", "ML Kit Latin + Devanagari OCR, Face/Smile clustering, Scene tags, NOAA Solar & SQLite FTS.")
                                            AiRoleRow("Optional Pack (~485 MB)", "EmbeddingGemma 2 740M (LiteRT-LM) for offline cross-language semantic search.")
                                        }
                                        1 -> {
                                            AiRoleRow("google/embeddinggemma-2", "Shared multimodal vector space matching Android's revision.")
                                            AiRoleRow("Faster-Whisper (Large-v3-Turbo GPU / Small CPU)", "Timestamped Hindi, Hinglish & English video subtitles.")
                                            AiRoleRow("PaddleOCR (English + Hindi)", "Local bill, receipt, and signboard text extraction.")
                                        }
                                        else -> {
                                            AiRoleRow("Local Wi-Fi Only", "mDNS discovery + TLS SHA-256 pinning. Zero cloud.")
                                            AiRoleRow("Upgrade-Only Rule", "Phone Drafts upgrade to PC HD; switching to Phone Only never downgrades PC HD.")
                                            AiRoleRow("User Edits Protected", "People names, face locks & memory notes always survive upgrades.")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    // Restore Preview Dialog (linked vs waiting-for-originals counts BEFORE applying)
    if (restorePreview != null) {
        AlertDialog(
            onDismissRequest = onDismissRestore,
            title = { Text("Preview Restore (v${restorePreview.formatVersion})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("• People profiles to restore: ${restorePreview.peopleCount}")
                    Text("• Memory notes linked to local photos: ${restorePreview.notesLinkedCount}")
                    Text("• Notes waiting for originals: ${restorePreview.notesWaitingForOriginals}")
                    Text("• Face corrections linked: ${restorePreview.correctionsLinkedCount}")
                    Text("• Face corrections waiting: ${restorePreview.correctionsWaitingForOriginals}")
                    if (restorePreview.captionsLinkedCount > 0 || restorePreview.captionsWaitingForOriginals > 0) {
                        Text("• Spoken captions linked: ${restorePreview.captionsLinkedCount}")
                        Text("• Spoken captions waiting: ${restorePreview.captionsWaitingForOriginals}")
                    }
                    Text(
                        text = "Newer local edits and cleared notes on this phone are always preserved.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = onApplyRestore) { Text("Apply Restore") }
            },
            dismissButton = {
                TextButton(onClick = onDismissRestore) { Text("Cancel") }
            }
        )
    }

    // Confirmation dialog for deleting optional EmbeddingGemma 2 740M pack (Core AI remains protected!)
    if (showDeleteOptionalPackDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteOptionalPackDialog = false },
            title = { Text("Delete Optional 740M Pack?") },
            text = {
                Text(
                    text = "This removes embeddinggemma-2-740m.litertlm (~${embeddingModelStatus.installedSizeMb.coerceAtLeast(485)} MB) to free phone storage.\n\nYour Core Phone AI (OCR bills/signboards, face & smile grouping, scene tags, FTS search) and any PC-synced search vectors stay intact, and you can re-install this pack anytime."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteOptionalPackDialog = false
                        onRemoveEmbeddingModel()
                    }
                ) {
                    Text("Delete Optional Pack")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteOptionalPackDialog = false }) {
                    Text("Keep")
                }
            }
        )
    }

    // Complete Home PC Companion Installation & Setup Guide Dialog
    if (showPcSetupGuideDialog) {
        AlertDialog(
            onDismissRequest = { showPcSetupGuideDialog = false },
            title = { Text("Home PC Setup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "1. Tap Export PC App and copy ai_gallery_pc_companion.py to your Windows, Mac, or Linux PC.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "2. Run: python ai_gallery_pc_companion.py\nIt sets up its own private environment automatically (no manual pip commands) and opens the PC Dashboard in your browser.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = "3. In the PC Dashboard, click Install Recommended (~4 GB) or pick individual AI models, and click + Add Phone for yourself, your sister, or your mom (every phone stays private & isolated).",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPcSetupGuideDialog = false
                        exportPcScriptLauncher.launch("ai_gallery_pc_companion.py")
                    }
                ) {
                    Text("Export PC App", maxLines = 1, softWrap = false)
                }
            },
            dismissButton = {
                TextButton(onClick = { showPcSetupGuideDialog = false }) {
                    Text("Close", maxLines = 1, softWrap = false)
                }
            }
        )
    }
}

@Composable
private fun HeroMetricPill(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SettingsIconBadge(
    icon: ImageVector,
    containerColor: androidx.compose.ui.graphics.Color,
    iconTint: androidx.compose.ui.graphics.Color
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun AiRoleRow(
    model: String,
    role: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = model,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = role,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
fun PcPairingScreen(
    syncState: SyncUiState,
    onBack: () -> Unit,
    onStartDiscovery: () -> Unit,
    onStopDiscovery: () -> Unit,
    onSubmitQrPayload: (String) -> Boolean,
    onProbePinCertificate: (host: String, port: Int, pin: String) -> Unit,
    onConfirmPinPairing: (PinCertificateProbe, String) -> Unit,
    onDismissPinProbe: () -> Unit,
    onPostPairingConsent: (PairedPcEntity, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var manualQrText by remember { mutableStateOf("") }
    var pinHost by remember { mutableStateOf("") }
    var pinPort by remember { mutableStateOf("8765") }
    var pinCode by remember { mutableStateOf("") }
    var pcNickname by remember { mutableStateOf("Family-PC") }

    var hasCameraPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPerm = granted }

    LaunchedEffect(Unit) { onStartDiscovery() }
    DisposableEffect(Unit) { onDispose { onStopDiscovery() } }

    Column(
        modifier = modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
            }
            Text("Pair with Windows PC", style = MaterialTheme.typography.titleLarge)
        }

        // Local mDNS discovery strip
        if (syncState.discoveredHosts.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("Found on your Wi-Fi:", style = MaterialTheme.typography.labelLarge)
                    syncState.discoveredHosts.forEach { host ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    pinHost = host.host
                                    pinPort = host.port.toString()
                                    pcNickname = host.serviceName
                                    selectedTab = 1
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Computer, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("${host.serviceName} (${host.host}:${host.port})")
                        }
                    }
                }
            }
        }

        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Scan QR Code") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("6-Digit PIN") })
        }

        if (selectedTab == 0) {
            if (hasCameraPerm) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                ) {
                    QrCameraScannerPreview(
                        lifecycleOwner = lifecycleOwner,
                        onQrScanned = { raw -> onSubmitQrPayload(raw) }
                    )
                }
            } else {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Scan QR shown in AI Gallery PC Helper", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "QR pairing automatically locks the encrypted TLS certificate fingerprint so your photos never travel unencrypted on shared Wi-Fi.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { cameraPermLauncher.launch(Manifest.permission.CAMERA) }) {
                            Text("Enable Camera for QR")
                        }
                    }
                }
            }

            OutlinedTextField(
                value = manualQrText,
                onValueChange = { manualQrText = it },
                label = { Text("Or paste QR pairing code") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                enabled = manualQrText.isNotBlank(),
                onClick = { onSubmitQrPayload(manualQrText) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("submit_manual_qr_button")
            ) {
                Text("Pair Using Code")
            }
        } else {
            OutlinedTextField(
                value = pcNickname,
                onValueChange = { pcNickname = it },
                label = { Text("PC Name (e.g. Family-PC)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pinHost,
                    onValueChange = { pinHost = it },
                    label = { Text("PC IP Address (e.g. 192.168.1.12)") },
                    singleLine = true,
                    modifier = Modifier.weight(2f)
                )
                OutlinedTextField(
                    value = pinPort,
                    onValueChange = { pinPort = it },
                    label = { Text("Port") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }
            OutlinedTextField(
                value = pinCode,
                onValueChange = { pinCode = it.filter { ch -> ch.isDigit() }.take(6) },
                label = { Text("6-Digit PIN shown on PC") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            syncState.pinProbeError?.let { err ->
                Text(text = err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                enabled = pinHost.isNotBlank() && pinCode.length == 6,
                onClick = { onProbePinCertificate(pinHost, pinPort.toIntOrNull() ?: 8765, pinCode) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("verify_pin_cert_button")
            ) {
                Text("Verify PC Certificate & Pair")
            }
        }
    }

    // First-Contact PIN Certificate SAS Confirmation Dialog
    syncState.pendingPinProbe?.let { probe ->
        AlertDialog(
            onDismissRequest = onDismissPinProbe,
            title = { Text("Verify Security Code on PC") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Check that this exact 8-character security code is shown in your Windows PC Helper window:")
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = probe.sasCode,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                    Text(
                        text = "Certificate SHA-256: ${probe.certSha256Hex.take(24)}...",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmPinPairing(probe, pcNickname) }) {
                    Text("Codes Match — Trust PC")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissPinProbe) { Text("Cancel") }
            }
        )
    }

    // Separate Post-Pairing Auto-Sync Consent Dialog (Pairing NEVER auto-enables background uploads!)
    syncState.postPairingConsentPc?.let { pairedPc ->
        AlertDialog(
            onDismissRequest = { onPostPairingConsent(pairedPc, false) },
            title = { Text("Paired with ${pairedPc.pcName}") },
            text = {
                Text(
                    "Automatically process new photos on ${pairedPc.pcName} while charging? You can change or pause this anytime in Settings."
                )
            },
            confirmButton = {
                Button(onClick = {
                    onPostPairingConsent(pairedPc, true)
                    onBack()
                }) {
                    Text("Yes, While Charging")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    onPostPairingConsent(pairedPc, false)
                    onBack()
                }) {
                    Text("Only When I Tap Sync")
                }
            }
        )
    }
}

@Composable
private fun QrCameraScannerPreview(
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    onQrScanned: (String) -> Boolean
) {
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val scanner = remember { BarcodeScanning.getClient() }
    var handled by remember { mutableStateOf(false) }
    var disposed by remember { mutableStateOf(false) }
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            disposed = true
            try {
                boundProvider?.unbindAll()
            } catch (_: Exception) {
            }
            boundProvider = null
            cameraExecutor.shutdown()
            try {
                scanner.close()
            } catch (_: Exception) {
            }
        }
    }

    AndroidView(
        factory = { ctx ->
            val previewView = PreviewView(ctx)
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                if (disposed) return@addListener
                try {
                    val provider = future.get()
                    if (disposed) return@addListener
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                        val mediaImage = imageProxy.image
                        if (mediaImage != null && !handled && !disposed) {
                            try {
                                val input = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                                scanner.process(input)
                                    .addOnSuccessListener { barcodes ->
                                        val raw = barcodes.firstOrNull()?.rawValue
                                        if (!raw.isNullOrBlank() && !handled && !disposed) {
                                            handled = onQrScanned(raw)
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

@Composable
private fun QualityTierBadge(
    label: String,
    count: Int,
    highlighted: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (highlighted) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
        },
        shape = RoundedCornerShape(10.dp),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = if (highlighted) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlighted) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ResponsiveActionPair(
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val stackVertically = maxWidth < 340.dp || fontScale > 1.12f
        if (stackVertically) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        }
    }
}


