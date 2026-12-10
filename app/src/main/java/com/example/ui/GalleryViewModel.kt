package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.EmbeddingGemmaEngine
import com.example.ai.EmbeddingModelStatus
import com.example.data.BackupRestoreManager
import com.example.data.EditActionResult
import com.example.data.GalleryRepository
import com.example.data.RestorePreview
import com.example.data.db.AlbumSummary
import com.example.data.db.ClusterAlbumCoverageRow
import com.example.data.db.ClusterFaceTileRow
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.LibrarySyncCounts
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonAlbumCoverageRow
import com.example.data.db.PersonEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.TimelineMediaItem
import com.example.data.db.UncertainFaceReviewItem
import com.example.data.db.VideoMomentEntity
import com.example.data.prefs.AppThemeMode
import com.example.data.prefs.PreferencesRepository
import com.example.data.prefs.UserPreferences
import android.database.ContentObserver
import com.example.media.ClipExportResult
import com.example.media.MediaAccessLevel
import com.example.media.MediaClipExporter
import com.example.media.MediaLibrarySyncManager
import com.example.media.MediaMetadataIngestor
import com.example.media.SafFolderScanner
import com.example.search.HybridRanker
import com.example.search.SearchResponse
import com.example.sync.DiscoveredPcHost
import com.example.sync.PcAutoSyncWorker
import com.example.sync.PcConnectionUiState
import com.example.sync.PcStageProgress
import com.example.sync.PcSyncClient
import com.example.sync.PinCertificateProbe
import com.example.sync.SyncProgressUpdate
import com.example.sync.SyncRunOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SnackbarNotification(
    val id: Long = System.nanoTime(),
    val message: String,
    val undoEditUuid: String? = null
)

data class PcSyncUiModel(
    val uiState: PcConnectionUiState = PcConnectionUiState.NO_PC_CONNECTED,
    val statusSubtitle: String = "Pair your Home PC over local Wi-Fi to analyze photos and videos.",
    val isSyncing: Boolean = false,
    val transferFraction: Float = 0f,
    val analysisFraction: Float = 0f,
    val stageProgress: PcStageProgress = PcStageProgress(),
    val completedItems: Int = 0,
    val totalItems: Int = 0,
    val disconnectedWhileProcessing: Boolean = false,
    val discoveredPcs: List<DiscoveredPcHost> = emptyList(),
    val activePinProbe: PinCertificateProbe? = null,
    val activePinPcName: String = "Home PC",
    val currentStage: String? = null,
    val activeBatches: Int = 0,
    val pcSelfHealingSummary: String? = null
)

class GalleryViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    val database: GalleryDatabase = GalleryDatabase.create(appContext)
    val repository: GalleryRepository = GalleryRepository(database)
    val preferencesRepository: PreferencesRepository = PreferencesRepository(appContext)
    val embeddingEngine: EmbeddingGemmaEngine = EmbeddingGemmaEngine(appContext)
    val hybridRanker: HybridRanker = HybridRanker(repository, embeddingEngine)
    val metadataIngestor: MediaMetadataIngestor = MediaMetadataIngestor(appContext, repository)
    val mediaLibrarySyncManager: MediaLibrarySyncManager = MediaLibrarySyncManager(appContext, repository, metadataIngestor)
    val pcSyncClient: PcSyncClient = PcSyncClient(appContext, repository)
    val backupRestoreManager: BackupRestoreManager = BackupRestoreManager(repository)
    val clipExporter: MediaClipExporter = MediaClipExporter(appContext)

    // --- Config-Change-Safe App Navigation State ---
    private val _activeTab = MutableStateFlow(PrimaryTab.PHOTOS)
    val activeTab: StateFlow<PrimaryTab> = _activeTab.asStateFlow()

    private val _backStack = MutableStateFlow<List<AppDestination>>(listOf(AppDestination.RootTabs))
    val backStack: StateFlow<List<AppDestination>> = _backStack.asStateFlow()

    private val _exportedClipShareUri = MutableSharedFlow<Uri>(extraBufferCapacity = 1)
    val exportedClipShareUri: SharedFlow<Uri> = _exportedClipShareUri.asSharedFlow()

    fun selectTab(tab: PrimaryTab) {
        _activeTab.value = tab
    }

    fun navigateTo(dest: AppDestination) {
        _backStack.update { stack ->
            if (stack.lastOrNull() == dest) stack else stack + dest
        }
    }

    fun navigateBack() {
        _backStack.update { stack ->
            if (stack.size > 1) stack.dropLast(1) else stack
        }
    }

    fun navigateToRootTab(tab: PrimaryTab) {
        _activeTab.value = tab
        _backStack.value = listOf(AppDestination.RootTabs)
    }

    // --- Core Reactive Library Streams ---
    val preferences: StateFlow<UserPreferences> = preferencesRepository.preferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    val timeline: StateFlow<List<TimelineMediaItem>> = repository.observeTimeline()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val albums: StateFlow<List<AlbumSummary>> = repository.observeAlbums()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val confirmedPeople: StateFlow<List<PersonWithCount>> = repository.observeConfirmedPeople()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val hiddenPeople: StateFlow<List<PersonEntity>> = repository.observeHiddenPeople()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val unnamedPcGroups: StateFlow<List<PcPersonLinkEntity>> = repository.observeUnnamedPcGroups()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val uncertainFaces: StateFlow<List<UncertainFaceReviewItem>> = repository.observeUncertainFaces()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val peoplePendingSync: StateFlow<List<PersonEntity>> = repository.observePeoplePendingSync()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val clusterAlbumCoverageMap: StateFlow<Map<String, ClusterAlbumCoverageRow>> =
        repository.observeClusterAlbumCoverage()
            .map { rows ->
                rows.associateBy { GalleryRepository.clusterKey(it.pcId, it.pcPersonId) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val personAlbumCoverageMap: StateFlow<Map<Long, PersonAlbumCoverageRow>> =
        repository.observePersonAlbumCoverage()
            .map { rows -> rows.associateBy { it.personId } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    private val _isIdentitySyncing = MutableStateFlow(false)
    val isIdentitySyncing: StateFlow<Boolean> = _isIdentitySyncing.asStateFlow()

    val removedItems: StateFlow<List<TimelineMediaItem>> = repository.observeRemovedItems()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val pairedPcs: StateFlow<List<PairedPcEntity>> = repository.observePairedPcs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val syncCounts: StateFlow<LibrarySyncCounts> = repository.observeLibrarySyncCounts()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), LibrarySyncCounts())

    val favoriteCount: StateFlow<Int> = repository.observeFavoriteCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val embeddingModelStatus: StateFlow<EmbeddingModelStatus> = embeddingEngine.status

    // --- Device Media Library Access & Ingestion State ---
    private val _mediaAccessLevel = MutableStateFlow(MediaLibrarySyncManager.evaluateMediaAccessLevel(appContext))
    val mediaAccessLevel: StateFlow<MediaAccessLevel> = _mediaAccessLevel.asStateFlow()

    private val _isIngesting = MutableStateFlow(false)
    val isIngesting: StateFlow<Boolean> = _isIngesting.asStateFlow()

    private val _ingestionLabel = MutableStateFlow("")
    val ingestionLabel: StateFlow<String> = _ingestionLabel.asStateFlow()

    // --- Photos Multi-Select State ---
    private val _selectedUris = MutableStateFlow<Set<String>>(emptySet())
    val selectedUris: StateFlow<Set<String>> = _selectedUris.asStateFlow()

    // --- Search State (Debounced + Cancellable) ---
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _droppedFilters = MutableStateFlow<Set<String>>(emptySet())
    val droppedFilters: StateFlow<Set<String>> = _droppedFilters.asStateFlow()

    private val _includeScreenshotsOverride = MutableStateFlow<Boolean?>(null)
    val includeScreenshotsInSearch: StateFlow<Boolean> = combine(
        _includeScreenshotsOverride,
        preferences
    ) { override, prefs ->
        override ?: !prefs.hideScreenshotsDefault
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _searchResponse = MutableStateFlow<SearchResponse?>(null)
    val searchResponse: StateFlow<SearchResponse?> = _searchResponse.asStateFlow()

    // --- PC & Sync 7-State Model ---
    private val _liveSyncProgress = MutableStateFlow<SyncProgressUpdate?>(null)
    private val _isSyncing = MutableStateFlow(false)
    private val _discoveredPcs = MutableStateFlow<List<DiscoveredPcHost>>(emptyList())
    private val _activePinProbe = MutableStateFlow<PinCertificateProbe?>(null)
    private val _activePinPcName = MutableStateFlow("Home PC")
    private val _selfHealStatus = MutableStateFlow<String?>(null)
    val selfHealStatus: StateFlow<String?> = _selfHealStatus.asStateFlow()
    private val _pcSelfHealingSummary = MutableStateFlow<String?>(null)

    val pcSyncUi: StateFlow<PcSyncUiModel> = combine(
        combine(
            pairedPcs,
            syncCounts,
            _liveSyncProgress,
            _isSyncing,
            _discoveredPcs
        ) { pcs, counts, progress, syncing, discovered ->
            val primaryPc = pcs.firstOrNull()
            val derivedState: PcConnectionUiState = when {
                pcs.isEmpty() -> PcConnectionUiState.NO_PC_CONNECTED
                progress != null && syncing -> progress.uiState
                progress != null && progress.disconnectedWhileProcessing -> PcConnectionUiState.ANALYZING_ON_PC
                counts.processingCount > 0 -> PcConnectionUiState.ANALYZING_ON_PC
                counts.waitingCount > 0 || counts.failedCount > 0 -> PcConnectionUiState.PC_AVAILABLE
                else -> PcConnectionUiState.UP_TO_DATE
            }
            val subtitle = when {
                pcs.isEmpty() -> "Pair your Home PC over local Wi-Fi to analyze photos and videos."
                progress != null && (syncing || progress.disconnectedWhileProcessing) -> progress.phaseLabel
                primaryPc?.certMismatchBlocked == true -> "Security certificate changed on ${primaryPc.pcName}. Re-pair to resume."
                counts.failedCount > 0 -> "${counts.failedCount} items need a retry on ${primaryPc?.pcName ?: "your PC"}."
                counts.waitingCount > 0 -> "${counts.waitingCount} items waiting for ${primaryPc?.pcName ?: "your PC"}."
                else -> "All ${counts.readyCount} analyzed items are searchable offline."
            }
            PcSyncUiModel(
                uiState = derivedState,
                statusSubtitle = subtitle,
                isSyncing = syncing,
                transferFraction = progress?.transferFraction ?: if (derivedState == PcConnectionUiState.UP_TO_DATE) 1f else 0f,
                analysisFraction = progress?.analysisFraction ?: if (derivedState == PcConnectionUiState.UP_TO_DATE) 1f else 0f,
                stageProgress = progress?.stageProgress ?: PcStageProgress(),
                completedItems = progress?.completedItems ?: counts.readyCount,
                totalItems = progress?.totalItems ?: counts.totalEligible,
                disconnectedWhileProcessing = progress?.disconnectedWhileProcessing ?: false,
                discoveredPcs = discovered,
                currentStage = progress?.currentStage,
                activeBatches = progress?.activeBatches ?: 0,
                pcSelfHealingSummary = progress?.pcSelfHealingSummary
            )
        },
        _activePinProbe,
        _activePinPcName,
        _pcSelfHealingSummary
    ) { base, pinProbe, pinPcName, pcHeal ->
        base.copy(
            activePinProbe = pinProbe,
            activePinPcName = pinPcName,
            pcSelfHealingSummary = base.pcSelfHealingSummary ?: pcHeal
        )
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PcSyncUiModel())

    // Expose PIN probe reactively alongside pcSyncUi
    val activePinProbe: StateFlow<PinCertificateProbe?> = _activePinProbe.asStateFlow()
    val activePinPcName: StateFlow<String> = _activePinPcName.asStateFlow()

    // --- Backup Restore Preview & Global Undo Snackbar ---
    private val _restorePreview = MutableStateFlow<RestorePreview?>(null)
    val restorePreview: StateFlow<RestorePreview?> = _restorePreview.asStateFlow()

    private val _snackbar = MutableStateFlow<SnackbarNotification?>(null)
    val snackbar: StateFlow<SnackbarNotification?> = _snackbar.asStateFlow()

    private var searchJob: Job? = null
    private var syncJob: Job? = null
    private var identitySyncJob: Job? = null
    private var pendingPairJob: Job? = null
    private var pinProbeJob: Job? = null
    private var discoveryJob: Job? = null
    private var mediaReconcileJob: Job? = null
    private var mediaObserver: ContentObserver? = null
    private val mediaSyncMutex = Mutex()

    init {
        viewModelScope.launch {
            preferencesRepository.ensureDeviceId()
            embeddingEngine.refreshStatus()
            embeddingEngine.prewarmIfReady()
            runCatching {
                val report = repository.runSelfHealingPass(
                    isSyncActive = _isSyncing.value,
                    prefsRepo = preferencesRepository,
                    embeddingEngine = embeddingEngine
                )
                report.summaryMessageOrNull()?.let { _selfHealStatus.value = it }
            }
        }
        viewModelScope.launch {
            pairedPcs.collect { pcs ->
                val anyAutoSync = pcs.any { it.autoSyncWhileCharging && !it.certMismatchBlocked }
                PcAutoSyncWorker.scheduleOrCancel(appContext, anyAutoSync)
            }
        }
        // Re-run active search immediately whenever libraryRevision changes (exclusion, People edit, PC sync, external delete)
        viewModelScope.launch {
            repository.libraryRevision.collect {
                val activeQuery = _searchQuery.value
                if (activeQuery.isNotBlank()) {
                    searchJob?.cancel()
                    searchJob = viewModelScope.launch {
                        executeSearchImmediate(activeQuery)
                    }
                }
            }
        }
        // Observe live MediaStore additions & deletions from other apps (Camera, Google Photos, File Manager)
        mediaObserver = mediaLibrarySyncManager.registerMediaObserver {
            scheduleDebouncedLibraryReconcile()
        }
        syncDeviceMediaLibrary(silent = true)
        startPcDiscovery()
    }

    fun showMessage(message: String, undoEditUuid: String? = null) {
        _snackbar.value = SnackbarNotification(message = message, undoEditUuid = undoEditUuid)
    }

    fun dismissSnackbar() {
        _snackbar.value = null
    }

    // --- Scoped Detail Observers ---
    fun observeAlbumItems(volumeName: String, bucketId: String): Flow<List<TimelineMediaItem>> =
        repository.observeAlbumTimeline(volumeName, bucketId)

    fun observePersonItems(personId: Long): Flow<List<TimelineMediaItem>> =
        repository.observeMediaForPerson(personId)

    fun observeMomentsForMedia(mediaId: Long): Flow<List<VideoMomentEntity>> =
        repository.observeMomentsForMedia(mediaId)

    fun observeFacesForMedia(mediaId: Long): Flow<List<FaceEntity>> =
        repository.observeFacesForMedia(mediaId)

    fun observeMemoryNote(fileHash: String): Flow<MemoryNoteEntity?> =
        repository.observeMemoryNote(fileHash)

    fun observeIsFavorite(mediaId: Long): Flow<Boolean?> =
        repository.observeIsFavorite(mediaId)

    fun toggleFavorite(mediaId: Long) {
        if (mediaId <= 0L) return
        viewModelScope.launch {
            runCatching { repository.toggleFavorite(mediaId) }
                .onSuccess { isNowFav ->
                    showMessage(if (isNowFav) "Added to Favorites" else "Removed from Favorites")
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not update favorite")
                }
        }
    }

    fun observeClusterFaceTiles(pcId: String, pcPersonId: String): Flow<List<ClusterFaceTileRow>> =
        repository.observeClusterFaceTiles(pcId, pcPersonId)

    fun observePersonFaceTiles(personId: Long): Flow<List<ClusterFaceTileRow>> =
        repository.observePersonFaceTiles(personId)

    // --- Device Media Library Permission, Auto-Sync & External Deletion Cleanup ---
    fun refreshMediaPermissionAndSync(silent: Boolean = true) {
        _mediaAccessLevel.value = MediaLibrarySyncManager.evaluateMediaAccessLevel(appContext)
        syncDeviceMediaLibrary(silent = silent)
    }

    fun onMediaPermissionResult() {
        val level = MediaLibrarySyncManager.evaluateMediaAccessLevel(appContext)
        _mediaAccessLevel.value = level
        when (level) {
            MediaAccessLevel.FULL, MediaAccessLevel.LIMITED -> syncDeviceMediaLibrary(silent = false)
            MediaAccessLevel.DENIED -> showMessage("Photo & video access not granted")
        }
    }

    private fun scheduleDebouncedLibraryReconcile() {
        mediaReconcileJob?.cancel()
        mediaReconcileJob = viewModelScope.launch {
            delay(800L)
            syncDeviceMediaLibrary(silent = true)
        }
    }

    fun syncDeviceMediaLibrary(silent: Boolean = false) {
        viewModelScope.launch {
            var purgedHashes = emptyList<String>()
            mediaSyncMutex.withLock {
                val level = MediaLibrarySyncManager.evaluateMediaAccessLevel(appContext)
                _mediaAccessLevel.value = level
                if (level == MediaAccessLevel.DENIED && repository.dao.getAllMediaCopies().isEmpty()) {
                    return@launch
                }
                if (!silent) {
                    _isIngesting.value = true
                    _ingestionLabel.value = "Checking library..."
                }
                try {
                    val summary = mediaLibrarySyncManager.syncAndReconcile { label ->
                        if (!silent) _ingestionLabel.value = label
                    }
                    _mediaAccessLevel.value = summary.accessLevel
                    if (summary.addedOrUpdatedCount > 0) {
                        preferencesRepository.resetDismissedPendingBanner()
                    }
                    purgedHashes = summary.deletionResult.purgedFileHashes

                    if (!silent) {
                        val parts = mutableListOf<String>()
                        if (summary.addedOrUpdatedCount > 0) parts.add("${summary.addedOrUpdatedCount} added")
                        if (summary.deletionResult.removedCopyCount > 0) {
                            parts.add("${summary.deletionResult.removedCopyCount} deleted items cleaned up")
                        }
                        when {
                            parts.isNotEmpty() -> showMessage("Library updated: ${parts.joinToString(", ")}.")
                            summary.accessLevel == MediaAccessLevel.LIMITED -> showMessage("Showing your selected photos and videos.")
                            summary.accessLevel == MediaAccessLevel.FULL -> showMessage("Your library is up to date.")
                        }
                    } else if (summary.deletionResult.removedCopyCount > 0) {
                        val count = summary.deletionResult.removedCopyCount
                        showMessage("Cleaned up data for $count deleted ${if (count == 1) "item" else "items"}.")
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (!silent) showMessage("Could not refresh library: ${e.localizedMessage ?: "error"}")
                } finally {
                    if (!silent) {
                        _isIngesting.value = false
                        _ingestionLabel.value = ""
                    }
                }
            }

            // Write-ahead persist externally deleted hashes when paired PCs exist, then best-effort
            // notify reachable PCs and clear persisted hashes only when all paired PCs confirm.
            if (purgedHashes.isNotEmpty()) {
                try {
                    val allPcs = repository.dao.getAllPairedPcs()
                    if (allPcs.isNotEmpty()) {
                        preferencesRepository.addPendingDeletedHashes(purgedHashes)
                        var allRevoked = true
                        for (pc in allPcs) {
                            val ok = try {
                                !pc.certMismatchBlocked && pcSyncClient.revokeDeletedItemsOnPc(pc, purgedHashes)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Exception) {
                                false
                            }
                            if (!ok) allRevoked = false
                        }
                        if (allRevoked) {
                            preferencesRepository.removePendingDeletedHashes(purgedHashes)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    runCatching { preferencesRepository.addPendingDeletedHashes(purgedHashes) }
                }
            }
        }
    }

    // --- Legacy Optional SAF Folder / Picker Ingestion ---
    fun importPickerUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _isIngesting.value = true
            _ingestionLabel.value = "Adding ${uris.size} items..."
            try {
                val summary = metadataIngestor.ingestPickerUris(uris) { done, total ->
                    _ingestionLabel.value = "Adding $done of $total..."
                }
                preferencesRepository.resetDismissedPendingBanner()
                showMessage("Added ${summary.importedCount} items. Ready to browse now.")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                showMessage("Could not add some items: ${e.localizedMessage ?: "error"}")
            } finally {
                _isIngesting.value = false
                _ingestionLabel.value = ""
            }
        }
    }

    fun connectAndScanFolder(treeUri: Uri) {
        viewModelScope.launch {
            _isIngesting.value = true
            _ingestionLabel.value = "Scanning folder..."
            try {
                SafFolderScanner.persistTreePermission(appContext, treeUri)
                preferencesRepository.addConnectedFolderUri(treeUri.toString())
                val scan = SafFolderScanner.scanFolderTree(appContext, treeUri)
                if (scan.entries.isEmpty()) {
                    showMessage("No photos or videos found in ${scan.rootFolderName}.")
                } else {
                    val summary = metadataIngestor.ingestSafEntries(scan.entries) { done, total ->
                        _ingestionLabel.value = "Importing $done of $total from ${scan.rootFolderName}..."
                    }
                    preferencesRepository.resetDismissedPendingBanner()
                    showMessage("Connected ${scan.rootFolderName} (${summary.importedCount} items).")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                showMessage("Folder scan failed: ${e.localizedMessage ?: "error"}")
            } finally {
                _isIngesting.value = false
                _ingestionLabel.value = ""
            }
        }
    }

    fun rescanConnectedFolders() {
        viewModelScope.launch {
            val uris = preferencesRepository.preferences.first().connectedFolderUris
            if (uris.isEmpty()) {
                showMessage("No folders connected yet. Tap Connect folder to add one.")
                return@launch
            }
            _isIngesting.value = true
            var totalAdded = 0
            var failedFolders = 0
            try {
                for (raw in uris) {
                    try {
                        val treeUri = Uri.parse(raw)
                        _ingestionLabel.value = "Refreshing ${SafFolderScanner.resolveFolderLabel(appContext, treeUri)}..."
                        val scan = SafFolderScanner.scanFolderTree(appContext, treeUri)
                        if (scan.entries.isNotEmpty()) {
                            val summary = metadataIngestor.ingestSafEntries(scan.entries)
                            totalAdded += summary.importedCount
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        failedFolders++
                    }
                }
                val suffix = if (failedFolders > 0) " ($failedFolders inaccessible)" else ""
                showMessage("Refreshed connected folders ($totalAdded items checked)$suffix.")
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                showMessage("Refresh failed: ${e.localizedMessage ?: "error"}")
            } finally {
                _isIngesting.value = false
                _ingestionLabel.value = ""
            }
        }
    }

    fun disconnectConnectedFolder(uriString: String) {
        viewModelScope.launch {
            runCatching {
                val treeUri = Uri.parse(uriString)
                val label = SafFolderScanner.resolveFolderLabel(appContext, treeUri)
                preferencesRepository.removeConnectedFolderUri(uriString)
                runCatching {
                    appContext.contentResolver.releasePersistableUriPermission(
                        treeUri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                label
            }.onSuccess { label ->
                showMessage("Disconnected folder: $label")
            }.onFailure {
                if (it is CancellationException) throw it
                showMessage(it.localizedMessage ?: "Could not disconnect folder")
            }
        }
    }

    // --- Photos Multi-Select ---
    fun toggleSelection(mobileUri: String) {
        _selectedUris.update { cur -> if (mobileUri in cur) cur - mobileUri else cur + mobileUri }
    }

    fun clearSelection() {
        _selectedUris.value = emptySet()
    }

    fun moveSelectedToAlbum(albumName: String, targetBucketId: String? = null) {
        val uris = _selectedUris.value.toList()
        val cleanName = albumName.trim()
        if (uris.isEmpty() || cleanName.isEmpty()) return
        val matchedAlbum = targetBucketId?.takeIf { it.isNotBlank() }?.let { bid ->
            albums.value.firstOrNull { it.bucketId == bid }
        } ?: albums.value.firstOrNull { it.albumName.equals(cleanName, ignoreCase = true) }
        val resolvedName = matchedAlbum?.albumName ?: cleanName
        val bucketId = matchedAlbum?.bucketId
            ?: targetBucketId?.takeIf { it.isNotBlank() }
            ?: run {
                val slug = cleanName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24)
                val hash8 = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(cleanName.lowercase().toByteArray(Charsets.UTF_8))
                    .take(4)
                    .joinToString("") { "%02x".format(it) }
                if (slug.isNotEmpty()) "custom_${slug}_$hash8" else "custom_$hash8"
            }
        viewModelScope.launch {
            runCatching { repository.moveCopiesToAlbum(uris, resolvedName, bucketId) }
                .onSuccess {
                    clearSelection()
                    showMessage("Moved ${uris.size} items to $resolvedName")
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not move selected items")
                }
        }
    }

    fun removeSelectedFromApp() {
        val uris = _selectedUris.value.toList()
        if (uris.isEmpty()) return
        viewModelScope.launch {
            runCatching { repository.removeCopiesFromApp(uris) }
                .onSuccess {
                    clearSelection()
                    showMessage("Removed ${uris.size} items from AI Gallery (originals untouched)")
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not remove selected items")
                }
        }
    }

    fun removeSingleItemFromApp(mobileUri: String) {
        viewModelScope.launch {
            runCatching { repository.removeCopyFromApp(mobileUri) }
                .onSuccess { showMessage("Removed from AI Gallery. Restore anytime from Recently Removed.") }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not remove item")
                }
        }
    }

    fun restoreRemovedItem(mobileUri: String) {
        viewModelScope.launch {
            runCatching { repository.restoreRemovedCopy(mobileUri) }
                .onSuccess { showMessage("Restored item to your gallery") }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not restore item")
                }
        }
    }

    // --- Fast Offline Search (Debounced + Cancellable) ---
    fun updateSearchQuery(query: String, immediate: Boolean = false, allowSmartRewrite: Boolean = false) {
        _searchQuery.value = query
        _droppedFilters.value = emptySet()
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchResponse.value = null
            _isSearching.value = false
            return
        }
        searchJob = viewModelScope.launch {
            if (!immediate) delay(180L)
            executeSearchImmediate(query, allowSmartRewrite = allowSmartRewrite)
        }
    }

    fun submitSearchQuery(query: String) {
        val trimmed = query.trim()
        _searchQuery.value = trimmed
        if (trimmed.isNotEmpty()) {
            viewModelScope.launch { preferencesRepository.addRecentSearch(trimmed) }
            updateSearchQuery(trimmed, immediate = true, allowSmartRewrite = true)
        }
    }

    fun toggleDropFilter(filterKey: String) {
        _droppedFilters.update { cur -> if (filterKey in cur) cur - filterKey else cur + filterKey }
        if (_searchQuery.value.isNotBlank()) {
            searchJob?.cancel()
            searchJob = viewModelScope.launch { executeSearchImmediate(_searchQuery.value) }
        }
    }

    fun setIncludeScreenshotsInSearch(include: Boolean) {
        _includeScreenshotsOverride.value = include
        if (_searchQuery.value.isNotBlank()) {
            searchJob?.cancel()
            searchJob = viewModelScope.launch { executeSearchImmediate(_searchQuery.value) }
        }
    }

    fun removeRecentSearch(query: String) {
        viewModelScope.launch { preferencesRepository.removeRecentSearch(query) }
    }

    fun clearRecentSearches() {
        viewModelScope.launch { preferencesRepository.clearRecentSearches() }
    }

    private suspend fun executeSearchImmediate(query: String, allowSmartRewrite: Boolean = false) {
        _isSearching.value = true
        try {
            val prefs = preferencesRepository.preferences.first()
            val includeShots = _includeScreenshotsOverride.value ?: !prefs.hideScreenshotsDefault
            val resp = hybridRanker.search(
                rawQuery = query,
                includeScreenshots = includeShots,
                droppedFilterKeys = _droppedFilters.value,
                allowSmartRewrite = allowSmartRewrite
            )
            if (_searchQuery.value == query) {
                _searchResponse.value = resp
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (_searchQuery.value == query) {
                showMessage("Search error: ${e.localizedMessage ?: "try again"}")
            }
        } finally {
            if (_searchQuery.value == query || _searchQuery.value.isBlank()) {
                _isSearching.value = false
            }
        }
    }

    // --- People & PC Identity Link Actions (with Undo & automatic Phone→PC background sync) ---
    private fun handleEditResult(res: EditActionResult) {
        showMessage(res.message, undoEditUuid = res.editUuid.takeIf { it.isNotBlank() })
        scheduleBackgroundIdentitySync()
    }

    /**
     * Debounces rapid naming/merge/split/review edits and quietly pushes them to paired PCs
     * over LAN (even when 0 new photos need uploading). Silent on offline PCs so edits stay
     * marked `syncPending` and sync automatically on next connection.
     */
    private fun scheduleBackgroundIdentitySync() {
        identitySyncJob?.cancel()
        identitySyncJob = viewModelScope.launch {
            delay(1_200L)
            if (_isSyncing.value) return@launch
            val pcs = runCatching { repository.dao.getAllPairedPcs() }.getOrDefault(emptyList())
                .filter {
                    !it.certMismatchBlocked &&
                        com.example.security.SecureTokenCipher.hasUsableSessionToken(it.sessionToken)
                }
            if (pcs.isEmpty()) return@launch
            val deviceId = runCatching { preferencesRepository.ensureDeviceId() }.getOrNull() ?: return@launch
            _isIdentitySyncing.value = true
            try {
                for (pc in pcs) {
                    val matchedHost = _discoveredPcs.value.firstOrNull {
                        it.pcId == pc.pcId || it.tlsSha256.equals(pc.tlsSha256, ignoreCase = true)
                    }?.host
                    runCatching {
                        pcSyncClient.syncIdentityEditsOnly(
                            deviceId = deviceId,
                            pc = pc,
                            resolvedHostOverride = matchedHost
                        )
                    }
                }
            } finally {
                _isIdentitySyncing.value = false
            }
        }
    }

    /**
     * Immediately synchronizes pending phone-side face reviews and person renames with paired PCs
     * without waiting for a full media transfer batch.
     */
    fun syncIdentityNamesNow(pcId: String? = null) {
        if (_isIdentitySyncing.value || _isSyncing.value) return
        identitySyncJob?.cancel()
        identitySyncJob = viewModelScope.launch {
            val allPcs = runCatching { repository.dao.getAllPairedPcs() }.getOrDefault(emptyList())
            val eligiblePcs = allPcs.filter {
                (pcId == null || it.pcId == pcId) &&
                    !it.certMismatchBlocked &&
                    com.example.security.SecureTokenCipher.hasUsableSessionToken(it.sessionToken)
            }
            if (eligiblePcs.isEmpty()) {
                val msg = if (allPcs.any { it.certMismatchBlocked }) {
                    "Re-pair your PC first — security fingerprint changed."
                } else {
                    "Pair your Home PC first to sync face names and review decisions."
                }
                showMessage(msg)
                return@launch
            }
            val deviceId = runCatching { preferencesRepository.ensureDeviceId() }.getOrNull() ?: return@launch
            _isIdentitySyncing.value = true
            try {
                var syncedCount = 0
                for (pc in eligiblePcs) {
                    val matchedHost = _discoveredPcs.value.firstOrNull {
                        it.pcId == pc.pcId || it.tlsSha256.equals(pc.tlsSha256, ignoreCase = true)
                    }?.host
                    val ok = runCatching {
                        pcSyncClient.syncIdentityEditsOnly(
                            deviceId = deviceId,
                            pc = pc,
                            resolvedHostOverride = matchedHost
                        )
                    }.getOrDefault(false)
                    if (ok) syncedCount++
                }
                if (syncedCount == eligiblePcs.size) {
                    val targetLabel = if (eligiblePcs.size == 1) eligiblePcs.first().pcName else "$syncedCount PCs"
                    showMessage("Face names and review decisions synced with $targetLabel")
                } else if (syncedCount > 0) {
                    showMessage("Synced with $syncedCount of ${eligiblePcs.size} PCs — remaining changes stay queued")
                } else {
                    showMessage("Home PC unreachable right now — edits stay queued and will auto-sync")
                }
            } finally {
                _isIdentitySyncing.value = false
            }
        }
    }

    fun namePcPersonGroup(
        pcId: String,
        pcPersonId: String,
        displayName: String,
        relationship: String? = null,
        isSelf: Boolean = false,
        customAliases: List<String> = emptyList()
    ) {
        viewModelScope.launch {
            runCatching {
                repository.namePcPersonGroup(pcId, pcPersonId, displayName, relationship, isSelf, customAliases)
            }.onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not save name")
                }
        }
    }

    fun linkPcGroupToExistingPerson(pcId: String, pcPersonId: String, targetPersonId: Long) {
        viewModelScope.launch {
            runCatching {
                repository.linkPcGroupToExistingPerson(pcId, pcPersonId, targetPersonId)
            }.onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not link person")
                }
        }
    }

    fun splitPcPersonGroup(pcId: String, pcPersonId: String) {
        viewModelScope.launch {
            runCatching { repository.splitOrRejectPcPersonGroup(pcId, pcPersonId) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Action failed")
                }
        }
    }

    fun hidePcPersonGroup(pcId: String, pcPersonId: String) {
        viewModelScope.launch {
            runCatching { repository.hidePcPersonGroup(pcId, pcPersonId) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Action failed")
                }
        }
    }

    fun renameOrUpdatePerson(
        personId: Long,
        displayName: String?,
        relationship: String?,
        isSelf: Boolean,
        customAliases: List<String>
    ) {
        viewModelScope.launch {
            runCatching {
                repository.renameOrUpdatePerson(personId, displayName, relationship, isSelf, customAliases)
            }.onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not update person")
                }
        }
    }

    fun mergePeople(targetPersonId: Long, sourcePersonIds: List<Long>) {
        viewModelScope.launch {
            runCatching { repository.mergePeople(targetPersonId, sourcePersonIds) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Merge failed")
                }
        }
    }

    fun markDifferentPeople(personAId: Long, personBId: Long) {
        viewModelScope.launch {
            runCatching { repository.markDifferentPeople(personAId, personBId) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not mark different")
                }
        }
    }

    fun hidePerson(personId: Long, hide: Boolean) {
        viewModelScope.launch {
            runCatching { repository.hidePerson(personId, hide) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not update person visibility")
                }
        }
    }

    fun reassignFace(faceId: Long, targetPersonId: Long?) {
        viewModelScope.launch {
            runCatching { repository.reassignFace(faceId, targetPersonId) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not reassign face")
                }
        }
    }

    fun assignFaceToNewPerson(
        faceId: Long,
        displayName: String,
        relationship: String? = null,
        isSelf: Boolean = false,
        customAliases: List<String> = emptyList()
    ) {
        viewModelScope.launch {
            runCatching {
                repository.assignFaceToNewPerson(faceId, displayName, relationship, isSelf, customAliases)
            }.onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not assign face to new person")
                }
        }
    }

    fun reviewUncertainFace(faceId: Long, approve: Boolean) {
        viewModelScope.launch {
            runCatching { repository.reviewUncertainFace(faceId, approve) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not save face review")
                }
        }
    }

    fun undoLastEdit(editUuid: String) {
        viewModelScope.launch {
            runCatching { repository.undoEdit(editUuid) }
                .onSuccess { ok ->
                    if (ok) {
                        showMessage("Change undone")
                        scheduleBackgroundIdentitySync()
                    }
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not undo change")
                }
        }
    }

    // --- Face Cluster Management & Family Aliases ---
    fun quickTagClusterWithFamilyAlias(
        pcId: String,
        pcPersonId: String,
        displayName: String,
        relationshipKey: String? = null,
        extraAliases: List<String> = emptyList(),
        isSelf: Boolean = false,
        mergeIntoExistingPersonId: Long? = null
    ) {
        viewModelScope.launch {
            runCatching {
                repository.quickTagClusterWithFamilyAlias(
                    pcId = pcId,
                    pcPersonId = pcPersonId,
                    displayName = displayName,
                    relationshipKey = relationshipKey,
                    extraAliases = extraAliases,
                    isSelf = isSelf,
                    mergeIntoExistingPersonId = mergeIntoExistingPersonId
                )
            }.onSuccess {
                handleEditResult(it)
            }.onFailure {
                if (it is CancellationException) throw it
                showMessage(it.localizedMessage ?: "Could not tag face group")
            }
        }
    }

    fun addFamilyAliasToPerson(
        personId: Long,
        alias: String,
        relationshipKey: String? = null,
        extraAliases: List<String> = emptyList()
    ) {
        viewModelScope.launch {
            runCatching {
                repository.addFamilyAliasToPerson(personId, alias, relationshipKey, extraAliases)
            }.onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not add family alias")
                }
        }
    }

    fun mergeUnnamedClusters(
        targetPcId: String,
        targetPcPersonId: String,
        sourcePcId: String,
        sourcePcPersonId: String
    ) {
        viewModelScope.launch {
            runCatching {
                repository.mergeUnnamedClusters(targetPcId, targetPcPersonId, sourcePcId, sourcePcPersonId)
            }.onSuccess {
                handleEditResult(it)
            }.onFailure {
                if (it is CancellationException) throw it
                showMessage(it.localizedMessage ?: "Could not merge face groups")
            }
        }
    }

    fun splitFacesFromCluster(pcId: String, pcPersonId: String, faceIds: List<Long>) {
        viewModelScope.launch {
            runCatching {
                repository.splitFacesFromCluster(pcId, pcPersonId, faceIds)
            }.onSuccess {
                handleEditResult(it)
            }.onFailure {
                if (it is CancellationException) throw it
                showMessage(it.localizedMessage ?: "Could not split faces")
            }
        }
    }

    fun splitFacesFromPerson(
        personId: Long,
        faceIds: List<Long>,
        newPersonName: String? = null,
        newRelationship: String? = null,
        newAliases: List<String> = emptyList()
    ) {
        viewModelScope.launch {
            runCatching {
                repository.splitFacesFromPerson(personId, faceIds, newPersonName, newRelationship, newAliases)
            }.onSuccess {
                handleEditResult(it)
            }.onFailure {
                if (it is CancellationException) throw it
                showMessage(it.localizedMessage ?: "Could not split faces")
            }
        }
    }

    // --- Viewer Actions ---
    fun saveMemoryNote(fileHash: String, body: String) {
        viewModelScope.launch {
            runCatching { repository.saveMemoryNote(fileHash, body) }
                .onSuccess { showMessage(if (body.isBlank()) "Memory note cleared" else "Memory note saved") }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not save memory note")
                }
        }
    }

    fun addManualVideoCaption(mediaId: Long, startSec: Double, endSec: Double, transcript: String) {
        viewModelScope.launch {
            runCatching { repository.addManualVideoCaption(mediaId, startSec, endSec, transcript) }
                .onSuccess { showMessage("Protected caption saved") }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not save caption")
                }
        }
    }

    fun reportIncorrectResult(mediaId: Long, reason: String = "Incorrect match") {
        viewModelScope.launch {
            runCatching { repository.reportIncorrectResult(mediaId, reason) }
                .onSuccess { handleEditResult(it) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not submit report")
                }
        }
    }

    fun exportVideoClip(sourceUri: Uri, startSec: Double, endSec: Double, title: String) {
        viewModelScope.launch {
            val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
            val endMs = (endSec * 1000.0).toLong().coerceAtLeast(startMs + 500L)
            when (val result = clipExporter.exportMomentClip(sourceUri, startMs, endMs)) {
                is ClipExportResult.Success -> {
                    showMessage("Exported clip: ${result.exportedFile.name}")
                    _exportedClipShareUri.tryEmit(result.contentUri)
                }
                is ClipExportResult.Failure -> showMessage("Clip export failed: ${result.message}")
            }
        }
    }

    // --- Albums & PC Privacy Controls ---
    fun setAlbumPcAllowed(volumeName: String, bucketId: String, albumName: String, allowPc: Boolean) {
        viewModelScope.launch {
            runCatching {
                val deviceId = preferencesRepository.ensureDeviceId()
                if (allowPc) {
                    repository.reincludeAlbum(volumeName, bucketId, albumName)
                    "PC analysis enabled for $albumName"
                } else {
                    val revokedHashes = repository.excludeAlbum(deviceId, volumeName, bucketId, albumName)
                    val allPcs = repository.dao.getAllPairedPcs()
                    if (allPcs.isNotEmpty() && revokedHashes.isNotEmpty()) {
                        var allCleaned = true
                        for (pc in allPcs) {
                            val ok = !pc.certMismatchBlocked &&
                                pcSyncClient.revokeExcludedItemsOnPc(
                                    pc = pc,
                                    fileHashes = revokedHashes,
                                    volumeName = volumeName,
                                    bucketId = bucketId,
                                    markCleanedOnSuccess = false
                                )
                            if (!ok) allCleaned = false
                        }
                        if (allCleaned) {
                            repository.updateExcludedAlbumCleanupState(volumeName, bucketId, "cleaned")
                            "$albumName excluded and cleaned up on your PC."
                        } else {
                            "$albumName excluded. PC cleanup will finish next time you connect."
                        }
                    } else {
                        "$albumName excluded from PC analysis and search. Still browsable here."
                    }
                }
            }.onSuccess { msg -> showMessage(msg) }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Could not update album permission")
                }
        }
    }

    // --- PC Discovery, Pairing & Sync ---
    fun startPcDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = viewModelScope.launch {
            try {
                pcSyncClient.discoverLocalHelpers().collect { hosts ->
                    _discoveredPcs.value = hosts
                }
            } catch (_: Exception) {
            }
        }
    }

    fun pairFromQrPayload(rawQr: String): Boolean {
        val parsed = PcSyncClient.parseQrPairingPayload(rawQr)
        return parsed.fold(
            onSuccess = { payload ->
                pendingPairJob = viewModelScope.launch {
                    runCatching {
                        repository.savePairedPc(
                            PairedPcEntity(
                                pcId = payload.pcId,
                                pcName = payload.pcName,
                                hostHint = payload.host,
                                port = payload.port,
                                tlsSha256 = payload.tlsSha256,
                                sessionToken = payload.sessionToken,
                                certMismatchBlocked = false
                            )
                        )
                    }.onSuccess {
                        showMessage("Connected to ${payload.pcName}")
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        showMessage(err.localizedMessage ?: "Could not save paired PC")
                    }
                }
                true
            },
            onFailure = { err ->
                showMessage(err.localizedMessage ?: "Invalid pairing QR code")
                false
            }
        )
    }

    fun probePinPairing(host: String, port: Int, pin: String, pcName: String = "Home PC") {
        pinProbeJob?.cancel()
        pinProbeJob = viewModelScope.launch {
            _activePinPcName.value = pcName.ifBlank { "Home PC" }
            val result = pcSyncClient.probeCertificateForPinPairing(host, port, pin)
            result.onSuccess { probe ->
                _activePinProbe.value = probe
            }.onFailure { err ->
                if (err is CancellationException) throw err
                showMessage(err.localizedMessage ?: "Could not reach PC at $host:$port")
            }
        }
    }

    fun cancelPinProbe() {
        pinProbeJob?.cancel()
        pinProbeJob = null
        _activePinProbe.value = null
    }

    fun confirmPinPairing() {
        val probe = _activePinProbe.value ?: return
        if (pendingPairJob?.isActive == true) return
        pendingPairJob = viewModelScope.launch {
            runCatching {
                val deviceId = preferencesRepository.ensureDeviceId()
                val paired = pcSyncClient.exchangePinForToken(probe, deviceId, _activePinPcName.value).getOrThrow()
                repository.savePairedPc(
                    PairedPcEntity(
                        pcId = paired.pcId,
                        pcName = paired.pcName,
                        hostHint = paired.host,
                        port = paired.port,
                        tlsSha256 = paired.tlsSha256,
                        sessionToken = paired.sessionToken,
                        certMismatchBlocked = false
                    )
                )
                paired
            }.onSuccess { paired ->
                _activePinProbe.value = null
                showMessage("Connected to ${paired.pcName}")
            }.onFailure { err ->
                if (err is CancellationException) throw err
                showMessage(err.localizedMessage ?: "PIN pairing failed")
            }
        }
    }

    fun syncNow(pcId: String? = null) {
        val prevJob = syncJob
        lateinit var currentJob: Job
        currentJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                prevJob?.cancelAndJoin()
                pendingPairJob?.join()
                val targetPc = repository.dao.getAllPairedPcs().firstOrNull { pcId == null || it.pcId == pcId }
                    ?: pairedPcs.value.firstOrNull { pcId == null || it.pcId == pcId }
                if (targetPc == null) {
                    showMessage("Connect a Home PC first to start analysis.")
                    return@launch
                }
                _isSyncing.value = true
                val deviceId = preferencesRepository.ensureDeviceId()
                val matchedHost = _discoveredPcs.value.firstOrNull {
                    it.pcId == targetPc.pcId ||
                        it.tlsSha256.equals(targetPc.tlsSha256, ignoreCase = true)
                }?.host

                val outcome = pcSyncClient.syncWithPairedPc(
                    deviceId = deviceId,
                    pc = targetPc,
                    resolvedHostOverride = matchedHost,
                    onProgress = { upd ->
                        if (syncJob === currentJob) {
                            _liveSyncProgress.value = upd
                        }
                    }
                )
                when (outcome) {
                    is SyncRunOutcome.Success -> {
                        outcome.pcSelfHealingSummary?.let { _pcSelfHealingSummary.value = it }
                        showMessage(outcome.message)
                    }
                    is SyncRunOutcome.CertificateMismatch -> {
                        _liveSyncProgress.value = null
                        showMessage(
                            "Security fingerprint changed on ${targetPc.pcName}. Re-pair before syncing."
                        )
                    }
                    is SyncRunOutcome.IncompatibleVersion -> {
                        _liveSyncProgress.value = null
                        showMessage(outcome.message)
                    }
                    is SyncRunOutcome.Error -> {
                        if (outcome.disconnectedWhileProcessing) {
                            _liveSyncProgress.value = SyncProgressUpdate(
                                uiState = PcConnectionUiState.ANALYZING_ON_PC,
                                phaseLabel = PcSyncClient.DISCONNECTED_PROCESSING_MESSAGE,
                                transferFraction = 1f,
                                analysisFraction = 0.5f,
                                disconnectedWhileProcessing = true
                            )
                        } else {
                            _liveSyncProgress.value = null
                        }
                        showMessage(outcome.message)
                    }
                }
            } catch (ce: CancellationException) {
                if (syncJob === currentJob) {
                    showMessage("Transfer paused. Progress is saved to resume anytime.")
                }
                throw ce
            } catch (e: Exception) {
                if (syncJob === currentJob) {
                    _liveSyncProgress.value = null
                    showMessage(e.localizedMessage ?: "Sync interrupted — tap Sync now to retry.")
                }
            } finally {
                if (syncJob === currentJob) {
                    _isSyncing.value = false
                    syncJob = null
                }
            }
        }
        syncJob = currentJob
        currentJob.start()
    }

    fun pauseSync(showPausedMessage: Boolean = true) {
        val active = syncJob
        val wasActive = active?.isActive == true
        syncJob = null
        active?.cancel()
        _isSyncing.value = false
        if (showPausedMessage && wasActive) {
            showMessage("Transfer paused. Progress is saved to resume anytime.")
        }
    }

    fun retryFailedItems() {
        viewModelScope.launch {
            runCatching {
                val primaryPc = repository.dao.getAllPairedPcs().firstOrNull()
                    ?: pairedPcs.value.firstOrNull()
                preferencesRepository.clearMediaAutoRetryStates()
                repository.retryFailedPcItems(primaryPc?.pcId)
                primaryPc
            }.onSuccess { primaryPc ->
                showMessage("Queued failed items for retry")
                if (primaryPc != null) syncNow(primaryPc.pcId)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                showMessage(err.localizedMessage ?: "Could not queue failed items for retry")
            }
        }
    }

    fun setAutoSyncWhileCharging(pcId: String, enabled: Boolean) {
        viewModelScope.launch {
            runCatching { repository.setPairedPcAutoSync(pcId, enabled) }
                .onSuccess { showMessage(if (enabled) "Auto-sync while charging enabled" else "Auto-sync disabled") }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    showMessage(err.localizedMessage ?: "Could not update auto-sync preference")
                }
        }
    }

    fun setVideoUploadMode(pcId: String, mode: String) {
        viewModelScope.launch {
            runCatching { repository.setPairedPcVideoUploadMode(pcId, mode) }
                .onSuccess { showMessage(if (mode == "original") "Sending original video files" else "Sending faster 720p video copies") }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    showMessage(err.localizedMessage ?: "Could not update video transfer preference")
                }
        }
    }

    fun forgetPc(pcId: String) {
        viewModelScope.launch {
            val active = syncJob
            syncJob = null
            active?.cancel()
            _isSyncing.value = false
            active?.join()
            pendingPairJob?.join()
            runCatching { repository.forgetPairedPc(pcId) }
                .onSuccess {
                    _liveSyncProgress.value = null
                    showMessage("Disconnected PC from this phone")
                }
                .onFailure { err ->
                    if (err is CancellationException) throw err
                    showMessage(err.localizedMessage ?: "Could not disconnect PC")
                }
        }
    }

    // --- Backup & Restore ---
    suspend fun buildBackupJson(): String {
        val deviceId = preferencesRepository.ensureDeviceId()
        return backupRestoreManager.exportBackupJson(deviceId)
    }

    fun previewRestoreJson(rawJson: String) {
        viewModelScope.launch {
            backupRestoreManager.previewRestore(rawJson)
                .onSuccess { _restorePreview.value = it }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Invalid backup file")
                }
        }
    }

    fun applyRestorePreview() {
        val preview = _restorePreview.value ?: return
        viewModelScope.launch {
            backupRestoreManager.applyRestore(preview)
                .onSuccess { out ->
                    _restorePreview.value = null
                    showMessage("Restored ${out.peopleApplied} people and ${out.notesApplied} notes")
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Restore failed")
                }
        }
    }

    fun clearRestorePreview() {
        _restorePreview.value = null
    }

    // --- Optional Query-Only Search Model ---
    fun downloadEmbeddingModel() {
        viewModelScope.launch {
            embeddingEngine.downloadModelOnce()
                .onSuccess { showMessage("Offline semantic search model ready") }
                .onFailure {
                    if (it is CancellationException) throw it
                    showMessage(it.localizedMessage ?: "Download interrupted")
                }
        }
    }

    fun removeEmbeddingModel() {
        viewModelScope.launch {
            embeddingEngine.removeModelPack()
            hybridRanker.clearCaches()
            showMessage("Removed offline semantic search model")
        }
    }

    // --- Preferences & Appearance ---
    fun setThemeMode(mode: AppThemeMode) {
        viewModelScope.launch { preferencesRepository.setThemeMode(mode) }
    }

    fun setGridColumns(columns: Int) {
        viewModelScope.launch { preferencesRepository.setGridColumns(columns) }
    }

    fun setLargeThumbnails(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setLargeThumbnailsEnabled(enabled) }
    }

    fun setReducedMotion(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setReducedMotionEnabled(enabled) }
    }

    fun setShowTechnicalSearchDetails(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setShowTechnicalSearchDetails(enabled) }
    }

    fun setHideScreenshotsDefault(hide: Boolean) {
        viewModelScope.launch { preferencesRepository.setHideScreenshotsDefault(hide) }
    }

    fun setCaptionsDefault(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setCaptionsEnabledDefault(enabled) }
    }

    fun dismissPendingBanner(currentPendingCount: Int) {
        viewModelScope.launch { preferencesRepository.dismissPendingBanner(currentPendingCount) }
    }

    override fun onCleared() {
        super.onCleared()
        mediaObserver?.let { mediaLibrarySyncManager.unregisterMediaObserver(it) }
        mediaObserver = null
        mediaReconcileJob?.cancel()
        searchJob?.cancel()
        syncJob?.cancel()
        pendingPairJob?.cancel()
        pinProbeJob?.cancel()
        identitySyncJob?.cancel()
        discoveryJob?.cancel()
        embeddingEngine.closeEngineAsync()
    }
}
