package com.example

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.GalleryRepository
import com.example.data.db.AlbumSummary
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRefCropEntity
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.prefs.PreferencesRepository
import com.example.data.prefs.UserPreferences
import com.example.media.VoiceAvailabilityState
import com.example.media.VoiceCapabilityInfo
import com.example.search.HybridRanker
import com.example.search.ParsedQuery
import com.example.search.SearchEvidence
import com.example.search.SearchResponse
import com.example.search.SearchResultCard
import com.example.ui.IngestProgressState
import com.example.ui.SearchUiState
import com.example.ui.screens.AlbumsScreen
import com.example.ui.screens.MediaViewerScreen
import com.example.ui.screens.PhotosScreen
import com.example.ui.screens.SearchScreen
import com.example.ui.theme.AiGalleryTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UserExperienceRegressionRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var db: GalleryDatabase
    private lateinit var repo: GalleryRepository
    private lateinit var ranker: HybridRanker

    @Before
    fun setUp() {
        db = GalleryDatabase.create(ApplicationProvider.getApplicationContext(), inMemory = true)
        repo = GalleryRepository(db)
        ranker = HybridRanker(repo.dao, repo.ftsManager)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun interruptedHalfAnalyzedItemsAreAutomaticallyDetectedForResume() = runTest {
        val now = "2026-12-06T12:00:00Z"

        // Item 1: Fully pending (phone closed right after Phase 1 registration)
        val pendingId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_pending_1",
                mediaType = "image",
                indexTier = "pending_pc_sync",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/pending_1",
                mediaId = pendingId,
                album = "Camera",
                bucketId = "cam",
                displayName = "IMG_001.jpg"
            )
        )

        // Item 2: Half-analyzed mobile_draft (e.g. phone locked mid-analysis before visual/done)
        val halfId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_half_2",
                mediaType = "image",
                indexTier = "mobile_draft",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/half_2",
                mediaId = halfId,
                album = "Camera",
                bucketId = "cam",
                displayName = "IMG_002.jpg"
            )
        )

        // Item 3: Fully finished mobile_draft with visual/done
        val doneId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_done_3",
                mediaType = "image",
                visualLabels = "sunset, beach",
                indexTier = "mobile_draft",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/done_3",
                mediaId = doneId,
                album = "Camera",
                bucketId = "cam",
                displayName = "IMG_003.jpg"
            )
        )
        repo.dao.upsertProcessingStatus(
            ProcessingStatusEntity(
                mediaId = doneId,
                stage = "visual",
                state = "done",
                producerVersion = "mlkit_1",
                settingsDigest = "default",
                updatedAt = now
            )
        )
        repo.dao.upsertProcessingStatus(
            ProcessingStatusEntity(
                mediaId = doneId,
                stage = "local_face",
                state = "done",
                producerVersion = "mlkit_1",
                settingsDigest = "default",
                updatedAt = now
            )
        )

        val needingResume = repo.dao.getItemsNeedingLocalAnalysis()
        val resumeIds = needingResume.map { it.id }.toSet()
        assertTrue("Pending item must be resumed", pendingId in resumeIds)
        assertTrue("Half-analyzed item must be resumed", halfId in resumeIds)
        assertFalse("Completed item must not be re-queued", doneId in resumeIds)
    }

    @Test
    fun searchMatchesFilenameAlbumAndLabelsUsingDirectDbSnapshot() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_diwali_1",
                mediaType = "image",
                visualLabels = "celebration, lights",
                indexTier = "pending_pc_sync",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/diwali_01",
                mediaId = mediaId,
                album = "Diwali Trip",
                bucketId = "diwali_bucket",
                displayName = "IMG_DIWALI_FAMILY.jpg"
            )
        )

        val snapshot = repo.dao.getActiveTimelineSnapshot()
        assertEquals(1, snapshot.size)

        // Search by album name even while item is still pending full AI analysis
        val albumRes = ranker.search("diwali", snapshot, includeScreenshots = true)
        assertEquals(1, albumRes.results.size)
        assertEquals(mediaId, albumRes.results.first().timelineItem.item?.id)
    }

    @Test
    fun peopleQueryReturnsFaceCropPathForCrispAvatars() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "hash_maa_1", mediaType = "image", updatedAt = now)
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/maa_1",
                mediaId = mediaId,
                album = "Family",
                bucketId = "family_bucket",
                displayName = "IMG_MAA_1.jpg"
            )
        )
        val pid = repo.dao.insertPerson(
            PersonEntity(personUuid = "p-crop-1", displayName = "Maa", updatedAt = now)
        )
        repo.dao.insertFace(
            FaceEntity(
                faceUuid = "face-maa-1",
                mediaId = mediaId,
                personId = pid,
                bboxNormJson = "[0.2,0.2,0.6,0.6]",
                confidence = 0.95f,
                qualityScore = 0.9f
            )
        )
        repo.dao.insertRefCrop(
            PersonRefCropEntity(
                personId = pid,
                sourceFaceUuid = "face-maa-1",
                cropPath = "/data/user/0/com.example/files/face_crops/face_maa.jpg"
            )
        )

        val people = repo.peopleWithCounts.first()
        assertEquals(1, people.size)
        assertEquals("/data/user/0/com.example/files/face_crops/face_maa.jpg", people.first().coverCropPath)
    }

    @Test
    fun pauseLocalIndexingPreferencePersistsInDataStore() = runTest {
        val prefsRepo = PreferencesRepository(ApplicationProvider.getApplicationContext())
        prefsRepo.setLocalIndexingPaused(true)
        assertTrue(prefsRepo.preferences.first().localIndexingPaused)
        prefsRepo.setLocalIndexingPaused(false)
        assertFalse(prefsRepo.preferences.first().localIndexingPaused)
    }

    @Test
    fun photosScreenHidesDayNightIconsAndShowsStablePauseButtonWithoutFlashingBanner() {
        val sampleItem = TimelineMediaItem(
            copy = MediaCopyEntity(
                mobileUri = "content://test/photo_1",
                mediaId = 10L,
                album = "Camera",
                bucketId = "cam",
                displayName = "IMG_10.jpg"
            ),
            item = MediaItemEntity(
                id = 10L,
                fileHash = "h10",
                mediaType = "image",
                solarPhase = "night",
                indexTier = "pending_pc_sync",
                updatedAt = "2026-12-06T12:00:00Z"
            ),
            noteBody = null
        )

        var pausedClicked = false
        composeRule.setContent {
            AiGalleryTheme {
                PhotosScreen(
                    timeline = listOf(sampleItem),
                    people = emptyList(),
                    preferences = UserPreferences(localIndexingPaused = false),
                    ingestProgress = IngestProgressState(
                        isRunning = true,
                        done = 2,
                        total = 10,
                        statusText = "Organizing 10 photos..."
                    ),
                    pickerGrantCount = 1,
                    onAddPhotosClick = {},
                    onOpenPairPc = {},
                    onOpenMedia = {},
                    onQuickNamePerson = { _, _, _, _ -> },
                    onDismissFaceNudge = {},
                    onDismissTryCard = {},
                    onAnalyzePendingNow = {},
                    onPauseLocalIndexing = { pausedClicked = true },
                    onResumeLocalIndexing = {}
                )
            }
        }

        // Day/Night sun & moon badges must NOT appear on photo thumbnails
        composeRule.onAllNodesWithContentDescription("Night").assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Day").assertCountEquals(0)

        // Pause button must be visible & clickable while organizing, and pending banner must stay hidden (no flashing!)
        composeRule.onNodeWithTag("pause_local_indexing_button").assertIsDisplayed().performClick()
        assertTrue(pausedClicked)
        composeRule.onAllNodesWithText("Finish Organizing").assertCountEquals(0)
    }

    @Test
    fun searchScreenShowsCompactConfidencePillAndHidesBottomVoiceOverResults() {
        val sampleItem = TimelineMediaItem(
            copy = MediaCopyEntity(
                mobileUri = "content://test/photo_20",
                mediaId = 20L,
                album = "Camera",
                bucketId = "cam",
                displayName = "IMG_20.jpg"
            ),
            item = MediaItemEntity(
                id = 20L,
                fileHash = "h20",
                mediaType = "image",
                indexTier = "mobile_draft",
                updatedAt = "2026-12-06T12:00:00Z"
            ),
            noteBody = null
        )

        val response = SearchResponse(
            parsedQuery = ParsedQuery(
                rawQuery = "beach",
                personSlots = emptyList(),
                placeFilter = null,
                solarPhases = emptySet(),
                solarLabel = null,
                mediaTypeHint = null,
                yearFilter = null,
                monthFilter = null,
                explicitlyRequestsScreenshots = false,
                semanticTerms = listOf("beach"),
                expandedActionHints = emptyList(),
                suggestions = emptyList()
            ),
            results = listOf(
                SearchResultCard(
                    timelineItem = sampleItem,
                    score = 0.84,
                    bestTimestampSec = null,
                    evidence = SearchEvidence(
                        matchedVisualOrNote = "Smart match (84%)",
                        matchConfidencePct = 84
                    )
                )
            ),
            partialBanner = null,
            weakRemovalSuggestions = emptyList(),
            pendingIndexCount = 0
        )

        composeRule.setContent {
            AiGalleryTheme {
                SearchScreen(
                    searchState = SearchUiState(
                        query = "beach",
                        response = response,
                        voiceCapability = VoiceCapabilityInfo(
                            state = VoiceAvailabilityState.ON_DEVICE_READY,
                            statusLabel = "Offline voice ready",
                            guidance = "Speak naturally"
                        )
                    ),
                    distinctPlaces = emptyList(),
                    onQueryChange = { _, _ -> },
                    onApplySuggestion = { _, _ -> },
                    onDropFilter = {},
                    onToggleScreenshots = {},
                    onClearQuery = {},
                    onRefreshVoiceCapability = {},
                    onOpenResult = { _, _ -> },
                    libraryCount = 1
                )
            }
        }

        // Compact corner confidence pill ("84%") shown; verbose "Smart match (84%)" footer suppressed!
        composeRule.onNodeWithText("84%").assertIsDisplayed()
        composeRule.onAllNodesWithText("Smart match (84%)").assertCountEquals(0)
        // Bottom giant voice CTA hidden while results are shown so it doesn't cover photos
        composeRule.onAllNodesWithTag("voice_search_button").assertCountEquals(0)
    }

    @Test
    fun albumsScreenCardsAreClickableAndOfferAddFolderButton() {
        var openedAlbumName: String? = null
        var addFolderClicked = false
        val album = AlbumSummary(
            volumeName = "external_primary",
            bucketId = "saf_camera",
            albumName = "Camera",
            itemCount = 12,
            indexedCount = 12,
            coverUri = null,
            isExcluded = false
        )

        composeRule.setContent {
            AiGalleryTheme {
                AlbumsScreen(
                    albums = listOf(album),
                    removedCount = 0,
                    onOpenAlbum = { openedAlbumName = it.albumName },
                    onExcludeAlbum = {},
                    onReincludeAlbum = {},
                    onOpenRemovedItems = {},
                    onAddPhotosToAlbum = { addFolderClicked = true }
                )
            }
        }

        composeRule.onNodeWithTag("albums_add_folder_button").assertIsDisplayed().performClick()
        assertTrue(addFolderClicked)

        composeRule.onNodeWithTag("album_card_saf_camera").assertIsDisplayed().performClick()
        assertEquals("Camera", openedAlbumName)
    }

    @Test
    fun mediaViewerSupportsNextPhotoNavigation() {
        val entry = TimelineMediaItem(
            copy = MediaCopyEntity(
                mobileUri = "content://test/photo_101",
                mediaId = 101L,
                album = "Camera",
                bucketId = "cam",
                displayName = "IMG_101.jpg"
            ),
            item = MediaItemEntity(
                id = 101L,
                fileHash = "h101",
                mediaType = "image",
                width = 1600,
                height = 1200,
                capturedAtUtc = "2026-12-06T10:00:00Z",
                indexTier = "mobile_draft",
                updatedAt = "2026-12-06T10:00:00Z"
            ),
            noteBody = null
        )

        var navigatedToId: Long? = null
        composeRule.setContent {
            AiGalleryTheme {
                MediaViewerScreen(
                    entry = entry,
                    initialTimestampSec = null,
                    segments = emptyList(),
                    faces = emptyList(),
                    allPeople = emptyList(),
                    memoryNote = null,
                    processingStatuses = emptyList(),
                    similarOriginal = null,
                    captionsDefaultOn = true,
                    onBack = {},
                    onSaveNote = { _, _ -> },
                    onClearNote = {},
                    onAddUtterance = { _, _, _, _ -> },
                    onReassignFace = { _, _ -> },
                    onCreateAndAssignPerson = { _, _, _, _, _, _ -> },
                    onRemoveFromGallery = {},
                    onMarkSystemTrashed = {},
                    onExportVideoMoment = { _, _, _ -> com.example.media.ClipExportResult.Failure("noop") },
                    onLaunchShareIntent = { _, _ -> },
                    siblingMediaIds = listOf(100L, 101L, 102L),
                    onNavigateToMedia = { navigatedToId = it }
                )
            }
        }

        composeRule.onNodeWithText("2 / 3").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_next_button").assertIsDisplayed().performClick()
        assertEquals(102L, navigatedToId)
    }
}
