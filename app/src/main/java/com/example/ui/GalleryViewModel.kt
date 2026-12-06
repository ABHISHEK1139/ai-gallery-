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
import com.example.sync.PcSyncClient
import com.example.sync.PinCertificateProbe
import com.example.sync.SyncProgressUpdate
import com.example.sync.SyncRunOutcome
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

    init {
        viewModelScope.launch {
            preferencesRepository.ensureDeviceId()
        }
    }

    // --- Media Import & On-Device Analysis ---

    fun importPickedMedia(uris: List<Uri>, albumName: String = "Selected Photos") {
        if (uris.isEmpty()) return
        val prefs = preferences.value
        val currentPickerCount = pickerGrantCount.value
        if (currentPickerCount + uris.size > 4800) {
            emitSnackbar("Approaching Android's 5,000 selected-item limit. Consider pairing a Home PC or organizing smaller albums.")
        }
        viewModelScope.launch {
            _ingestProgress.value = IngestProgressState(
                isRunning = true,
                done = 0,
                total = uris.size,
                statusText = if (prefs.operatingMode == OperatingMode.PC_ASSISTED) {
                    "Adding to timeline..."
                } else {
                    "Analyzing photos on this phone..."
                }
            )
            val summary = analyzer.ingestSelectedUris(
                uris = uris,
                albumName = albumName,
                operatingMode = prefs.operatingMode,
                enableVisual = prefs.onDeviceVisualEnabled,
                enableFaces = prefs.onDeviceFacesEnabled
            ) { done, total ->
                _ingestProgress.update { it.copy(done = done, total = total) }
            }
            _ingestProgress.value = IngestProgressState()
            val msg = when {
                summary.analyzedOnDeviceCount > 0 ->
                    "Added ${summary.importedCount} items · ${summary.analyzedOnDeviceCount} ready to search offline"
                else ->
                    "Added ${summary.importedCount} items · Waiting for PC smart search"
            }
            emitSnackbar(msg)
            LocalIndexWorker.scheduleOrCancel(getApplication(), prefs.operatingMode)
        }
    }

    /**
     * Connects a whole gallery folder (e.g. Camera, Pictures, WhatsApp Images, or DCIM) via
     * Android's zero-permission SAF folder picker, recursively importing all photos & videos
     * inside and preserving real subfolder album names.
     */
    fun importGalleryFolder(treeUri: Uri) {
        val app = getApplication<Application>()
        val prefs = preferences.value
        com.example.media.SafFolderScanner.persistTreePermission(app, treeUri)
        viewModelScope.launch {
            preferencesRepository.addConnectedFolderUri(treeUri.toString())
            val folderName = com.example.media.SafFolderScanner.resolveFolderLabel(app, treeUri)
            _ingestProgress.value = IngestProgressState(
                isRunning = true,
                done = 0,
                total = 0,
                statusText = "Scanning \"$folderName\" folder..."
            )
            val scan = com.example.media.SafFolderScanner.scanFolderTree(app, treeUri)
            if (scan.entries.isEmpty()) {
                _ingestProgress.value = IngestProgressState()
                emitSnackbar("No photos or videos found in \"${scan.rootFolderName}\".")
                return@launch
            }
            _ingestProgress.value = IngestProgressState(
                isRunning = true,
                done = 0,
                total = scan.entries.size,
                statusText = "Importing \"${scan.rootFolderName}\" (${scan.entries.size} files)..."
            )
            val summary = analyzer.ingestSafFolderEntries(
                entries = scan.entries,
                operatingMode = prefs.operatingMode,
                enableVisual = prefs.onDeviceVisualEnabled,
                enableFaces = prefs.onDeviceFacesEnabled
            ) { done, total ->
                _ingestProgress.update { it.copy(done = done, total = total) }
            }
            _ingestProgress.value = IngestProgressState()
            val msg = when {
                summary.importedCount == 0 ->
                    "\"${scan.rootFolderName}\" is already up to date (${scan.entries.size} items)"
                summary.analyzedOnDeviceCount > 0 ->
                    "Added ${summary.importedCount} items from \"${scan.rootFolderName}\" · Ready to search"
                else ->
                    "Added ${summary.importedCount} items from \"${scan.rootFolderName}\""
            }
            emitSnackbar(msg)
            LocalIndexWorker.scheduleOrCancel(app, prefs.operatingMode)
        }
    }

    /**
     * Re-scans all previously connected gallery folders for newly captured photos & videos.
     */
    fun rescanConnectedFolders() {
        val app = getApplication<Application>()
        val prefs = preferences.value
        val folders = prefs.connectedFolderUris
        if (folders.isEmpty()) {
            emitSnackbar("No gallery folders connected yet.")
            return
        }
        viewModelScope.launch {
            var totalNew = 0
            val allEntries = mutableListOf<com.example.media.SafMediaEntry>()
            _ingestProgress.value = IngestProgressState(
                isRunning = true,
                statusText = "Checking ${folders.size} connected folder(s) for new photos..."
            )
            for (uriStr in folders) {
                try {
                    val scan = com.example.media.SafFolderScanner.scanFolderTree(app, Uri.parse(uriStr))
                    allEntries.addAll(scan.entries)
                } catch (_: Exception) {
                }
            }
            if (allEntries.isNotEmpty()) {
                _ingestProgress.value = IngestProgressState(
                    isRunning = true,
                    done = 0,
                    total = allEntries.size,
                    statusText = "Updating gallery folders..."
                )
                val summary = analyzer.ingestSafFolderEntries(
                    entries = allEntries,
                    operatingMode = prefs.operatingMode,
                    enableVisual = prefs.onDeviceVisualEnabled,
                    enableFaces = prefs.onDeviceFacesEnabled
                ) { done, total ->
                    _ingestProgress.update { it.copy(done = done, total = total) }
                }
                totalNew = summary.importedCount
            }
            _ingestProgress.value = IngestProgressState()
            emitSnackbar(
                if (totalNew > 0) "Added $totalNew new photos & videos from your folders"
                else "All connected folders are up to date"
            )
        }
    }

    fun analyzePendingOnDeviceNow() {
        val prefs = preferences.value
        viewModelScope.launch {
            _ingestProgress.value = IngestProgressState(
                isRunning = true,
                statusText = "Analyzing pending photos offline..."
            )
            val count = analyzer.analyzePendingOnDevice(
                enableVisual = prefs.onDeviceVisualEnabled,
                enableFaces = prefs.onDeviceFacesEnabled
            ) { done, total ->
                _ingestProgress.update { it.copy(done = done, total = total) }
            }
            _ingestProgress.value = IngestProgressState()
            emitSnackbar(
                if (count > 0) "Finished offline analysis for $count items."
                else "All eligible photos are already up to date."
            )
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
        runSearch()
    }

    fun applySuggestionReplacement(originalToken: String, replacement: String) {
        val current = _searchState.value.query
        val updated = current.replace(originalToken, replacement, ignoreCase = true)
        _searchState.update { it.copy(query = updated, droppedFilterKeys = emptySet()) }
        runSearch()
    }

    fun dropFilter(filterKey: String) {
        _searchState.update { it.copy(droppedFilterKeys = it.droppedFilterKeys + filterKey) }
        runSearch()
    }

    fun toggleIncludeScreenshots() {
        _searchState.update { it.copy(includeScreenshots = !it.includeScreenshots) }
        runSearch()
    }

    fun clearSearch() {
        _searchState.update {
            it.copy(query = "", voiceTranscriptRaw = null, droppedFilterKeys = emptySet(), response = null)
        }
    }

    private fun runSearch() {
        val state = _searchState.value
        if (state.query.isBlank()) {
            _searchState.update { it.copy(response = null, isSearching = false) }
            return
        }
        viewModelScope.launch {
            _searchState.update { it.copy(isSearching = true) }
            val result = ranker.search(
                rawQuery = state.query,
                activeTimeline = timeline.value,
                includeScreenshots = state.includeScreenshots,
                droppedFilterKeys = state.droppedFilterKeys
            )
            _searchState.update { it.copy(isSearching = false, response = result) }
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
            _snackbarEvents.emit(SnackbarEvent("Saved ${displayName.ifBlank { "person" }}", undoEditUuid = editUuid))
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
            repository.createAndAssignPerson(mediaId, faceId, displayName, relationship, isSelf, aliases)
            emitSnackbar("Tagged $displayName")
        }
    }

    fun mergePeople(targetPersonId: Long, sourcePersonIds: List<Long>) {
        viewModelScope.launch {
            val editUuid = repository.mergePeople(targetPersonId, sourcePersonIds)
            _snackbarEvents.emit(SnackbarEvent("Merged people", undoEditUuid = editUuid))
        }
    }

    fun reassignFace(faceId: Long, newPersonId: Long?) {
        viewModelScope.launch {
            val editUuid = repository.reassignFace(faceId, newPersonId)
            _snackbarEvents.emit(SnackbarEvent("Face assignment updated", undoEditUuid = editUuid))
        }
    }

    fun hidePerson(personId: Long, hide: Boolean = true) {
        viewModelScope.launch {
            val editUuid = repository.hidePerson(personId, hide)
            _snackbarEvents.emit(
                SnackbarEvent(if (hide) "Person hidden" else "Person restored", undoEditUuid = editUuid)
            )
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

    fun excludeAlbum(album: AlbumSummary, purgeDerivedData: Boolean = true) {
        viewModelScope.launch {
            repository.excludeAlbum(
                deviceId = preferences.value.deviceId,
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
            repository.reincludeAlbum(
                deviceId = preferences.value.deviceId,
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
            LocalIndexWorker.scheduleOrCancel(getApplication(), mode)
            if (previous != mode) {
                _modeTransitionNotice.value = plan.bannerMessage
                emitSnackbar("Switched to ${mode.title}")
            }
            if (plan.shouldTriggerLocalPendingIndex) {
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
        viewModelScope.launch { preferencesRepository.setOnDeviceVisualEnabled(enabled) }
    }

    fun setOnDeviceFacesEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setOnDeviceFacesEnabled(enabled) }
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
        val pc = PairedPcEntity(
            pcId = "pc_${probe.certSha256Hex.take(8)}",
            pcName = pcName.ifBlank { "Home PC" },
            hostHint = probe.host,
            port = probe.port,
            tlsSha256 = probe.certSha256Hex,
            sessionToken = "pin_${probe.sessionNonce}",
            autoSyncWhileCharging = false
        )
        viewModelScope.launch {
            repository.savePairedPc(pc)
            _syncState.update { it.copy(pendingPinProbe = null, postPairingConsentPc = pc) }
        }
    }

    fun dismissPinProbe() {
        _syncState.update { it.copy(pendingPinProbe = null, pinProbeError = null) }
    }

    fun setPostPairingAutoSyncConsent(pc: PairedPcEntity, autoWhileCharging: Boolean) {
        viewModelScope.launch {
            repository.savePairedPc(pc.copy(autoSyncWhileCharging = autoWhileCharging))
            _syncState.update { it.copy(postPairingConsentPc = null) }
            emitSnackbar(
                if (autoWhileCharging) "Paired with ${pc.pcName} · Auto-sync while charging ON"
                else "Paired with ${pc.pcName} · Manual sync only"
            )
        }
    }

    fun updatePcAutoSync(pc: PairedPcEntity, enabled: Boolean) {
        viewModelScope.launch { repository.savePairedPc(pc.copy(autoSyncWhileCharging = enabled)) }
    }

    fun updatePcVideoMode(pc: PairedPcEntity, mode: String) {
        viewModelScope.launch { repository.savePairedPc(pc.copy(videoUploadMode = mode)) }
    }

    fun forgetPc(pcId: String) {
        syncJob?.cancel()
        viewModelScope.launch {
            repository.forgetPairedPc(pcId)
            _syncState.update { it.copy(isSyncing = false, progress = null) }
            emitSnackbar("PC forgotten and local pairing removed")
        }
    }

    fun triggerPcSync(pc: PairedPcEntity) {
        if (_syncState.value.isSyncing) return
        val matchedHost = _syncState.value.discoveredHosts.firstOrNull {
            it.serviceName.contains(pc.pcName, ignoreCase = true)
        }?.host

        syncJob = viewModelScope.launch {
            _syncState.update { it.copy(isSyncing = true, lastMessage = null) }
            val outcome = syncClient.syncWithPairedPc(
                deviceId = preferences.value.deviceId,
                pc = pc,
                resolvedHostOverride = matchedHost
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
            _syncState.update { it.copy(isSyncing = false, lastMessage = msg) }
            emitSnackbar(msg)
        }
    }

    fun pausePcSync() {
        syncJob?.cancel()
        _syncState.update { it.copy(isSyncing = false, lastMessage = "Sync paused. Tap Sync Now to resume.") }
        emitSnackbar("Sync paused")
    }

    // --- Backup & Restore ---

    suspend fun exportBackupJson(): String = backupManager.exportBackupJson(preferences.value.deviceId)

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
        val prefs = preferences.value
        viewModelScope.launch {
            _ingestProgress.value = IngestProgressState(
                isRunning = true,
                statusText = "Adding 740M deep search vectors (keeping PC HD untouched)..."
            )
            val pendingCount = analyzer.analyzePendingOnDevice(
                enableVisual = prefs.onDeviceVisualEnabled,
                enableFaces = prefs.onDeviceFacesEnabled
            )
            val backfilledCount = analyzer.backfillMissingEmbeddingsOnDevice { done, total ->
                _ingestProgress.update { it.copy(done = done, total = total) }
            }
            _ingestProgress.value = IngestProgressState()
            val totalUpgraded = pendingCount + backfilledCount
            if (totalUpgraded > 0) {
                emitSnackbar("740M deep search ready for $totalUpgraded photos (PC HD items preserved)")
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
