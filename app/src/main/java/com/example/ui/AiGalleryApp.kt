package com.example.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.media.MediaAccessLevel
import com.example.media.MediaLibrarySyncManager
import com.example.search.AndroidSpeechRecognitionEngine
import com.example.search.VoiceRecognitionEngine
import com.example.search.VoiceSearchController
import com.example.ui.components.FloatingVoiceSearchButton
import com.example.ui.components.VoiceSearchLiveSheet
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Collections
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.db.TimelineMediaItem
import com.example.sync.PcConnectionUiState
import com.example.ui.screens.AlbumDetailScreen
import com.example.ui.screens.AlbumsScreen
import com.example.ui.screens.FaceClusterManagerScreen
import com.example.ui.screens.FaceReviewQueueScreen
import com.example.ui.screens.MediaViewerScreen
import com.example.ui.screens.PcSyncControlCenterScreen
import com.example.ui.screens.PeopleScreen
import com.example.ui.screens.PersonDetailScreen
import com.example.ui.screens.PhotosScreen
import com.example.ui.screens.RecentlyRemovedScreen
import com.example.ui.screens.SearchScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.AiGalleryTheme
import com.example.ui.theme.LocalGallerySemanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class PrimaryTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
) {
    PHOTOS("Photos", Icons.Filled.Collections, Icons.Outlined.Collections, "tab_photos"),
    SEARCH("Search", Icons.Filled.Search, Icons.Outlined.Search, "tab_search"),
    PEOPLE("People", Icons.Filled.People, Icons.Outlined.People, "tab_people"),
    ALBUMS("Albums", Icons.Filled.Folder, Icons.Outlined.Folder, "tab_albums")
}

sealed interface AppDestination {
    data object RootTabs : AppDestination
    data class AlbumDetail(val volumeName: String, val bucketId: String, val albumName: String) : AppDestination
    data class PersonDetail(val personId: Long) : AppDestination
    data class FaceReviewQueue(val initialPersonId: Long? = null) : AppDestination
    data class FaceClusterManager(val initialPersonId: Long? = null) : AppDestination
    data class MediaViewer(
        val items: List<TimelineMediaItem>,
        val initialIndex: Int,
        val initialTimestampSec: Double? = null
    ) : AppDestination
    data object PcSyncCenter : AppDestination
    data object Settings : AppDestination
    data object RecentlyRemoved : AppDestination
}

