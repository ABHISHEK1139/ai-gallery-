package com.example.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ai.EmbeddingGemmaEngine
import com.example.ai.EmbeddingModelStatus
import com.example.ai.OnDeviceAnalyzer
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.RestorePreview
import com.example.data.db.AlbumSummary
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoSegmentEntity
import com.example.data.prefs.OperatingMode
import com.example.data.prefs.PreferencesRepository
import com.example.data.prefs.UserPreferences
import com.example.domain.LibraryQualityCounts
import com.example.domain.SettingsConflictGuard
import com.example.media.ClipExportResult
import com.example.media.MediaClipExporter
import com.example.media.VoiceAvailabilityChecker
import com.example.media.VoiceCapabilityInfo
import com.example.search.HybridRanker
import com.example.search.SearchResponse
import com.example.sync.DiscoveredPcHost
import com.example.sync.LocalIndexWorker
import com.example.sync.PcAutoSyncWorker
import com.example.sync.PcSyncClient
import com.example.sync.PinCertificateProbe
import com.example.sync.SyncProgressUpdate
import com.example.sync.SyncRunOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SnackbarEvent(
    val message: String,
    val undoEditUuid: String? = null,
    val undoRemovedUri: String? = null
)

data class SearchUiState(
    val query: String = "",
    val voiceTranscriptRaw: String? = null,
    val includeScreenshots: Boolean = false,
    val droppedFilterKeys: Set<String> = emptySet(),
    val isSearching: Boolean = false,
    val response: SearchResponse? = null,
    val voiceCapability: VoiceCapabilityInfo
)

data class IngestProgressState(
    val isRunning: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val statusText: String = ""
)

data class SyncUiState(
    val isSyncing: Boolean = false,
    val progress: SyncProgressUpdate? = null,
    val discoveredHosts: List<DiscoveredPcHost> = emptyList(),
    val pendingPinProbe: PinCertificateProbe? = null,
    val pinProbeError: String? = null,
    val postPairingConsentPc: PairedPcEntity? = null,
    val proxyFailures: List<com.example.sync.ProxyConversionFailure> = emptyList(),
    val proxyFailurePcId: String? = null,
    val lastMessage: String? = null
)

class GalleryViewModel(application: Application) : AndroidViewModel(application) {

    private val database = GalleryDatabase.create(application)
    val repository = GalleryRepository(database)
    private val preferencesRepository = PreferencesRepository(application)
    val embeddingEngine = EmbeddingGemmaEngine(application)
    private val analyzer = OnDeviceAnalyzer(application, repository, embeddingEngine)
    private val ranker = HybridRanker(repository.dao, repository.ftsManager, embeddingEngine = embeddingEngine)
    val syncClient = PcSyncClient(application, repository)
    val backupManager = BackupRestoreManager(repository)
    val clipExporter = MediaClipExporter(application)

    val embeddingModelStatus: StateFlow<EmbeddingModelStatus> = embeddingEngine.status

