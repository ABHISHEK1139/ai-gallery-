package com.example.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewAgenda
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.R
import com.example.data.db.MediaItemEntity
import com.example.ui.screens.AlbumDetailScreen
import com.example.ui.screens.AlbumsScreen
import com.example.ui.screens.MediaViewerScreen
import com.example.ui.screens.PcPairingScreen
import com.example.ui.screens.PeopleScreen
import com.example.ui.screens.PersonDetailScreen
import com.example.ui.screens.PhotosScreen
import com.example.ui.screens.RemovedItemsScreen
import com.example.ui.screens.SearchScreen
import com.example.ui.screens.SettingsScreen

private data class TopTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

private val TOP_TABS = listOf(
    TopTab("photos", R.string.tab_photos, Icons.Filled.PhotoLibrary, Icons.Outlined.PhotoLibrary),
    TopTab("search", R.string.tab_search, Icons.Filled.Search, Icons.Outlined.Search),
    TopTab("people", R.string.tab_people, Icons.Filled.People, Icons.Outlined.People),
    TopTab("albums", R.string.tab_albums, Icons.Filled.Folder, Icons.Outlined.Folder)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiGalleryApp(viewModel: GalleryViewModel = viewModel()) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val timeline by viewModel.timeline.collectAsStateWithLifecycle()
    val removedCopies by viewModel.removedCopies.collectAsStateWithLifecycle()
    val albums by viewModel.albums.collectAsStateWithLifecycle()
    val people by viewModel.people.collectAsStateWithLifecycle()
    val personRejections by viewModel.personRejections.collectAsStateWithLifecycle()
    val distinctPlaces by viewModel.distinctPlaces.collectAsStateWithLifecycle()
    val pairedPcs by viewModel.pairedPcs.collectAsStateWithLifecycle()
    val pickerGrantCount by viewModel.pickerGrantCount.collectAsStateWithLifecycle()
    val embeddedMediaCount by viewModel.embeddedMediaCount.collectAsStateWithLifecycle()
    val qualityCounts by viewModel.qualityCounts.collectAsStateWithLifecycle()
    val modeTransitionNotice by viewModel.modeTransitionNotice.collectAsStateWithLifecycle()
    val embeddingModelStatus by viewModel.embeddingModelStatus.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val ingestProgress by viewModel.ingestProgress.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val restorePreview by viewModel.restorePreview.collectAsStateWithLifecycle()

    // Zero-permission Android Photo Picker for specific photos & videos
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importPickedMedia(uris)
        }
    }

    // Zero-permission Android SAF Folder Picker for whole albums/folders (Camera, Pictures, WhatsApp, DCIM)
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.importGalleryFolder(treeUri)
        }
    }

    var showAddMediaSheet by remember { mutableStateOf(false) }

    val openAddMediaOptions = {
        showAddMediaSheet = true
    }

    // Automatically scan connected gallery folders (DCIM/Camera/Pictures) when returning to the app
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.autoRefreshConnectedFoldersIfNeeded()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    var lastObservedFolders by remember { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(preferences.connectedFolderUris) {
        val current = preferences.connectedFolderUris
        val previous = lastObservedFolders
        lastObservedFolders = current
        if (previous != null && current != previous && current.isNotEmpty() && !preferences.localIndexingPaused) {
            viewModel.autoRefreshConnectedFoldersIfNeeded(force = true)
        }
    }

    // Global 10-second UNDO Snackbar collector
    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { event ->
            val hasUndo = event.undoEditUuid != null || event.undoRemovedUri != null
            val res = snackbarHostState.showSnackbar(
                message = event.message,
                actionLabel = if (hasUndo) "UNDO" else null,
                duration = if (hasUndo) SnackbarDuration.Long else SnackbarDuration.Short
            )
            if (res == SnackbarResult.ActionPerformed) {
                event.undoEditUuid?.let { viewModel.undoPersonEdit(it) }
                event.undoRemovedUri?.let { viewModel.restoreRemovedCopy(it) }
            }
        }
    }

    val navBackStack by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStack?.destination?.route ?: "photos"
    val isTopLevelTab = currentRoute in TOP_TABS.map { it.route }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                if (isTopLevelTab) {
                    TopAppBar(
                        title = {
                            Text(
                                text = "AI Gallery",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        actions = {
                            IconButton(
                                onClick = { viewModel.toggleEasyView() },
                                modifier = Modifier.testTag("easy_view_toggle_button")
                            ) {
                                Icon(
                                    imageVector = if (preferences.easyViewEnabled) Icons.Filled.GridView else Icons.Filled.ViewAgenda,
                                    contentDescription = stringResource(R.string.cd_easy_view_toggle)
                                )
                            }
                            AssistChip(
                                onClick = { navController.navigate("settings") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.Computer,
                                        contentDescription = stringResource(R.string.cd_sync_status),
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = {
                                    val syncLabel = when {
                                        syncState.isSyncing -> "Syncing"
                                        pairedPcs.any { it.certMismatchBlocked } -> "Alert"
                                        pairedPcs.isNotEmpty() -> "PC Ready"
                                        else -> "Offline"
                                    }
                                    Text(syncLabel)
                                },
                                modifier = Modifier.testTag("sync_status_pill")
                            )
                            Spacer(Modifier.width(4.dp))
                            IconButton(
                                onClick = { navController.navigate("settings") },
                                modifier = Modifier.testTag("open_settings_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Settings,
                                    contentDescription = stringResource(R.string.cd_settings)
                                )
                            }
                        }
                    )
                }
            },
            bottomBar = {
                if (isTopLevelTab && !useNavigationRail) {
                    NavigationBar {
                        TOP_TABS.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = {
                                    if (!selected) {
                                        navController.navigate(tab.route) {
                                            popUpTo("photos") { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                modifier = Modifier.testTag("nav_tab_${tab.route}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isTopLevelTab && useNavigationRail) {
                    NavigationRail {
                        TOP_TABS.forEach { tab ->
                            val selected = currentRoute == tab.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = {
                                    if (!selected) {
                                        navController.navigate(tab.route) {
                                            popUpTo("photos") { saveState = true }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) }
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = "photos",
                    modifier = Modifier.weight(1f)
                ) {
                    composable("photos") {
                        PhotosScreen(
                            timeline = timeline,
                            people = people,
                            preferences = preferences,
                            ingestProgress = ingestProgress,
                            pickerGrantCount = pickerGrantCount,
                            onAddPhotosClick = openAddMediaOptions,
                            onOpenPairPc = { navController.navigate("pair_pc") },
                            onOpenMedia = { id -> navController.navigate("viewer/$id?t=-1") },
                            onQuickNamePerson = { pid, name, rel, isSelf ->
                                viewModel.namePerson(pid, name, rel, isSelf, emptyList())
                            },
                            onDismissFaceNudge = { pid -> viewModel.dismissPersonNudge(pid) },
                            onDismissTryCard = { viewModel.dismissTryAlbumCard() },
                            onAnalyzePendingNow = { viewModel.analyzePendingOnDeviceNow() },
                            onPauseLocalIndexing = { viewModel.pauseLocalIndexing() },
                            onResumeLocalIndexing = { viewModel.resumeLocalIndexing() }
                        )
                    }

                    composable("search") {
                        SearchScreen(
                            searchState = searchState,
                            distinctPlaces = distinctPlaces,
                            onQueryChange = { q, fromVoice -> viewModel.updateSearchQuery(q, fromVoice) },
                            onApplySuggestion = { orig, repl -> viewModel.applySuggestionReplacement(orig, repl) },
                            onDropFilter = { key -> viewModel.dropFilter(key) },
                            onToggleScreenshots = { viewModel.toggleIncludeScreenshots() },
                            onClearQuery = { viewModel.clearSearch() },
                            onRefreshVoiceCapability = { viewModel.refreshVoiceCapability() },
                            onOpenResult = { id, ts ->
                                val tArg = ts?.toString() ?: "-1"
                                navController.navigate("viewer/$id?t=$tArg")
                            },
                            onResumeIndexing = { viewModel.resumeLocalIndexing() },
                            libraryCount = timeline.size,
                            onAddPhotosClick = openAddMediaOptions
                        )
                    }

                    composable("people") {
                        PeopleScreen(
                            people = people,
                            onOpenPerson = { pid -> navController.navigate("person_detail/$pid") },
                            onMergePeople = { target, sources -> viewModel.mergePeople(target, sources) },
                            onHidePerson = { pid, hide -> viewModel.hidePerson(pid, hide) }
                        )
                    }

                    composable(
                        route = "person_detail/{personId}",
                        arguments = listOf(navArgument("personId") { type = NavType.LongType })
                    ) { entry ->
                        val pid = entry.arguments?.getLong("personId") ?: -1L
                        val target = people.firstOrNull { it.person.id == pid }
                        var personMediaIds by remember(pid) { mutableStateOf<Set<Long>>(emptySet()) }
                        LaunchedEffect(pid, timeline) {
                            personMediaIds = viewModel.repository.dao.getMediaIdsForPerson(pid).toSet()
                        }
                        val photos = remember(timeline, personMediaIds) {
                            timeline.filter { it.item?.id in personMediaIds }
                        }
                        PersonDetailScreen(
                            personWithCount = target,
                            personPhotos = photos,
                            otherPeople = people,
                            personRejections = personRejections,
                            onBack = { navController.popBackStack() },
                            onSavePerson = { id, name, rel, isSelf, aliases ->
                                viewModel.namePerson(id, name, rel, isSelf, aliases)
                            },
                            onHidePerson = { id, hide -> viewModel.hidePerson(id, hide) },
                            onRejectLookalike = { a, b -> viewModel.rejectLookalike(a, b) },
                            onMergeWith = { t, s -> viewModel.mergePeople(t, listOf(s)) },
                            onOpenMedia = { mid -> navController.navigate("viewer/$mid?t=-1") }
                        )
                    }

                    composable("albums") {
                        AlbumsScreen(
                            albums = albums,
                            removedCount = removedCopies.size,
                            onOpenAlbum = { album ->
                                val encodedBucket = Uri.encode(album.bucketId)
                                val encodedName = Uri.encode(album.albumName)
                                navController.navigate("album_detail/$encodedBucket?name=$encodedName&excluded=${album.isExcluded}")
                            },
                            onExcludeAlbum = { album -> viewModel.excludeAlbum(album, purgeDerivedData = false) },
                            onReincludeAlbum = { album -> viewModel.reincludeAlbum(album) },
                            onOpenRemovedItems = { navController.navigate("trash") },
                            onAddPhotosToAlbum = openAddMediaOptions
                        )
                    }

                    composable(
                        route = "album_detail/{bucketId}?name={name}&excluded={excluded}",
                        arguments = listOf(
                            navArgument("bucketId") { type = NavType.StringType },
                            navArgument("name") { type = NavType.StringType; defaultValue = "Album" },
                            navArgument("excluded") { type = NavType.BoolType; defaultValue = false }
                        )
                    ) { backEntry ->
                        val bucketId = backEntry.arguments?.getString("bucketId").orEmpty()
                        val albumName = backEntry.arguments?.getString("name") ?: "Album"
                        val isExcluded = backEntry.arguments?.getBoolean("excluded") ?: false
                        val albumPhotos = remember(timeline, bucketId) {
                            timeline.filter { it.copy.bucketId == bucketId }
                        }
                        AlbumDetailScreen(
                            albumName = albumName,
                            isExcluded = isExcluded,
                            albumPhotos = albumPhotos,
                            onBack = { navController.popBackStack() },
                            onOpenMedia = { mid -> navController.navigate("viewer/$mid?t=-1") }
                        )
                    }

                    composable("trash") {
                        RemovedItemsScreen(
                            removedItems = removedCopies,
                            onBack = { navController.popBackStack() },
                            onRestoreCopy = { uri -> viewModel.restoreRemovedCopy(uri) },
                            onForgetPermanently = { uri -> viewModel.forgetRemovedCopyPermanently(uri) }
                        )
                    }

                    composable(
                        route = "viewer/{mediaId}?t={t}",
                        arguments = listOf(
                            navArgument("mediaId") { type = NavType.LongType },
                            navArgument("t") { type = NavType.StringType; defaultValue = "-1" }
                        )
                    ) { backEntry ->
                        val mediaId = backEntry.arguments?.getLong("mediaId") ?: -1L
                        val tsSec = backEntry.arguments?.getString("t")?.toDoubleOrNull()?.takeIf { it >= 0.0 }
                        val itemEntry = timeline.firstOrNull { it.item?.id == mediaId }
                        val segments by viewModel.observeSegments(mediaId).collectAsStateWithLifecycle(emptyList())
                        val faces by viewModel.observeFaces(mediaId).collectAsStateWithLifecycle(emptyList())
                        val statuses by viewModel.observeProcessingStatus(mediaId).collectAsStateWithLifecycle(emptyList())
                        val fileHash = itemEntry?.item?.fileHash
                        val note by remember(fileHash) {
                            if (fileHash != null) viewModel.observeNote(fileHash) else kotlinx.coroutines.flow.flowOf(null)
                        }.collectAsStateWithLifecycle(null)

                        var similarOrig by remember(mediaId) { mutableStateOf<MediaItemEntity?>(null) }
                        LaunchedEffect(mediaId) {
                            similarOrig = viewModel.findSimilarTaggedOriginal(mediaId)
                        }

                        val siblingIds = remember(timeline) {
                            timeline.mapNotNull { it.item?.id }.distinct()
                        }

                        MediaViewerScreen(
                            entry = itemEntry,
                            initialTimestampSec = tsSec,
                            segments = segments,
                            faces = faces,
                            allPeople = people,
                            memoryNote = note,
                            processingStatuses = statuses,
                            similarOriginal = similarOrig,
                            captionsDefaultOn = preferences.captionsEnabledDefault,
                            onBack = { navController.popBackStack() },
                            onSaveNote = { hash, body -> viewModel.saveMemoryNote(hash, body) },
                            onClearNote = { hash -> viewModel.clearMemoryNote(hash) },
                            onAddUtterance = { mid, s, e, txt -> viewModel.addVideoCaptionUtterance(mid, s, e, txt) },
                            onReassignFace = { fid, pid -> viewModel.reassignFace(fid, pid) },
                            onCreateAndAssignPerson = { mid, fid, name, rel, isSelf, aliases ->
                                viewModel.createAndAssignPerson(mid, fid, name, rel, isSelf, aliases)
                            },
                            onRemoveFromGallery = { uri -> viewModel.removeCopyFromGallery(uri) },
                            onMarkSystemTrashed = { uri -> viewModel.markCopySystemTrashed(uri) },
                            onExportVideoMoment = { uri, startMs, endMs ->
                                viewModel.exportVideoMoment(uri, startMs, endMs)
                            },
                            onLaunchShareIntent = { uri, mime ->
                                val intent = viewModel.clipExporter.buildShareIntent(uri, mime)
                                context.startActivity(Intent.createChooser(intent, "Share memory"))
                            },
                            siblingMediaIds = siblingIds,
                            onNavigateToMedia = { targetId ->
                                val currentDestId = navController.currentDestination?.id
                                navController.navigate("viewer/$targetId?t=-1") {
                                    if (currentDestId != null) {
                                        popUpTo(currentDestId) { inclusive = true }
                                    }
                                    launchSingleTop = true
                                }
                            }
                        )
                    }

                    composable("settings") {
                        SettingsScreen(
                            preferences = preferences,
                            libraryCount = timeline.size,
                            pickerGrantCount = pickerGrantCount,
                            embeddedMediaCount = embeddedMediaCount,
                            qualityCounts = qualityCounts,
                            modeTransitionNotice = modeTransitionNotice,
                            embeddingModelStatus = embeddingModelStatus,
                            pairedPcs = pairedPcs,
                            syncState = syncState,
                            isLocalIndexingRunning = ingestProgress.isRunning,
                            restorePreview = restorePreview,
                            onBack = { navController.popBackStack() },
                            onSelectMode = { viewModel.setOperatingMode(it) },
                            onDismissModeTransitionNotice = { viewModel.dismissModeTransitionNotice() },
                            onToggleEasyView = { viewModel.toggleEasyView() },
                            onTogglePauseLocalIndexing = { viewModel.toggleLocalIndexingPaused() },
                            onToggleVisual = { viewModel.setOnDeviceVisualEnabled(it) },
                            onToggleFaces = { viewModel.setOnDeviceFacesEnabled(it) },
                            onAnalyzePendingNow = { viewModel.analyzePendingOnDeviceNow() },
                            onDownloadEmbeddingModel = { viewModel.downloadEmbeddingModel() },
                            onRemoveEmbeddingModel = { viewModel.removeEmbeddingModel() },
                            onOpenPairPc = { navController.navigate("pair_pc") },
                            onTriggerSync = { viewModel.triggerPcSync(it) },
                            onRetryProxyTransfer = { viewModel.triggerPcSync(it) },
                            onSendOriginalForProxyFailures = { pc, hashes ->
                                viewModel.triggerPcSync(pc, allowOriginalForHashes = hashes)
                            },
                            onDismissProxyFailures = { viewModel.dismissProxyFailures() },
                            onPauseSync = { viewModel.pausePcSync() },
                            onUpdateAutoSync = { pc, auto -> viewModel.updatePcAutoSync(pc, auto) },
                            onUpdateVideoMode = { pc, mode -> viewModel.updatePcVideoMode(pc, mode) },
                            onForgetPc = { viewModel.forgetPc(it) },
                            onExportBackupJson = { viewModel.exportBackupJson() },
                            onPreviewRestoreJson = { viewModel.previewBackupRestore(it) },
                            onApplyRestore = { viewModel.applyPendingRestore() },
                            onDismissRestore = { viewModel.dismissRestorePreview() },
                            onAddMorePhotos = openAddMediaOptions
                        )
                    }

                    composable("pair_pc") {
                        PcPairingScreen(
                            syncState = syncState,
                            onBack = { navController.popBackStack() },
                            onStartDiscovery = { viewModel.startPcDiscovery() },
                            onStopDiscovery = { viewModel.stopPcDiscovery() },
                            onSubmitQrPayload = { raw -> viewModel.pairWithQrPayload(raw) },
                            onProbePinCertificate = { host, port, pin -> viewModel.probePinCertificate(host, port, pin) },
                            onConfirmPinPairing = { probe, name -> viewModel.confirmPinPairing(probe, name) },
                            onDismissPinProbe = { viewModel.dismissPinProbe() },
                            onPostPairingConsent = { pc, auto -> viewModel.setPostPairingAutoSyncConsent(pc, auto) }
                        )
                    }
                }
            }
        }
    }

    if (showAddMediaSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAddMediaSheet = false }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Add Photos & Videos",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Pick an entire album folder at once, or hand-pick specific photos.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Option 1: Auto-Sync Whole Gallery Folder (pre-navigates directly to DCIM on Android 8+)
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            showAddMediaSheet = false
                            val dcimHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADCIM")
                            } else null
                            folderPickerLauncher.launch(dcimHint)
                        }
                        .testTag("add_gallery_folder_option")
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CreateNewFolder,
                            contentDescription = "Auto-sync Gallery Folder",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(28.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-Sync Gallery Folder (Recommended)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "Allow DCIM, Camera, Pictures, or WhatsApp once — new photos & videos appear here automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                            )
                        }
                    }
                }

                // Option 2: Specific Photos via Android Photo Picker
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            showAddMediaSheet = false
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        }
                        .testTag("add_specific_photos_option")
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.AddPhotoAlternate,
                            contentDescription = "Pick Specific Photos",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Pick Specific Photos & Videos",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Choose individual shots using the Android Photo Picker.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Option 3: Refresh already-connected folders for new photos
                if (preferences.connectedFolderUris.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showAddMediaSheet = false
                                viewModel.rescanConnectedFolders()
                            }
                            .testTag("rescan_connected_folders_option")
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Refresh Connected Folders",
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(26.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Scan ${preferences.connectedFolderUris.size} Connected Folder(s)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = "Automatically import newly taken photos & videos.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
            }
        }
    }
}