@Composable
fun AiGalleryApp(
    viewModel: GalleryViewModel = viewModel(),
    voiceEngineFactory: ((Context) -> VoiceRecognitionEngine)? = null
) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val syncCounts by viewModel.syncCounts.collectAsStateWithLifecycle()
    val pcSyncUi by viewModel.pcSyncUi.collectAsStateWithLifecycle()
    val snackbarNote by viewModel.snackbar.collectAsStateWithLifecycle()
    val selectedUris by viewModel.selectedUris.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()

    AiGalleryTheme(themeMode = prefs.themeMode) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val snackbarHostState = remember { SnackbarHostState() }

        val activeTab by viewModel.activeTab.collectAsStateWithLifecycle()
        val backStack by viewModel.backStack.collectAsStateWithLifecycle()
        var voiceAlternates by remember { mutableStateOf<List<String>>(emptyList()) }
        val currentDestination = backStack.lastOrNull() ?: AppDestination.RootTabs

        // Open Android share sheet whenever a video moment clip finishes exporting
        LaunchedEffect(viewModel) {
            viewModel.exportedClipShareUri.collect { clipUri ->
                runCatching {
                    val shareIntent = viewModel.clipExporter.buildShareIntent(clipUri, "video/mp4")
                    context.startActivity(Intent.createChooser(shareIntent, "Share video clip"))
                }.onFailure {
                    viewModel.showMessage("Clip saved, but could not open share sheet")
                }
            }
        }

        val voiceController = remember(context, voiceEngineFactory) {
            val engine = voiceEngineFactory?.invoke(context)
                ?: AndroidSpeechRecognitionEngine(context.applicationContext)
            VoiceSearchController(
                engine = engine,
                onPartialQuery = { partial ->
                    viewModel.updateSearchQuery(partial, immediate = false)
                },
                onCommitQuery = { spoken ->
                    viewModel.navigateToRootTab(PrimaryTab.SEARCH)
                    viewModel.submitSearchQuery(spoken)
                }
            )
        }
        val voiceState by voiceController.state.collectAsStateWithLifecycle()

        LaunchedEffect(voiceState.alternateTranscripts) {
            if (voiceState.alternateTranscripts.isNotEmpty()) {
                voiceAlternates = voiceState.alternateTranscripts
            }
        }
        LaunchedEffect(searchQuery) {
            if (searchQuery.isBlank()) {
                voiceAlternates = emptyList()
            }
        }
        DisposableEffect(voiceController) {
            onDispose { voiceController.destroy() }
        }

        val micPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                voiceController.openAndStartListening()
            } else {
                voiceController.onPermissionDenied()
            }
        }

        val launchVoiceSearch: () -> Unit = {
            val hasMicPermission = voiceEngineFactory != null ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (hasMicPermission) {
                voiceController.openAndStartListening()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        fun navigateTo(dest: AppDestination) {
            viewModel.navigateTo(dest)
        }

        fun navigateBack() {
            viewModel.navigateBack()
        }

        // Handle system Back on all sub-screens
        BackHandler(enabled = backStack.size > 1) {
            navigateBack()
        }

        // Native Android 14+ Media Permission launcher ("Allow limited access" / "Allow all" / "Don't allow")
        val mediaPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { _ ->
            viewModel.onMediaPermissionResult()
        }

        val requestMediaAccess: () -> Unit = {
            mediaPermissionLauncher.launch(MediaLibrarySyncManager.requiredMediaPermissions())
        }

        val openAppPermissionSettings: () -> Unit = {
            runCatching {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null)
                )
                context.startActivity(intent)
            }.onFailure {
                viewModel.showMessage("Open Settings > Apps to manage photo access")
            }
        }

        val folderPickerLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree()
        ) { treeUri ->
            if (treeUri != null) viewModel.connectAndScanFolder(treeUri)
        }

        var pendingDeleteFromViewer by remember { mutableStateOf(false) }
        val deviceDeleteLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartIntentSenderForResult()
        ) { result ->
            val shouldPopViewer = pendingDeleteFromViewer
            pendingDeleteFromViewer = false
            if (result.resultCode == Activity.RESULT_OK) {
                viewModel.clearSelection()
                viewModel.syncDeviceMediaLibrary(silent = true)
                viewModel.showMessage("Deleted from device")
                if (shouldPopViewer) {
                    navigateBack()
                }
            }
        }

        fun requestDeviceDelete(uris: List<String>, fromViewer: Boolean) {
            val mediaUris = uris
                .filter { it.startsWith("content://media/") }
                .map { Uri.parse(it) }
            if (mediaUris.isEmpty()) {
                viewModel.showMessage("Only device gallery photos and videos can be permanently deleted here")
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val pendingIntent = MediaStore.createDeleteRequest(context.contentResolver, mediaUris)
                    pendingDeleteFromViewer = fromViewer
                    deviceDeleteLauncher.launch(
                        IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                    )
                }.onFailure {
                    pendingDeleteFromViewer = false
                    viewModel.showMessage("Could not open system delete confirmation")
                }
            } else {
                viewModel.showMessage("Permanent device deletion requires Android 11 or newer; use Hide from AI Gallery instead")
            }
        }

        // Automatically reconcile newly added or externally deleted photos/videos on resume
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.refreshMediaPermissionAndSync(silent = true)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        // Prompt once on first launch if media access hasn't been granted yet
        var promptedPermissionOnce by rememberSaveable { mutableStateOf(false) }
        val mediaAccessLevel by viewModel.mediaAccessLevel.collectAsStateWithLifecycle()
        LaunchedEffect(mediaAccessLevel, promptedPermissionOnce) {
            if (!promptedPermissionOnce && mediaAccessLevel == MediaAccessLevel.DENIED) {
                promptedPermissionOnce = true
                requestMediaAccess()
            }
        }

        val exportBackupLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        val json = viewModel.buildBackupJson()
                        withContext(Dispatchers.IO) {
                            val out = context.contentResolver.openOutputStream(uri)
                                ?: error("Could not open destination file for writing")
                            out.use { stream ->
                                stream.write(json.toByteArray(Charsets.UTF_8))
                                stream.flush()
                            }
                        }
                    }.onSuccess {
                        viewModel.showMessage("Backup saved")
                    }.onFailure {
                        viewModel.showMessage("Could not save backup: ${it.localizedMessage ?: "error"}")
                    }
                }
            }
        }

        val importBackupLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val stream = context.contentResolver.openInputStream(uri)
                                ?: error("Could not open backup file")
                            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                                val maxChars = com.example.data.BackupRestoreManager.MAX_BACKUP_JSON_CHARS
                                val sb = StringBuilder()
                                val buf = CharArray(8192)
                                while (true) {
                                    val n = reader.read(buf)
                                    if (n < 0) break
                                    if (sb.length + n > maxChars) {
                                        error("Backup file is too large (exceeds 10 MB limit).")
                                    }
                                    sb.append(buf, 0, n)
                                }
                                sb.toString()
                            }
                        }
                    }.onSuccess { raw ->
                        viewModel.previewRestoreJson(raw)
                    }.onFailure { err ->
                        if (err is kotlinx.coroutines.CancellationException) throw err
                        viewModel.showMessage(err.localizedMessage ?: "Could not open backup file")
                    }
                }
            }
        }

        fun shareUris(uris: List<String>) {
            if (uris.isEmpty()) return
            runCatching {
                val parsed = uris.map { android.net.Uri.parse(it) }
                val sharedClipData = ClipData.newRawUri("media", parsed.first()).apply {
                    parsed.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                val intent = if (parsed.size == 1) {
                    Intent(Intent.ACTION_SEND).apply {
                        type = "*/*"
                        putExtra(Intent.EXTRA_STREAM, parsed.first())
                        clipData = sharedClipData
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                } else {
                    Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "*/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(parsed))
                        clipData = sharedClipData
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                val chooser = Intent.createChooser(intent, "Share media").apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(chooser)
            }.onFailure {
                viewModel.showMessage("Could not open system share sheet")
            }
        }

        LaunchedEffect(snackbarNote?.id) {
            val note = snackbarNote ?: return@LaunchedEffect
            val result = snackbarHostState.showSnackbar(
                message = note.message,
                actionLabel = if (note.undoEditUuid != null) "Undo" else null,
                withDismissAction = true,
                duration = if (note.undoEditUuid != null) SnackbarDuration.Long else SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed && note.undoEditUuid != null) {
                viewModel.undoLastEdit(note.undoEditUuid)
            }
            viewModel.dismissSnackbar()
        }

        val openConnectFolder: () -> Unit = {
            folderPickerLauncher.launch(null)
        }

        when (val dest = currentDestination) {
            AppDestination.RootTabs -> {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useNavRail = maxWidth >= 600.dp

                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                    ) {
                        if (useNavRail) {
                            NavigationRail(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .statusBarsPadding()
                                    .navigationBarsPadding()
                            ) {
                                Spacer(Modifier.height(16.dp))
                                PrimaryTab.entries.forEach { tab ->
                                    val selected = activeTab == tab
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = { viewModel.selectTab(tab) },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = tab.label
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = tab.label,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        },
                                        modifier = Modifier.testTag(tab.testTag)
                                    )
                                }
                            }
                        }

                        Scaffold(
                            containerColor = MaterialTheme.colorScheme.background,
                            contentWindowInsets = WindowInsets(0, 0, 0, 0),
                            snackbarHost = {
                                SnackbarHost(
                                    hostState = snackbarHostState,
                                    modifier = if (useNavRail) Modifier.navigationBarsPadding() else Modifier
                                )
                            },
                            topBar = {
                                GalleryTopHeader(
                                    title = activeTab.label,
                                    pcUiState = pcSyncUi.uiState,
                                    waitingCount = syncCounts.waitingCount,
                                    reducedMotion = prefs.reducedMotionEnabled,
                                    onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                    onOpenSettings = { navigateTo(AppDestination.Settings) }
                                )
                            },
                            floatingActionButton = {
                                val hideForSelection = activeTab == PrimaryTab.PHOTOS && selectedUris.isNotEmpty()
                                if (!hideForSelection && !voiceState.isOverlayVisible) {
                                    Box(modifier = if (useNavRail) Modifier.navigationBarsPadding() else Modifier) {
                                        FloatingVoiceSearchButton(
                                            isListening = voiceState.isListeningOrPreparing,
                                            expanded = activeTab != PrimaryTab.SEARCH || searchQuery.isBlank(),
                                            reducedMotion = prefs.reducedMotionEnabled,
                                            onClick = launchVoiceSearch
                                        )
                                    }
                                }
                            },
                            bottomBar = {
                                if (!useNavRail) {
                                    NavigationBar(
                                        containerColor = MaterialTheme.colorScheme.surface,
                                        tonalElevation = 0.dp
                                    ) {
                                        PrimaryTab.entries.forEach { tab ->
                                            val selected = activeTab == tab
                                            NavigationBarItem(
                                                selected = selected,
                                                onClick = { viewModel.selectTab(tab) },
                                                icon = {
                                                    Icon(
                                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                        contentDescription = tab.label
                                                    )
                                                },
                                                label = {
                                                    Text(
                                                        text = tab.label,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                },
                                                modifier = Modifier.testTag(tab.testTag)
                                            )
                                        }
                                    }
                                }
                            }
                        ) { innerPadding ->
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(innerPadding)
                                    .let { if (useNavRail) it.navigationBarsPadding() else it }
                            ) {
                                when (activeTab) {
                                    PrimaryTab.PHOTOS -> PhotosScreen(
                                        viewModel = viewModel,
                                        onRequestMediaAccess = requestMediaAccess,
                                        onOpenAppSettings = openAppPermissionSettings,
                                        onOpenViewer = { list, idx ->
                                            navigateTo(AppDestination.MediaViewer(list, idx))
                                        },
                                        onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                        onShareSelected = ::shareUris,
                                        onDeleteFromDevice = { uris -> requestDeviceDelete(uris, fromViewer = false) }
                                    )

                                    PrimaryTab.SEARCH -> SearchScreen(
                                        viewModel = viewModel,
                                        onOpenViewer = { list, idx, ts ->
                                            navigateTo(AppDestination.MediaViewer(list, idx, ts))
                                        },
                                        onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                        voiceAlternates = voiceAlternates,
                                        onDismissVoiceAlternates = { voiceAlternates = emptyList() },
                                        onOpenVoiceSearch = launchVoiceSearch
                                    )

                                    PrimaryTab.PEOPLE -> PeopleScreen(
                                        viewModel = viewModel,
                                        onOpenPerson = { pid -> navigateTo(AppDestination.PersonDetail(pid)) },
                                        onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                        onOpenFaceReview = { navigateTo(AppDestination.FaceReviewQueue()) },
                                        onOpenClusterManager = { navigateTo(AppDestination.FaceClusterManager()) }
                                    )

                                    PrimaryTab.ALBUMS -> AlbumsScreen(
                                        viewModel = viewModel,
                                        onRequestMediaAccess = requestMediaAccess,
                                        onConnectFolder = openConnectFolder,
                                        onOpenAlbum = { album ->
                                            navigateTo(
                                                AppDestination.AlbumDetail(
                                                    volumeName = album.volumeName,
                                                    bucketId = album.bucketId,
                                                    albumName = album.albumName
                                                )
                                            )
                                        },
                                        onOpenRecentlyRemoved = { navigateTo(AppDestination.RecentlyRemoved) }
                                    )
                                }
                            }
                        }
                    }

                    VoiceSearchLiveSheet(
                        state = voiceState,
                        reducedMotion = prefs.reducedMotionEnabled,
                        onSelectLanguage = { mode -> voiceController.selectLanguageMode(mode) },
                        onMicPrimaryAction = {
                            if (voiceState.isListeningOrPreparing) {
                                voiceController.stopAndCommitIfPossible()
                            } else {
                                launchVoiceSearch()
                            }
                        },
                        onCommitQuery = { spoken ->
                            voiceAlternates = emptyList()
                            voiceController.commitManualOrAlternateQuery(spoken)
                        },
                        onRequestMicPermission = {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                        onOpenAppSettings = openAppPermissionSettings,
                        onDismiss = { voiceController.dismiss() }
                    )
                }
            }

            else -> {
                Box(modifier = Modifier.fillMaxSize()) {
                    when (dest) {
                        is AppDestination.MediaViewer -> {
                            MediaViewerScreen(
                                items = dest.items,
                                initialIndex = dest.initialIndex,
                                initialTimestampSec = dest.initialTimestampSec,
                                viewModel = viewModel,
                                onBack = ::navigateBack,
                                onShare = { uri -> shareUris(listOf(uri)) },
                                onOpenPerson = { pid -> navigateTo(AppDestination.PersonDetail(pid)) },
                                onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                onDeleteFromDevice = { uri -> requestDeviceDelete(listOf(uri), fromViewer = true) }
                            )
                        }

                        is AppDestination.AlbumDetail -> {
                            AlbumDetailScreen(
                                volumeName = dest.volumeName,
                                bucketId = dest.bucketId,
                                albumName = dest.albumName,
                                viewModel = viewModel,
                                onBack = ::navigateBack,
                                onOpenViewer = { list, idx ->
                                    navigateTo(AppDestination.MediaViewer(list, idx))
                                },
                                onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) }
                            )
                        }

                        is AppDestination.PersonDetail -> {
                            PersonDetailScreen(
                                personId = dest.personId,
                                viewModel = viewModel,
                                onBack = ::navigateBack,
                                onOpenViewer = { list, idx, ts ->
                                    navigateTo(AppDestination.MediaViewer(list, idx, ts))
                                },
                                onOpenFaceReview = { pid ->
                                    navigateTo(AppDestination.FaceReviewQueue(initialPersonId = pid))
                                },
                                onOpenClusterManager = { pid ->
                                    navigateTo(AppDestination.FaceClusterManager(initialPersonId = pid))
                                }
                            )
                        }

                        is AppDestination.FaceReviewQueue -> {
                            FaceReviewQueueScreen(
                                viewModel = viewModel,
                                initialPersonId = dest.initialPersonId,
                                onBack = ::navigateBack,
                                onOpenPerson = { pid -> navigateTo(AppDestination.PersonDetail(pid)) },
                                onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) }
                            )
                        }

                        is AppDestination.FaceClusterManager -> {
                            val unnamedGroups by viewModel.unnamedPcGroups.collectAsStateWithLifecycle()
                            val confirmedPeople by viewModel.confirmedPeople.collectAsStateWithLifecycle()
                            val albums by viewModel.albums.collectAsStateWithLifecycle()
                            val clusterCoverage by viewModel.clusterAlbumCoverageMap.collectAsStateWithLifecycle()
                            val personCoverage by viewModel.personAlbumCoverageMap.collectAsStateWithLifecycle()
                            FaceClusterManagerScreen(
                                unnamedGroups = unnamedGroups,
                                confirmedPeople = confirmedPeople,
                                albums = albums,
                                clusterCoverageMap = clusterCoverage,
                                personCoverageMap = personCoverage,
                                observeClusterFaceTiles = viewModel::observeClusterFaceTiles,
                                observePersonFaceTiles = viewModel::observePersonFaceTiles,
                                onBack = ::navigateBack,
                                onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                onQuickTagCluster = viewModel::quickTagClusterWithFamilyAlias,
                                onAddFamilyAliasToPerson = viewModel::addFamilyAliasToPerson,
                                onMergeUnnamedClusters = viewModel::mergeUnnamedClusters,
                                onLinkClusterToPerson = viewModel::linkPcGroupToExistingPerson,
                                onSplitFacesFromCluster = viewModel::splitFacesFromCluster,
                                onSplitFacesFromPerson = viewModel::splitFacesFromPerson,
                                onHideCluster = viewModel::hidePcPersonGroup,
                                onOpenPersonDetail = { pid -> navigateTo(AppDestination.PersonDetail(pid)) },
                                initialInspectPersonId = dest.initialPersonId
                            )
                        }

                        AppDestination.PcSyncCenter -> {
                            PcSyncControlCenterScreen(
                                viewModel = viewModel,
                                onBack = ::navigateBack,
                                onChooseAlbums = {
                                    viewModel.navigateToRootTab(PrimaryTab.ALBUMS)
                                }
                            )
                        }

                        AppDestination.Settings -> {
                            SettingsScreen(
                                viewModel = viewModel,
                                onBack = ::navigateBack,
                                onOpenPcSync = { navigateTo(AppDestination.PcSyncCenter) },
                                onOpenAlbums = {
                                    viewModel.navigateToRootTab(PrimaryTab.ALBUMS)
                                },
                                onOpenRecentlyRemoved = { navigateTo(AppDestination.RecentlyRemoved) },
                                onExportBackup = { exportBackupLauncher.launch("ai_gallery_backup.json") },
                                onImportBackup = { importBackupLauncher.launch(arrayOf("application/json", "*/*")) },
                                onManageMediaAccess = requestMediaAccess,
                                onConnectFolder = openConnectFolder
                            )
                        }

                        AppDestination.RecentlyRemoved -> {
                            RecentlyRemovedScreen(
                                viewModel = viewModel,
                                onBack = ::navigateBack
                            )
                        }

                        AppDestination.RootTabs -> Unit
                    }

                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .imePadding()
                    )
                }
            }
        }
    }
}