    val embeddedMediaCount: StateFlow<Int> = repository.embeddedMediaCount.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        0
    )

    val qualityCounts: StateFlow<LibraryQualityCounts> = repository.qualityCounts.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        LibraryQualityCounts()
    )

    private val _modeTransitionNotice = MutableStateFlow<String?>(null)
    val modeTransitionNotice: StateFlow<String?> = _modeTransitionNotice.asStateFlow()

    val preferences: StateFlow<UserPreferences> = preferencesRepository.preferences.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        UserPreferences()
    )

    val timeline: StateFlow<List<TimelineMediaItem>> = repository.activeTimeline.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val removedCopies: StateFlow<List<TimelineMediaItem>> = repository.removedCopies.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val albums: StateFlow<List<AlbumSummary>> = repository.albums.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val people: StateFlow<List<PersonWithCount>> = repository.peopleWithCounts.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val personRejections: StateFlow<List<PersonRejectionEntity>> = repository.personRejections.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val distinctPlaces: StateFlow<List<String>> = repository.distinctPlaces.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val pairedPcs: StateFlow<List<PairedPcEntity>> = repository.pairedPcs.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val recentSyncBatches: StateFlow<List<SyncBatchEntity>> = repository.recentSyncBatches.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    val pickerGrantCount: StateFlow<Int> = repository.pickerGrantCount.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        0
    )

    private val _searchState = MutableStateFlow(
        SearchUiState(voiceCapability = VoiceAvailabilityChecker.check(application))
    )
    val searchState: StateFlow<SearchUiState> = _searchState.asStateFlow()

    private val _ingestProgress = MutableStateFlow(IngestProgressState())
    val ingestProgress: StateFlow<IngestProgressState> = _ingestProgress.asStateFlow()

    private val _syncState = MutableStateFlow(SyncUiState())
    val syncState: StateFlow<SyncUiState> = _syncState.asStateFlow()

    private val _restorePreview = MutableStateFlow<RestorePreview?>(null)
    val restorePreview: StateFlow<RestorePreview?> = _restorePreview.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<SnackbarEvent>(extraBufferCapacity = 4)
    val snackbarEvents: SharedFlow<SnackbarEvent> = _snackbarEvents.asSharedFlow()

    private var syncJob: Job? = null
    private var discoveryJob: Job? = null
    private var activeIndexJob: Job? = null
    private var searchJob: Job? = null
    private var lastAutoScanMs: Long = 0L

    init {
        viewModelScope.launch {
            preferencesRepository.ensureDeviceId()
            syncAutoSyncSchedule()
            try {
                embeddingEngine.prewarmIfReady()
            } catch (_: Throwable) {
            }
        }
        // Automatically refresh active search results whenever timeline finishes indexing new items
        viewModelScope.launch {
            timeline.collect { items ->
                if (items.isNotEmpty() && _searchState.value.query.isNotBlank()) {
                    runSearch(debounceMs = 250L)
                }
            }
        }
    }

    private suspend fun syncAutoSyncSchedule(modeOverride: OperatingMode? = null) {
        val mode = modeOverride ?: preferencesRepository.preferences.first().operatingMode
        val pcs = withContext(Dispatchers.IO) { repository.dao.getAllPairedPcs() }
        val hasAutoSyncPc = pcs.any { it.autoSyncWhileCharging && !it.certMismatchBlocked }
        PcAutoSyncWorker.scheduleOrCancel(getApplication(), mode, hasAutoSyncPc)
    }

    private fun isLocalPaused(): Boolean = preferences.value.localIndexingPaused

    fun pauseLocalIndexing() {
        activeIndexJob?.cancel()
        activeIndexJob = null
        _ingestProgress.value = IngestProgressState()
        viewModelScope.launch {
            preferencesRepository.setLocalIndexingPaused(true)
            LocalIndexWorker.scheduleOrCancel(getApplication(), preferences.value.operatingMode, isPaused = true)
            emitSnackbar("Local indexing paused — resume anytime")
        }
    }

    fun resumeLocalIndexing() {
        viewModelScope.launch {
            preferencesRepository.setLocalIndexingPaused(false)
            val prefs = preferences.value
            val app = getApplication<Application>()
            LocalIndexWorker.scheduleOrCancel(app, prefs.operatingMode, isPaused = false)
            if (activeIndexJob?.isActive == true) return@launch
            activeIndexJob = launch {
                val currentJob = coroutineContext[Job]
                try {
                    resumePendingAnalysisInternal()
                    if (!isLocalPaused() && prefs.connectedFolderUris.isNotEmpty()) {
                        scanAndImportNewFolderEntries(silentIfEmpty = true)
                    }
                    if (!isLocalPaused() && embeddingEngine.isModelReady()) {
                        analyzer.backfillMissingEmbeddingsOnDevice(isPaused = ::isLocalPaused)
                    }
                } finally {
                    if (activeIndexJob === currentJob) {
                        _ingestProgress.value = IngestProgressState()
                    }
                }
            }
        }
    }

    fun toggleLocalIndexingPaused() {
        if (preferences.value.localIndexingPaused) resumeLocalIndexing() else pauseLocalIndexing()
    }

    /**
     * Automatically resumes any half-analyzed items (e.g. if the user closed/locked their phone mid-analysis)
     * AND silently checks connected gallery folders for newly captured photos & videos on app launch/resume.
     * Shows zero UI or progress banners when everything is already up to date.
     */
    fun autoRefreshConnectedFoldersIfNeeded(force: Boolean = false) {
        if (activeIndexJob?.isActive == true) return
        val nowMs = System.currentTimeMillis()
        if (!force && nowMs - lastAutoScanMs < 10_000L) return
        lastAutoScanMs = nowMs

        activeIndexJob = viewModelScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                // Always read real persisted DataStore preferences (never cold-start default emptySet!)
                val prefs = preferencesRepository.preferences.first()
                if (prefs.localIndexingPaused) return@launch

                // 1. Always resume any interrupted or half-analyzed items first!
                resumePendingAnalysisInternal(prefs)
                // 2. Then check connected gallery folders for newly added photos & videos
                if (!isLocalPaused() && prefs.connectedFolderUris.isNotEmpty()) {
                    scanAndImportNewFolderEntries(silentIfEmpty = true, prefsOverride = prefs)
                }
                // 3. Backfill optional EmbeddingGemma vectors silently if pack is installed
                if (!isLocalPaused() && embeddingEngine.isModelReady()) {
                    analyzer.backfillMissingEmbeddingsOnDevice(isPaused = ::isLocalPaused)
                }
            } finally {
                if (activeIndexJob === currentJob) {
                    _ingestProgress.value = IngestProgressState()
                }
            }
        }
    }

    private suspend fun resumePendingAnalysisInternal(prefsOverride: UserPreferences? = null): Int {
        val prefs = prefsOverride ?: preferencesRepository.preferences.first()
        val app = getApplication<Application>()
        val pending = withContext(Dispatchers.IO) { repository.dao.getItemsNeedingLocalAnalysis() }
        if (pending.isEmpty()) return 0

        // Also schedule WorkManager immediate continuation so locking the phone again keeps finishing in background
        LocalIndexWorker.enqueueImmediatePendingWork(app, isPaused = false)

        _ingestProgress.value = IngestProgressState(
            isRunning = true,
            done = 0,
            total = pending.size,
            statusText = "Organizing ${pending.size} photos..."
        )
        val analyzed = analyzer.analyzePendingOnDevice(
            enableVisual = prefs.onDeviceVisualEnabled,
            enableFaces = prefs.onDeviceFacesEnabled,
            isPaused = ::isLocalPaused
        ) { done, total ->
            _ingestProgress.update { it.copy(done = done, total = total) }
        }
        return analyzed
    }

    private suspend fun scanAndImportNewFolderEntries(
        silentIfEmpty: Boolean,
        prefsOverride: UserPreferences? = null
    ): Int {
        val app = getApplication<Application>()
        val prefs = prefsOverride ?: preferencesRepository.preferences.first()
        val folders = prefs.connectedFolderUris
        if (folders.isEmpty()) return 0

        val discovered = mutableListOf<com.example.media.SafMediaEntry>()
        var reconciledRemoved = 0
        for (uriStr in folders) {
            if (isLocalPaused()) return 0
            try {
                val treeUri = Uri.parse(uriStr)
                val scan = com.example.media.SafFolderScanner.scanFolderTree(app, treeUri)
                discovered.addAll(scan.entries)
                if (scan.isComplete) {
                    reconciledRemoved += reconcileDeletedSafCopies(treeUri, scan.entries)
                }
            } catch (_: Exception) {
            }
        }

        val entriesToImportOrRefresh = withContext(Dispatchers.IO) {
            discovered.filter { entry ->
                val existing = repository.dao.getMediaCopyByUri(entry.uri.toString())
                if (existing == null) {
                    true
                } else if (existing.copyRemovalState != "active") {
                    // R08: Never reactivate a copy the user explicitly removed from the app or trashed
                    false
                } else {
                    val entryModSec = entry.lastModifiedMs / 1000L
                    val modifiedChanged = entryModSec > 0L && existing.modifiedEpoch > 0L && entryModSec != existing.modifiedEpoch
                    val sizeChanged = entry.sizeBytes > 0L && existing.sizeBytes > 0L && entry.sizeBytes != existing.sizeBytes
                    !existing.accessible || modifiedChanged || sizeChanged
                }
            }
        }

        if (entriesToImportOrRefresh.isEmpty()) {
            if (!silentIfEmpty) {
                emitSnackbar(
                    if (reconciledRemoved > 0) "Folders synced ($reconciledRemoved deleted items cleaned up)"
                    else "All connected folders are up to date"
                )
            }
            return 0
        }

        LocalIndexWorker.enqueueImmediatePendingWork(app, isPaused = isLocalPaused())
        _ingestProgress.value = IngestProgressState(
            isRunning = true,
            done = 0,
            total = entriesToImportOrRefresh.size,
            statusText = "Adding ${entriesToImportOrRefresh.size} new or updated items..."
        )
        val summary = analyzer.ingestSafFolderEntries(
            entries = entriesToImportOrRefresh,
            operatingMode = prefs.operatingMode,
            enableVisual = prefs.onDeviceVisualEnabled,
            enableFaces = prefs.onDeviceFacesEnabled,
            isPaused = ::isLocalPaused
        ) { done, total ->
            _ingestProgress.update { it.copy(done = done, total = total) }
        }
        if (summary.importedCount > 0) {
            emitSnackbar("Added ${summary.importedCount} new photos & videos")
        }
        LocalIndexWorker.scheduleOrCancel(app, prefs.operatingMode, isPaused = isLocalPaused())
        return summary.importedCount
    }

    /**
     * Reconciles SAF copies belonging to [treeUri] that were deleted or moved externally on disk
     * so they disappear from the active timeline, FTS search, and People counts.
     */
    private suspend fun reconcileDeletedSafCopies(
        treeUri: Uri,
        scannedEntries: List<com.example.media.SafMediaEntry>
    ): Int = withContext(Dispatchers.IO) {
        val treePrefix = treeUri.toString()
        val liveUris = scannedEntries.map { it.uri.toString() }.toSet()
        val activeCopies = repository.dao.getAllActiveCopies()
        val affectedMediaIds = mutableSetOf<Long>()
        var removedCount = 0

        for (copy in activeCopies) {
            if (copy.sourceKind != "saf_tree") continue
            if (!isSafCopyUnderTree(copy.mobileUri, treePrefix)) continue
            if (copy.mobileUri !in liveUris) {
                repository.dao.upsertMediaCopy(copy.copy(accessible = false))
                copy.mediaId?.let { affectedMediaIds.add(it) }
                removedCount++
            }
        }

        val now = repository.nowUtcIso()
        val affectedPeople = mutableSetOf<Long>()
        for (mid in affectedMediaIds) {
            repository.rebuildFtsForMedia(mid)
            repository.dao.getFacesForMedia(mid).mapNotNullTo(affectedPeople) { it.personId }
        }
        for (pid in affectedPeople) {
            repository.replenishPersonCoverAndCrops(pid, now)
        }
        removedCount
    }

    // --- Media Import & On-Device Analysis ---

    fun importPickedMedia(uris: List<Uri>, albumName: String = "Selected Photos") {
        if (uris.isEmpty()) return
        val prefs = preferences.value
        val currentPickerCount = pickerGrantCount.value
        if (currentPickerCount + uris.size > 4800) {
            emitSnackbar("Approaching Android's 5,000 selected-item limit. Consider connecting a Gallery Folder instead.")
        }
        if (activeIndexJob?.isActive == true) {
            emitSnackbar("Please wait for current import to finish or tap Pause first.")
            return
        }
        activeIndexJob = viewModelScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                LocalIndexWorker.enqueueImmediatePendingWork(getApplication(), isPaused = isLocalPaused())
                _ingestProgress.value = IngestProgressState(
                    isRunning = true,
                    done = 0,
                    total = uris.size,
                    statusText = if (prefs.localIndexingPaused) {
                        "Adding photos (AI paused)..."
                    } else {
                        "Organizing photos on this phone..."
                    }
                )
                val summary = analyzer.ingestSelectedUris(
                    uris = uris,
                    albumName = albumName,
                    operatingMode = prefs.operatingMode,
                    enableVisual = prefs.onDeviceVisualEnabled,
                    enableFaces = prefs.onDeviceFacesEnabled,
                    isPaused = ::isLocalPaused
                ) { done, total ->
                    _ingestProgress.update { it.copy(done = done, total = total) }
                }
                val msg = when {
                    summary.analyzedOnDeviceCount > 0 ->
                        "Added ${summary.importedCount} items · Ready to search offline"
                    else ->
                        "Added ${summary.importedCount} items"
                }
                emitSnackbar(msg)
                LocalIndexWorker.scheduleOrCancel(getApplication(), prefs.operatingMode, isPaused = isLocalPaused())
            } finally {
                if (activeIndexJob === currentJob) {
                    _ingestProgress.value = IngestProgressState()
                }
            }
        }
    }

    /**
     * Connects a whole gallery folder (e.g. DCIM, Camera, Pictures, or WhatsApp Images) via
     * Android's zero-permission SAF folder picker, recursively importing all photos & videos
     * inside and preserving real subfolder album names.
     */
    fun importGalleryFolder(treeUri: Uri) {
        val app = getApplication<Application>()
        com.example.media.SafFolderScanner.persistTreePermission(app, treeUri)
        activeIndexJob?.cancel()
        activeIndexJob = viewModelScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                if (preferences.value.localIndexingPaused) {
                    preferencesRepository.setLocalIndexingPaused(false)
                }
                val prefs = preferences.value
                preferencesRepository.addConnectedFolderUri(treeUri.toString())
                lastAutoScanMs = System.currentTimeMillis()
                val folderName = com.example.media.SafFolderScanner.resolveFolderLabel(app, treeUri)
                _ingestProgress.value = IngestProgressState(
                    isRunning = true,
                    done = 0,
                    total = 0,
                    statusText = "Scanning \"$folderName\"..."
                )
                val scan = com.example.media.SafFolderScanner.scanFolderTree(app, treeUri)
                if (scan.entries.isEmpty()) {
                    emitSnackbar("No photos or videos found in \"${scan.rootFolderName}\".")
                    return@launch
                }
                val newEntries = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    scan.entries.filter { entry ->
                        repository.dao.getMediaCopyByUri(entry.uri.toString()) == null
                    }
                }
                if (newEntries.isEmpty()) {
                    emitSnackbar("\"${scan.rootFolderName}\" is already connected & up to date (${scan.entries.size} items)")
                    return@launch
                }
                LocalIndexWorker.enqueueImmediatePendingWork(app, isPaused = isLocalPaused())
                _ingestProgress.value = IngestProgressState(
                    isRunning = true,
                    done = 0,
                    total = newEntries.size,
                    statusText = "Organizing \"${scan.rootFolderName}\"..."
                )
                val summary = analyzer.ingestSafFolderEntries(
                    entries = newEntries,
                    operatingMode = prefs.operatingMode,
                    enableVisual = prefs.onDeviceVisualEnabled,
                    enableFaces = prefs.onDeviceFacesEnabled,
                    isPaused = ::isLocalPaused
                ) { done, total ->
                    _ingestProgress.update { it.copy(done = done, total = total) }
                }
                val msg = when {
                    isLocalPaused() ->
                        "Paused after ${summary.importedCount} items — tap Resume anytime"
                    summary.importedCount == 0 ->
                        "\"${scan.rootFolderName}\" is already up to date"
                    else ->
                        "Added ${summary.importedCount} items from \"${scan.rootFolderName}\" · Auto-sync active"
                }
                emitSnackbar(msg)
                LocalIndexWorker.scheduleOrCancel(app, prefs.operatingMode, isPaused = isLocalPaused())
            } finally {
                if (activeIndexJob === currentJob) {
                    _ingestProgress.value = IngestProgressState()
                }
            }
        }
    }

    /**
     * Re-scans all previously connected gallery folders for newly captured photos & videos.
     */
    fun rescanConnectedFolders() {
        val prefs = preferences.value
        if (prefs.connectedFolderUris.isEmpty()) {
            emitSnackbar("No gallery folders connected yet.")
            return
        }
        if (activeIndexJob?.isActive == true) return
        activeIndexJob = viewModelScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                if (preferences.value.localIndexingPaused) {
                    preferencesRepository.setLocalIndexingPaused(false)
                }
                lastAutoScanMs = System.currentTimeMillis()
                _ingestProgress.value = IngestProgressState(
                    isRunning = true,
                    statusText = "Checking ${prefs.connectedFolderUris.size} folder(s)..."
                )
                scanAndImportNewFolderEntries(silentIfEmpty = false)
            } finally {
                if (activeIndexJob === currentJob) {
                    _ingestProgress.value = IngestProgressState()
                }
            }
        }
    }

    fun analyzePendingOnDeviceNow() {
        if (activeIndexJob?.isActive == true) return
        activeIndexJob = viewModelScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                if (preferences.value.localIndexingPaused) {
                    preferencesRepository.setLocalIndexingPaused(false)
                }
                // Explicit user retry: allow previously failed_permanent items to retry cleanly
                withContext(Dispatchers.IO) {
                    repository.dao.resetProcessingStatusByStageAndState("visual", "failed_permanent")
                    repository.dao.resetProcessingStatusByStageAndState("local_face", "failed_permanent")
                }
                val count = resumePendingAnalysisInternal()
                if (!isLocalPaused()) {
                    emitSnackbar(
                        if (count > 0) "Finished offline analysis for $count items."
                        else "All eligible photos are already up to date."
                    )
                }
            } finally {
                if (activeIndexJob === currentJob) {
                    _ingestProgress.value = IngestProgressState()
                }
            }
        }
    }

    // --- Search & Voice ---

    fun refreshVoiceCapability() {
        _searchState.update { it.copy(voiceCapability = VoiceAvailabilityChecker.check(getApplication())) }
    }

    fun updateSearchQuery(query: String, fromVoice: Boolean = false) {
        _searchState.update {
            it.copy(
                query = query,
                voiceTranscriptRaw = if (fromVoice) query else it.voiceTranscriptRaw.takeIf { _ -> query.isNotBlank() },
                droppedFilterKeys = emptySet()
            )
        }
        runSearch(debounceMs = if (fromVoice) 0L else 140L)
    }

    fun applySuggestionReplacement(originalToken: String, replacement: String) {
        val current = _searchState.value.query
        val updated = current.replace(originalToken, replacement, ignoreCase = true)
        _searchState.update { it.copy(query = updated, droppedFilterKeys = emptySet()) }
        runSearch(debounceMs = 0L)
    }

    fun dropFilter(filterKey: String) {
        _searchState.update { it.copy(droppedFilterKeys = it.droppedFilterKeys + filterKey) }
        runSearch(debounceMs = 0L)
    }

    fun toggleIncludeScreenshots() {
        _searchState.update { it.copy(includeScreenshots = !it.includeScreenshots) }
        runSearch(debounceMs = 0L)
    }

    fun clearSearch() {
        searchJob?.cancel()
        _searchState.update {
            it.copy(query = "", voiceTranscriptRaw = null, droppedFilterKeys = emptySet(), response = null, isSearching = false)
        }
    }

    private fun runSearch(debounceMs: Long = 0L) {
        val state = _searchState.value
        searchJob?.cancel()
        if (state.query.isBlank()) {
            _searchState.update { it.copy(response = null, isSearching = false) }
            return
        }
        searchJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val snapshotState = _searchState.value
            if (snapshotState.query.isBlank()) {
                _searchState.update { it.copy(response = null, isSearching = false) }
                return@launch
            }
            _searchState.update { it.copy(isSearching = true) }
            try {
                val activeList = timeline.value.ifEmpty {
                    withContext(Dispatchers.IO) { repository.dao.getActiveTimelineSnapshot() }
                }
                val result = ranker.search(
                    rawQuery = snapshotState.query,
                    activeTimeline = activeList,
                    includeScreenshots = snapshotState.includeScreenshots,
                    droppedFilterKeys = snapshotState.droppedFilterKeys
                )
                // Only apply result if the query hasn't changed while searching
                if (_searchState.value.query == snapshotState.query) {
                    _searchState.update { it.copy(isSearching = false, response = result) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _searchState.update { it.copy(isSearching = false) }
            }
        }
    }

    // --- Viewer Helpers ---

    fun observeSegments(mediaId: Long): Flow<List<VideoSegmentEntity>> = repository.observeSegments(mediaId)
    fun observeFaces(mediaId: Long): Flow<List<FaceEntity>> = repository.observeFaces(mediaId)
    fun observeNote(fileHash: String): Flow<MemoryNoteEntity?> = repository.observeNote(fileHash)
    fun observeProcessingStatus(mediaId: Long): Flow<List<ProcessingStatusEntity>> = repository.observeProcessingStatus(mediaId)

    suspend fun findSimilarTaggedOriginal(mediaId: Long): MediaItemEntity? =
        repository.findSimilarTaggedOriginal(mediaId)

    suspend fun exportVideoMoment(sourceUri: Uri, startMs: Long, endMs: Long): ClipExportResult =
        clipExporter.exportMomentClip(sourceUri, startMs, endMs)

    fun saveMemoryNote(fileHash: String, body: String) {
        viewModelScope.launch {
            repository.saveMemoryNote(fileHash, body)
            emitSnackbar("Memory note saved")
        }
    }

    fun clearMemoryNote(fileHash: String) {
        viewModelScope.launch {
            repository.clearMemoryNote(fileHash)
            emitSnackbar("Memory note cleared")
        }
    }

    fun addVideoCaptionUtterance(mediaId: Long, startSec: Double, endSec: Double, transcript: String) {
        if (transcript.isBlank()) return
        viewModelScope.launch {
            repository.addOrUpdateVideoUtterance(mediaId, startSec, endSec, transcript)
            emitSnackbar("Spoken caption saved & searchable offline")
        }
    }

    // --- Copy-Scoped Removal & System Trash ---

    fun removeCopyFromGallery(mobileUri: String) {
        viewModelScope.launch {
            repository.removeCopyFromApp(mobileUri)
            _snackbarEvents.emit(
                SnackbarEvent(
                    message = "Removed from AI Gallery (original file untouched)",
                    undoRemovedUri = mobileUri
                )
            )
        }
    }

    fun markCopySystemTrashed(mobileUri: String) {
        viewModelScope.launch {
            repository.markCopySystemTrashed(mobileUri)
            emitSnackbar("Device file moved to Android Trash")
        }
    }

    fun restoreRemovedCopy(mobileUri: String) {
        viewModelScope.launch {
            repository.restoreRemovedCopy(mobileUri)
            emitSnackbar("Restored to AI Gallery")
        }
    }

    fun forgetRemovedCopyPermanently(mobileUri: String) {
        viewModelScope.launch {
            repository.permanentlyForgetRemovedCopy(mobileUri)
            emitSnackbar("Entry cleared from Removed Items")
        }
    }

    // --- People & Relationships ---

    fun namePerson(
        personId: Long,
        displayName: String,
        relationship: String?,
        isSelf: Boolean,
        aliases: List<String>
    ) {
        viewModelScope.launch {
            val editUuid = repository.nameOrUpdatePerson(personId, displayName, relationship, isSelf, aliases)
            if (editUuid.isNotBlank()) {
                _snackbarEvents.emit(
                    SnackbarEvent("Saved ${displayName.ifBlank { "person" }}", undoEditUuid = editUuid)
                )
            } else {
                emitSnackbar("Could not update person — profile was not found")
            }
        }
    }

    fun createAndAssignPerson(
        mediaId: Long,
        faceId: Long?,
        displayName: String,
        relationship: String?,
        isSelf: Boolean,
        aliases: List<String>
    ) {
        viewModelScope.launch {
            val createdId = repository.createAndAssignPerson(mediaId, faceId, displayName, relationship, isSelf, aliases)
            if (createdId > 0L) {
                emitSnackbar("Tagged $displayName")
            } else {
                emitSnackbar("Could not tag face on this photo")
            }
        }
    }

    fun mergePeople(targetPersonId: Long, sourcePersonIds: List<Long>) {
        viewModelScope.launch {
            val editUuid = repository.mergePeople(targetPersonId, sourcePersonIds)
            if (editUuid.isNotBlank()) {
                _snackbarEvents.emit(SnackbarEvent("Merged people", undoEditUuid = editUuid))
            }
        }
    }

    fun reassignFace(faceId: Long, newPersonId: Long?) {
        viewModelScope.launch {
            val editUuid = repository.reassignFace(faceId, newPersonId)
            if (editUuid.isNotBlank()) {
                _snackbarEvents.emit(SnackbarEvent("Face assignment updated", undoEditUuid = editUuid))
            }
        }
    }

    fun hidePerson(personId: Long, hide: Boolean = true) {
        viewModelScope.launch {
            val editUuid = repository.hidePerson(personId, hide)
            if (editUuid.isNotBlank()) {
                _snackbarEvents.emit(
                    SnackbarEvent(if (hide) "Person hidden" else "Person restored", undoEditUuid = editUuid)
                )
            }
        }
    }

    fun dismissPersonNudge(personId: Long) {
        viewModelScope.launch { repository.dismissPersonNudge(personId) }
    }

    fun rejectLookalike(uuidA: String, uuidB: String) {
        viewModelScope.launch {
            repository.rejectLookalikePair(uuidA, uuidB)
            emitSnackbar("Marked as different people")
        }
    }

    fun undoPersonEdit(editUuid: String) {
        viewModelScope.launch {
            val ok = repository.undoEdit(editUuid)
            if (ok) emitSnackbar("Change undone")
        }
    }

    // --- Album Exclusions ---

    fun excludeAlbum(album: AlbumSummary, purgeDerivedData: Boolean = false) {
        viewModelScope.launch {
            val deviceId = preferencesRepository.ensureDeviceId()
            repository.excludeAlbum(
                deviceId = deviceId,
                volumeName = album.volumeName,
                bucketId = album.bucketId,
                albumName = album.albumName,
                purgeDerivedData = purgeDerivedData
            )
            emitSnackbar("${album.albumName} excluded from smart gallery")
        }
    }

    fun reincludeAlbum(album: AlbumSummary) {
        viewModelScope.launch {
            val deviceId = preferencesRepository.ensureDeviceId()
            repository.reincludeAlbum(
                deviceId = deviceId,
                volumeName = album.volumeName,
                bucketId = album.bucketId
            )
            emitSnackbar("${album.albumName} included again")
        }
    }

    // --- Preferences & Modes ---

    fun setOperatingMode(mode: OperatingMode) {
        val previous = preferences.value.operatingMode
        val plan = SettingsConflictGuard.planModeTransition(
            previousMode = previous,
            newMode = mode,
            counts = qualityCounts.value,
            hasPairedPc = pairedPcs.value.isNotEmpty(),
            isOptionalPackInstalled = embeddingModelStatus.value.isInstalled
        )
        viewModelScope.launch {
            if (plan.shouldCancelActivePcSync && _syncState.value.isSyncing) {
                syncJob?.cancel()
                _syncState.update {
                    it.copy(isSyncing = false, progress = null, lastMessage = "PC sync paused in Phone Only mode.")
                }
            }
            preferencesRepository.setOperatingMode(mode)
            LocalIndexWorker.scheduleOrCancel(getApplication(), mode, isPaused = isLocalPaused())
            syncAutoSyncSchedule(modeOverride = mode)
            if (previous != mode) {
                _modeTransitionNotice.value = plan.bannerMessage
                emitSnackbar("Switched to ${mode.title}")
            }
            if (plan.shouldTriggerLocalPendingIndex && !isLocalPaused()) {
                analyzePendingOnDeviceNow()
            }
        }
    }

    fun dismissModeTransitionNotice() {
        _modeTransitionNotice.value = null
    }

    fun toggleEasyView() {
        viewModelScope.launch {
            preferencesRepository.setEasyViewEnabled(!preferences.value.easyViewEnabled)
        }
    }

    fun setOnDeviceVisualEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setOnDeviceVisualEnabled(enabled)
            if (enabled) {
                withContext(Dispatchers.IO) {
                    repository.dao.resetProcessingStatusByStageAndState("visual", "skipped")
                }
                if (!isLocalPaused()) {
                    LocalIndexWorker.enqueueImmediatePendingWork(getApplication(), isPaused = false)
                }
            }
        }
    }

    fun setOnDeviceFacesEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setOnDeviceFacesEnabled(enabled)
            if (enabled) {
                withContext(Dispatchers.IO) {
                    repository.dao.resetProcessingStatusByStageAndState("local_face", "skipped")
                }
                if (!isLocalPaused()) {
                    LocalIndexWorker.enqueueImmediatePendingWork(getApplication(), isPaused = false)
                }
            }
        }
    }

    fun dismissTryAlbumCard() {
        viewModelScope.launch { preferencesRepository.dismissTryAlbumCard() }
    }

    // --- PC Companion Pairing & Sync ---

    fun startPcDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = viewModelScope.launch {
            syncClient.discoverLocalHelpers().collect { hosts ->
                _syncState.update { it.copy(discoveredHosts = hosts) }
            }
        }
    }

    fun stopPcDiscovery() {
        discoveryJob?.cancel()
    }

    fun pairWithQrPayload(rawQr: String): Boolean {
        val parsed = PcSyncClient.parseQrPairingPayload(rawQr).getOrElse { err ->
            emitSnackbar(err.localizedMessage ?: "Invalid QR code")
            return false
        }
        val pc = PairedPcEntity(
            pcId = parsed.pcId,
            pcName = parsed.pcName,
            hostHint = parsed.host,
            port = parsed.port,
            tlsSha256 = parsed.tlsSha256,
            sessionToken = parsed.sessionToken,
            autoSyncWhileCharging = false // Never auto-enables on pairing!
        )
        viewModelScope.launch {
            repository.savePairedPc(pc)
            syncAutoSyncSchedule()
            _syncState.update { it.copy(postPairingConsentPc = pc) }
        }
        return true
    }

    fun probePinCertificate(host: String, port: Int, pin: String) {
        viewModelScope.launch {
            _syncState.update { it.copy(pinProbeError = null, pendingPinProbe = null) }
            val result = syncClient.probeCertificateForPinPairing(host.trim(), port, pin.trim())
            result.onSuccess { probe ->
                _syncState.update { it.copy(pendingPinProbe = probe, pinProbeError = null) }
            }.onFailure { err ->
                _syncState.update { it.copy(pinProbeError = err.localizedMessage) }
            }
        }
    }

    fun confirmPinPairing(probe: PinCertificateProbe, pcName: String) {
        viewModelScope.launch {
            val deviceId = preferencesRepository.ensureDeviceId()
            val exchanged = syncClient.exchangePinForToken(
                probe = probe,
                deviceId = deviceId,
                fallbackPcName = pcName
            )
            exchanged.onSuccess { res ->
                val pc = PairedPcEntity(
                    pcId = res.pcId,
                    pcName = res.pcName,
                    hostHint = probe.host,
                    port = probe.port,
                    tlsSha256 = probe.certSha256Hex,
                    sessionToken = res.sessionToken,
                    autoSyncWhileCharging = false
                )
                repository.savePairedPc(pc)
                syncAutoSyncSchedule()
                _syncState.update { it.copy(pendingPinProbe = null, pinProbeError = null, postPairingConsentPc = pc) }
            }.onFailure { err ->
                val msg = err.localizedMessage ?: "PIN pairing failed. Generate a new PIN on your PC."
                _syncState.update { it.copy(pinProbeError = msg) }
                emitSnackbar(msg)
            }
        }
    }

    fun dismissPinProbe() {
        _syncState.update { it.copy(pendingPinProbe = null, pinProbeError = null) }
    }

    fun setPostPairingAutoSyncConsent(pc: PairedPcEntity, autoWhileCharging: Boolean) {
        viewModelScope.launch {
            val latest = withContext(Dispatchers.IO) { repository.dao.getPairedPc(pc.pcId) }
            if (latest == null) {
                _syncState.update { it.copy(postPairingConsentPc = null) }
                return@launch
            }
            repository.savePairedPc(latest.copy(autoSyncWhileCharging = autoWhileCharging))
            syncAutoSyncSchedule()
            _syncState.update { it.copy(postPairingConsentPc = null) }
            emitSnackbar(
                if (autoWhileCharging) "Paired with ${latest.pcName} · Auto-sync while charging ON"
                else "Paired with ${latest.pcName} · Manual sync only"
            )
        }
    }

    fun updatePcAutoSync(pc: PairedPcEntity, enabled: Boolean) {
        viewModelScope.launch {
            val latest = withContext(Dispatchers.IO) { repository.dao.getPairedPc(pc.pcId) } ?: return@launch
            repository.savePairedPc(latest.copy(autoSyncWhileCharging = enabled))
            syncAutoSyncSchedule()
        }
    }

    fun updatePcVideoMode(pc: PairedPcEntity, mode: String) {
        viewModelScope.launch {
            val latest = withContext(Dispatchers.IO) { repository.dao.getPairedPc(pc.pcId) } ?: return@launch
            repository.savePairedPc(latest.copy(videoUploadMode = mode))
        }
    }

    fun forgetPc(pcId: String) {
        syncJob?.cancel()
        viewModelScope.launch {
            repository.forgetPairedPc(pcId)
            syncAutoSyncSchedule()
            _syncState.update { it.copy(isSyncing = false, progress = null) }
            emitSnackbar("PC forgotten and local pairing removed")
        }
    }

    fun triggerPcSync(
        pc: PairedPcEntity,
        allowOriginalForHashes: Set<String> = emptySet()
    ) {
        if (_syncState.value.isSyncing) return
        val basePcName = pc.pcName.substringBefore(" (").trim()
        val matchedHost = _syncState.value.discoveredHosts.firstOrNull { discovered ->
            (!discovered.pcId.isNullOrBlank() && discovered.pcId == pc.pcId) ||
                (!discovered.tlsSha256.isNullOrBlank() && discovered.tlsSha256.equals(pc.tlsSha256, ignoreCase = true)) ||
                discovered.serviceName.equals(basePcName, ignoreCase = true) ||
                pc.pcName.startsWith(discovered.serviceName, ignoreCase = true)
        }?.host

        syncJob = viewModelScope.launch {
            _syncState.update {
                it.copy(
                    isSyncing = true,
                    lastMessage = null,
                    proxyFailures = emptyList(),
                    proxyFailurePcId = null
                )
            }
            val deviceId = preferencesRepository.ensureDeviceId()
            val latestPc = withContext(Dispatchers.IO) { repository.dao.getPairedPc(pc.pcId) } ?: pc
            val outcome = syncClient.syncWithPairedPc(
                deviceId = deviceId,
                pc = latestPc,
                resolvedHostOverride = matchedHost,
                allowOriginalForHashes = allowOriginalForHashes
            ) { progress ->
                _syncState.update { it.copy(progress = progress) }
            }
            val msg = when (outcome) {
                is SyncRunOutcome.Success -> outcome.message
                is SyncRunOutcome.IncompatibleVersion -> outcome.message
                is SyncRunOutcome.CertificateMismatch ->
                    "PC security certificate changed! Transfers blocked for safety. Re-verify or forget PC."
                is SyncRunOutcome.Error -> outcome.message
            }
            val failures = (outcome as? SyncRunOutcome.Success)?.proxyFailures.orEmpty()
            _syncState.update {
                it.copy(
                    isSyncing = false,
                    lastMessage = msg,
                    proxyFailures = failures,
                    proxyFailurePcId = if (failures.isNotEmpty()) pc.pcId else null
                )
            }
            emitSnackbar(msg)
        }
    }

    fun dismissProxyFailures() {
        _syncState.update { it.copy(proxyFailures = emptyList(), proxyFailurePcId = null) }
    }

    fun pausePcSync() {
        syncJob?.cancel()
        _syncState.update { it.copy(isSyncing = false, lastMessage = "Sync paused. Tap Sync Now to resume.") }
        emitSnackbar("Sync paused")
    }

    // --- Backup & Restore ---

    suspend fun exportBackupJson(): String =
        backupManager.exportBackupJson(preferencesRepository.ensureDeviceId())

    fun previewBackupRestore(rawJson: String) {
        viewModelScope.launch {
            backupManager.previewRestore(rawJson)
                .onSuccess { preview -> _restorePreview.value = preview }
                .onFailure { err -> emitSnackbar(err.localizedMessage ?: "Invalid backup file") }
        }
    }

    fun applyPendingRestore() {
        val preview = _restorePreview.value ?: return
        viewModelScope.launch {
            backupManager.applyRestore(preview)
                .onSuccess { outcome ->
                    _restorePreview.value = null
                    emitSnackbar(
                        "Restored ${outcome.peopleApplied} people, ${outcome.notesApplied} notes (${outcome.waitingForOriginals} waiting for originals)"
                    )
                }
                .onFailure { err -> emitSnackbar(err.localizedMessage ?: "Restore failed") }
        }
    }

    fun dismissRestorePreview() {
        _restorePreview.value = null
    }

    // --- EmbeddingGemma 2 740M Model Pack Management ---

    fun downloadEmbeddingModel() {
        viewModelScope.launch {
            embeddingEngine.downloadModelOnce()
                .onSuccess {
                    emitSnackbar("Enhanced Search Pack installed from Google — upgrading photos offline")
                    backfillAndAnalyzeAfterPackReady()
                }
                .onFailure { err ->
                    emitSnackbar(err.localizedMessage ?: "Download paused — connect to Wi-Fi and try again")
                }
        }
    }

    private fun backfillAndAnalyzeAfterPackReady() {
        if (activeIndexJob?.isActive == true || isLocalPaused()) return
        val prefs = preferences.value
        activeIndexJob = viewModelScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                _ingestProgress.value = IngestProgressState(
                    isRunning = true,
                    statusText = "Adding 740M deep search vectors..."
                )
                val pendingCount = analyzer.analyzePendingOnDevice(
                    enableVisual = prefs.onDeviceVisualEnabled,
                    enableFaces = prefs.onDeviceFacesEnabled,
                    isPaused = ::isLocalPaused
                )
                val backfilledCount = analyzer.backfillMissingEmbeddingsOnDevice(
                    isPaused = ::isLocalPaused
                ) { done, total ->
                    _ingestProgress.update { it.copy(done = done, total = total) }
                }
                val totalUpgraded = pendingCount + backfilledCount
                if (totalUpgraded > 0) {
                    emitSnackbar("740M deep search ready for $totalUpgraded photos (PC HD preserved)")
                }
            } finally {
                if (activeIndexJob === currentJob) {
                    _ingestProgress.value = IngestProgressState()
                }
            }
        }
    }

    fun removeEmbeddingModel() {
        viewModelScope.launch {
            embeddingEngine.removeModelPack()
            emitSnackbar("Removed local 740M pack · Core Phone AI & PC HD data kept intact")
        }
    }

    override fun onCleared() {
        super.onCleared()
        analyzer.close()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            embeddingEngine.closeEngine()
        }
    }

    private fun emitSnackbar(message: String) {
        viewModelScope.launch {
            _snackbarEvents.emit(SnackbarEvent(message))
        }
    }
}

internal fun isSafCopyUnderTree(copyUri: String, treePrefix: String): Boolean =
    copyUri == treePrefix ||
        copyUri.startsWith("$treePrefix/") ||
        copyUri.startsWith("$treePrefix%2F", ignoreCase = true)

