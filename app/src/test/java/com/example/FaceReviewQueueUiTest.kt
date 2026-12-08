package com.example

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.db.FaceEntity
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.ui.GalleryViewModel
import com.example.ui.screens.FaceReviewQueueScreen
import com.example.ui.theme.AiGalleryTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class FaceReviewQueueUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun faceReviewQueueScreen_confirmReassignCreateAndPcSyncStatus_workEndToEnd() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = GalleryViewModel(app)

        val bharatId: Long
        val face1Id: Long
        val face2Id: Long
        runBlocking {
            val dao = vm.repository.dao
            dao.upsertPairedPc(
                PairedPcEntity(
                    pcId = "pc_home_1",
                    pcName = "Living Room PC",
                    hostHint = "127.0.0.1",
                    port = 1,
                    tlsSha256 = "a".repeat(64),
                    sessionToken = "tok_test_1",
                    lastSyncedIdentityVersion = 4
                )
            )
            bharatId = dao.insertPerson(
                PersonEntity(
                    personUuid = "p_bharat_review",
                    displayName = "Bharat",
                    syncPending = false,
                    updatedAt = "2024-12-01T10:00:00Z"
                )
            )
            val m1 = dao.insertMediaItem(
                MediaItemEntity(
                    fileHash = "hash_review_1",
                    mediaType = "image",
                    pcAnalysisState = "ready",
                    updatedAt = "2024-12-01T10:00:00Z"
                )
            )
            val m2 = dao.insertMediaItem(
                MediaItemEntity(
                    fileHash = "hash_review_2",
                    mediaType = "image",
                    pcAnalysisState = "ready",
                    updatedAt = "2024-12-01T10:00:00Z"
                )
            )
            dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/images/media/$m1",
                    mediaId = m1,
                    displayName = "IMG_1.jpg",
                    album = "Camera",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/images/media/$m2",
                    mediaId = m2,
                    displayName = "IMG_2.jpg",
                    album = "Camera",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            face1Id = dao.insertFace(
                FaceEntity(
                    faceUuid = "f_uncertain_1",
                    mediaId = m1,
                    personId = bharatId,
                    suggestedPersonUuid = "p_bharat_review",
                    bboxNormJson = "[0.2,0.15,0.65,0.65]",
                    confidence = 0.74f,
                    qualityScore = 0.8f,
                    reviewState = "uncertain"
                )
            )
            face2Id = dao.insertFace(
                FaceEntity(
                    faceUuid = "f_uncertain_2",
                    mediaId = m2,
                    personId = bharatId,
                    suggestedPersonUuid = "p_bharat_review",
                    bboxNormJson = "[0.25,0.2,0.7,0.75]",
                    confidence = 0.68f,
                    qualityScore = 0.75f,
                    reviewState = "uncertain"
                )
            )
        }

        composeRule.setContent {
            AiGalleryTheme {
                FaceReviewQueueScreen(
                    viewModel = vm,
                    onBack = {},
                    onOpenPerson = {},
                    onOpenPcSync = {}
                )
            }
        }

        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("face_review_focus_card").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("face_review_sync_card").assertIsDisplayed()
        composeRule.onNodeWithTag("face_review_confirm_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("face_review_reassign_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("face_review_reject_button").performScrollTo().assertIsDisplayed()

        // 1. Confirm first uncertain face -> locks to Bharat and marks syncPending = true
        composeRule.onNodeWithTag("face_review_confirm_button").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            runBlocking { vm.repository.dao.getFaceById(face1Id)?.reviewState == "confirmed" }
        }
        runBlocking {
            assertTrue(vm.repository.dao.getPersonById(bharatId)?.syncPending == true)
        }

        // 2. Switch to Queue List mode and verify second item is rendered
        composeRule.onNodeWithTag("face_review_mode_list").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("face_review_queue_item_$face2Id").fetchSemanticsNodes().isNotEmpty()
        }

        // 3. Reassign second face to a newly created person "Rohan"
        composeRule.onNodeWithTag("queue_item_reassign_$face2Id").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("face_review_create_person_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("face_review_new_person_name_input").performTextInput("Rohan")
        composeRule.onNodeWithTag("face_review_save_new_person_button").performClick()

        // 4. Queue is now empty -> caught-up state displays & Rohan owns face2 with syncPending = true
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag("face_review_empty_state").fetchSemanticsNodes().isNotEmpty()
        }
        runBlocking {
            val f2 = vm.repository.dao.getFaceById(face2Id)
            assertEquals("confirmed", f2?.reviewState)
            val rohan = f2?.personId?.let { vm.repository.dao.getPersonById(it) }
            assertEquals("Rohan", rohan?.displayName)
            assertTrue(rohan?.syncPending == true)
        }
    }
}