/**
 * Calm, unobtrusive top header shared across the 4 primary tabs:
 * simple tab heading on the left, compact PC & Sync status pill + Settings button on the right.
 */
@Composable
private fun GalleryTopHeader(
    title: String,
    pcUiState: PcConnectionUiState,
    waitingCount: Int,
    reducedMotion: Boolean = false,
    onOpenPcSync: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val semantic = LocalGallerySemanticColors.current
    val (pillLabel, dotColor) = when (pcUiState) {
        PcConnectionUiState.NO_PC_CONNECTED -> "Connect PC" to MaterialTheme.colorScheme.outline
        PcConnectionUiState.TRANSFERRING -> "Sending…" to MaterialTheme.colorScheme.primary
        PcConnectionUiState.ANALYZING_ON_PC -> "Analyzing…" to MaterialTheme.colorScheme.primary
        PcConnectionUiState.RECEIVING_RESULTS -> "Receiving…" to MaterialTheme.colorScheme.primary
        PcConnectionUiState.CLEANUP_PENDING -> "Cleaning up…" to semantic.warning
        PcConnectionUiState.PC_AVAILABLE -> (if (waitingCount > 0) "$waitingCount waiting" else "PC ready") to semantic.warning
        PcConnectionUiState.UP_TO_DATE -> "PC up to date" to semantic.ready
    }

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxWidth()
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isCompactWidth = maxWidth < 370.dp
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = if (isCompactWidth) 14.dp else 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = title,
                    style = if (isCompactWidth) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (isCompactWidth) 4.dp else 8.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .widthIn(min = if (isCompactWidth) 96.dp else 118.dp, max = if (isCompactWidth) 156.dp else 196.dp)
                            .let { if (reducedMotion) it else it.animateContentSize(animationSpec = tween(180)) }
                            .clip(RoundedCornerShape(24.dp))
                            .clickable(onClick = onOpenPcSync)
                            .testTag("top_pc_status_button")
                            .semantics { contentDescription = "Open PC and Sync status: $pillLabel" }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = if (isCompactWidth) 10.dp else 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Icon(
                                imageVector = Icons.Filled.Computer,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = pillLabel,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("top_settings_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Open settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
