package com.example

import android.app.Application
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.db.FaceEntity
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.VideoMomentEntity
import com.example.sync.PcConnectionUiState
import com.example.sync.PcSyncClient
import com.example.sync.SyncRunOutcome
import com.example.ui.GalleryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GalleryViewModelErrorRecoveryTest {

    private lateinit var app: Application
    private lateinit var vm: GalleryViewModel
    private lateinit var vmStore: ViewModelStore
    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        vm = GalleryViewModel(app)
        vmStore = ViewModelStore()
        vmStore.put("vm", vm)
        runBlocking {
            withContext(Dispatchers.IO) { vm.database.clearAllTables() }
            val pending = vm.preferencesRepository.getPendingDeletedHashes()
            if (pending.isNotEmpty()) {
                vm.preferencesRepository.removePendingDeletedHashes(pending)
            }
            vm.dismissSnackbar()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        vmStore.clear()
        runBlocking {
            withContext(Dispatchers.IO) { vm.database.clearAllTables() }
            val pending = vm.preferencesRepository.getPendingDeletedHashes()
            if (pending.isNotEmpty()) {
                vm.preferencesRepository.removePendingDeletedHashes(pending)
            }
        }
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
    }

    private fun jsonResponse(req: okhttp3.Request, code: Int, body: String, headers: Map<String, String> = emptyMap()): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "ERR")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private suspend fun awaitCondition(timeoutMs: Long = 5000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            delay(25L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    @Test
    fun syncNow_withoutUiCollector_findsPairedPcFromDb_andHandlesEmptyAndErrorCleanly() = runBlocking {
        // 1. No PC paired -> shows prompt and never leaves isSyncing=true
        vm.syncNow()
        awaitCondition { vm.snackbar.value?.message == "Connect a Home PC first to start analysis." }
        assertFalse(vm.pcSyncUi.value.isSyncing)

        // 2. Pair a PC via QR WITHOUT collecting vm.pairedPcs, then immediately call syncNow()
        val handshakeCalls = AtomicInteger(0)
        val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> {
                    handshakeCalls.incrementAndGet()
                    jsonResponse(req, 500, """{"detail":"transient"}""")
                }
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()
        vm.pcSyncClient.httpClientFactory = { fakeClient }
        vm.pcSyncClient.baseUrlFactory = { h, p -> "https://$h:$p" }

        val qr = JSONObject().apply {
            put("pc_id", "pc_vm_1")
            put("pc_name", "Study PC")
            put("host", "192.168.1.90")
            put("port", 8765)
            put("tls_sha256", "a".repeat(64))
            put("token", "tok_vm_1")
        }.toString()
        assertTrue(vm.pairFromQrPayload(qr))

        // Deliberately DO NOT collect vm.pairedPcs; call syncNow immediately
        vm.syncNow()
        awaitCondition { handshakeCalls.get() >= 1 && vm.snackbar.value?.message?.contains("500") == true }
        assertTrue(
            "Expected HTTP 500 error message, got ${vm.snackbar.value?.message}",
            vm.snackbar.value?.message?.contains("500") == true
        )
        assertFalse(vm.pcSyncUi.value.isSyncing)
    }

    @Test
    fun pauseSync_rapidDoubleSyncNow_andForgetPc_recoverCleanly() = runBlocking {
        val snackbarHistory = CopyOnWriteArrayList<String>()

        // Idle pauseSync must NOT show a bogus "Transfer paused" snackbar
        vm.dismissSnackbar()
        vm.pauseSync()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, vm.snackbar.value)

        val pc = PairedPcEntity(
            pcId = "pc_vm_ctrl",
            pcName = "Living Room PC",
            hostHint = "192.168.1.91",
            port = 8765,
            tlsSha256 = "b".repeat(64),
            sessionToken = "tok_ctrl",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        vm.repository.savePairedPc(pc)

        // Seed an item in 'processing' state (verified after forgetPc; no active copy during rapid sync test)
        val mid = vm.repository.dao.insertMediaItem(
            MediaItemEntity(fileHash = "c".repeat(64), mediaType = "image", pcAnalysisState = "processing", updatedAt = "2026-01-01T00:00:00Z")
        )

        val firstEntered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val handshakeCount = AtomicInteger(0)

        val blockingClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val n = handshakeCount.incrementAndGet()
            if (req.url.encodedPath == "/sync/handshake") {
                if (n == 1) {
                    firstEntered.countDown()
                    allowFinish.await(2, TimeUnit.SECONDS)
                }
                jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_vm_ctrl","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
            } else if (req.url.encodedPath == "/sync/ack") {
                jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
            } else {
                jsonResponse(req, 200, "{}")
            }
        }.build()
        vm.pcSyncClient.httpClientFactory = { blockingClient }
        vm.pcSyncClient.baseUrlFactory = { h, p -> "https://$h:$p" }

        // Start sync 1, wait until inside HTTP call, then start sync 2 immediately
        vm.syncNow(pc.pcId)
        awaitCondition { firstEntered.count == 0L }
        allowFinish.countDown()
        vm.syncNow(pc.pcId)
        awaitCondition { handshakeCount.get() >= 2 && !vm.pcSyncUi.value.isSyncing && vm.snackbar.value != null }
        vm.snackbar.value?.message?.let { snackbarHistory.add(it) }
        assertFalse("Rapid second syncNow must not flash Transfer paused", snackbarHistory.any { it.contains("paused", ignoreCase = true) })

        // Now test pauseSync while active, then forgetPc while active
        val pauseEntered = CountDownLatch(1)
        val pauseRelease = CountDownLatch(1)
        val slowClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/sync/handshake") {
                pauseEntered.countDown()
                pauseRelease.await(2, TimeUnit.SECONDS)
            }
            jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_vm_ctrl","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
        }.build()
        vm.pcSyncClient.httpClientFactory = { slowClient }

        vm.dismissSnackbar()
        vm.syncNow(pc.pcId)
        awaitCondition { pauseEntered.count == 0L }
        vm.pauseSync()
        pauseRelease.countDown()
        awaitCondition { vm.snackbar.value?.message?.contains("Transfer paused") == true }
        assertFalse(vm.pcSyncUi.value.isSyncing)

        // Start another sync and call forgetPc while it is running
        val forgetEntered = CountDownLatch(1)
        val forgetRelease = CountDownLatch(1)
        val forgetClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/sync/handshake") {
                forgetEntered.countDown()
                forgetRelease.await(2, TimeUnit.SECONDS)
            }
            jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_vm_ctrl","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
        }.build()
        vm.pcSyncClient.httpClientFactory = { forgetClient }

        vm.syncNow(pc.pcId)
        awaitCondition { forgetEntered.count == 0L }
        vm.forgetPc(pc.pcId)
        forgetRelease.countDown()
        awaitCondition { vm.snackbar.value?.message == "Disconnected PC from this phone" }
        assertEquals(emptyList<PairedPcEntity>(), vm.repository.dao.getAllPairedPcs())
        assertEquals("pending_pc", vm.repository.dao.getMediaItemById(mid)?.pcAnalysisState)
        assertEquals(PcConnectionUiState.NO_PC_CONNECTED, vm.pcSyncUi.value.uiState)
    }

    @Test
    fun syncDeviceMediaLibrary_offlineExternalDeletion_persistsHashes_andDrainsOnNextSync() = runBlocking {
        val pc = PairedPcEntity(
            pcId = "pc_offline_del",
            pcName = "Home PC",
            hostHint = "192.168.1.92",
            port = 8765,
            tlsSha256 = "d".repeat(64),
            sessionToken = "tok_del",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        vm.repository.savePairedPc(pc)

        val missingFile = File(app.cacheDir, "deleted_externally_vm_test.jpg").apply { delete() }
        val deletedHash = "e".repeat(64)
        val mid = vm.repository.dao.insertMediaItem(
            MediaItemEntity(fileHash = deletedHash, mediaType = "image", pcAnalysisState = "ready", updatedAt = "2026-01-01T00:00:00Z")
        )
        vm.repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = Uri.fromFile(missingFile).toString(),
                mediaId = mid,
                sourceKind = "saf_tree",
                displayName = "deleted.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "b_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )

        // PC is offline during external deletion reconciliation
        val offlineClient = OkHttpClient.Builder().addInterceptor { _ ->
            throw IOException("PC unreachable")
        }.build()
        vm.pcSyncClient.httpClientFactory = { offlineClient }
        vm.pcSyncClient.baseUrlFactory = { h, p -> "https://$h:$p" }

        vm.syncDeviceMediaLibrary(silent = true)
        awaitCondition {
            vm.repository.dao.getMediaItemByHash(deletedHash) == null &&
                deletedHash in vm.preferencesRepository.getPendingDeletedHashes()
        }

        // Now PC comes back online; syncNow drains the persisted deletion hash
        val revokedOnPc = CopyOnWriteArrayList<String>()
        val onlineClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_offline_del","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                "/sync/revoke-items" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    val arr = JSONObject(body).getJSONArray("file_hashes")
                    for (i in 0 until arr.length()) revokedOnPc.add(arr.getString(i))
                    jsonResponse(req, 200, """{"ok":true}""")
                }
                "/sync/ack" -> jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                else -> jsonResponse(req, 200, "{}")
            }
        }.build()
        vm.pcSyncClient.httpClientFactory = { onlineClient }

        vm.syncNow(pc.pcId)
        awaitCondition { vm.preferencesRepository.getPendingDeletedHashes().isEmpty() && !vm.pcSyncUi.value.isSyncing }
        assertTrue(deletedHash in revokedOnPc)
    }

    @Test
    fun retryFailedItems_withoutUiCollector_resetsFailedAndStartsSync() = runBlocking {
        val pc = PairedPcEntity(
            pcId = "pc_retry_vm",
            pcName = "Home PC",
            hostHint = "192.168.1.93",
            port = 8765,
            tlsSha256 = "f".repeat(64),
            sessionToken = "tok_retry",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        vm.repository.savePairedPc(pc)
        val fHash = "1".repeat(64)
        val mid = vm.repository.dao.insertMediaItem(
            MediaItemEntity(fileHash = fHash, mediaType = "image", pcAnalysisState = "failed", updatedAt = "2026-01-01T00:00:00Z")
        )
        val tempPhoto = File(app.cacheDir, "retry_vm_photo.jpg").apply { writeBytes("RETRY_VM_DATA".toByteArray()) }
        tempFiles.add(tempPhoto)
        vm.repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = Uri.fromFile(tempPhoto).toString(),
                mediaId = mid,
                displayName = "retry_vm_photo.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "b_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )

        val handshakeSeen = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> {
                    handshakeSeen.incrementAndGet()
                    jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_retry_vm","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                }
                "/sync/plan" -> jsonResponse(
                    req,
                    200,
                    JSONObject().put(
                        "items",
                        JSONArray().put(
                            JSONObject().put("file_hash", fHash).put("missing_stages", JSONArray()).put("needs_upload", false)
                        )
                    ).toString()
                )
                "/sync/trigger-upgrade" -> jsonResponse(req, 200, """{"ok":true,"state":"queued"}""")
                "/sync/status" -> jsonResponse(req, 200, """{"state":"ready","progress":1.0}""")
                "/sync/pull-delta" -> {
                    val bid = req.url.queryParameter("batch_id").orEmpty()
                    val delta = JSONObject().put("batch_id", bid).put("items", JSONArray().put(JSONObject().apply {
                        put("file_hash", fHash)
                        put("all_required_stages_ok", true)
                        put("stages", JSONObject().put("scenes", "done"))
                        put("scene_description", "Recovered scene")
                    })).put("people_updates", JSONArray()).toString()
                    jsonResponse(req, 200, delta, mapOf("X-Delta-Sha256" to sha256Hex(delta.toByteArray())))
                }
                "/sync/ack" -> jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()
        vm.pcSyncClient.httpClientFactory = { client }
        vm.pcSyncClient.baseUrlFactory = { h, p -> "https://$h:$p" }

        vm.retryFailedItems()
        awaitCondition { handshakeSeen.get() >= 1 && vm.repository.dao.getMediaItemById(mid)?.pcAnalysisState == "ready" }
        assertEquals("Recovered scene", vm.repository.dao.getMediaItemById(mid)?.sceneDescription)
    }

    @Test
    fun galleryDao_safeUpserts_neverCascadeDeleteChildRows_and_pcSyncClientRecoversUploadingStatus() = runBlocking {
        // 1. Person conflict by PK or person_uuid must NOT cascade-null FaceEntity.personId
        val mediaId = vm.repository.dao.insertMediaItem(
            MediaItemEntity(fileHash = "2".repeat(64), mediaType = "video", pcAnalysisState = "ready", updatedAt = "2026-01-01T00:00:00Z")
        )
        val personId = vm.repository.dao.insertPerson(
            PersonEntity(personUuid = "p-safe-1", displayName = "Alice", updatedAt = "2026-01-01T00:00:00Z")
        )
        val momentId = vm.repository.dao.insertVideoMoment(
            VideoMomentEntity(mediaId = mediaId, momentType = "speech_utterance", startSec = 1.0, endSec = 3.0, transcript = "Hello", source = "manual")
        )
        val faceId = vm.repository.dao.insertFace(
            FaceEntity(faceUuid = "f-safe-1", mediaId = mediaId, personId = personId, momentId = momentId, bboxNormJson = "[0.1,0.1,0.5,0.5]")
        )
        val vec = FloatArray(EmbeddingGemmaEngine.FULL_DIMS) { if (it == 0) 1f else 0f }
        vm.repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = mediaId,
                momentId = momentId,
                modality = "speech",
                dims = EmbeddingGemmaEngine.FULL_DIMS,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                updatedAt = "2026-01-01T00:00:00Z"
            )
        )

        // Trigger unique person_uuid conflict via insertPerson (previously OnConflictStrategy.REPLACE wiped faces.person_id!)
        val returnedPid = vm.repository.dao.insertPerson(
            PersonEntity(personUuid = "p-safe-1", displayName = "Alice Updated", updatedAt = "2026-01-02T00:00:00Z")
        )
        assertEquals(personId, returnedPid)
        assertEquals("Alice Updated", vm.repository.dao.getPersonById(personId)?.displayName)
        assertEquals(personId, vm.repository.dao.getFaceById(faceId)?.personId)

        // Trigger PK conflict on VideoMomentEntity (previously REPLACE cascade-deleted media_embeddings and nulled faces.moment_id!)
        val returnedMid = vm.repository.dao.insertVideoMoment(
            VideoMomentEntity(id = momentId, mediaId = mediaId, momentType = "speech_utterance", startSec = 1.0, endSec = 3.0, transcript = "Hello Edited", source = "manual")
        )
        assertEquals(momentId, returnedMid)
        assertEquals(1, vm.repository.dao.getEmbeddingsForMediaIds(listOf(mediaId), EmbeddingGemmaEngine.MODEL_ID, EmbeddingGemmaEngine.MODEL_REVISION).size)
        assertEquals(momentId, vm.repository.dao.getFaceById(faceId)?.momentId)

        // Trigger unique face_uuid conflict via insertFace -> preserves faceId!
        val returnedFid = vm.repository.dao.insertFace(
            FaceEntity(faceUuid = "f-safe-1", mediaId = mediaId, personId = personId, momentId = momentId, bboxNormJson = "[0.2,0.2,0.6,0.6]")
        )
        assertEquals(faceId, returnedFid)

        // 2. EmbeddingGemmaEngine.truncateAndNormalize rejects NaN/Infinity instead of leaking NaNs
        val badRaw = FloatArray(EmbeddingGemmaEngine.FULL_DIMS) { if (it == 3) Float.NaN else 1f }
        assertEquals(0, EmbeddingGemmaEngine.truncateAndNormalize(badRaw).size)

        // 3. PcSyncClient recovers when /sync/status returns 'uploading' (PC restarted & lost temp upload) instead of hanging 20min
        val pc = PairedPcEntity("pc_stat_up", "PC", "192.168.1.94", 8765, "a".repeat(64), "tok_stat", lastSyncUtc = "2026-01-01T00:00:00Z", lastSyncedIdentityVersion = 1)
        vm.repository.savePairedPc(pc)
        val devId = "dev_stat"
        val photo = File(app.cacheDir, "status_reupload.jpg").apply { writeBytes("REUPLOAD_ME".toByteArray()) }
        tempFiles.add(photo)
        val pHash = sha256Hex("REUPLOAD_ME".toByteArray())
        val pMid = vm.repository.dao.insertMediaItem(MediaItemEntity(fileHash = pHash, mediaType = "image", pcAnalysisState = "processing", updatedAt = "2026-01-01T00:00:00Z"))
        vm.repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = Uri.fromFile(photo).toString(),
                mediaId = pMid,
                displayName = "status_reupload.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "b_cam",
                sizeBytes = photo.length(),
                accessible = true,
                copyRemovalState = "active"
            )
        )
        val stuckBatchId = "b_stuck_up"
        vm.repository.dao.upsertSyncBatch(SyncBatchEntity(devId, pc.pcId, stuckBatchId, "2026-01-01T00:00:00Z", "processing", totalItems = 1))

        val statusCalls = AtomicInteger(0)
        val uploadedBytes = AtomicInteger(0)
        val reuploadClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_stat_up","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                "/sync/batch-state" -> {
                    val state = if (statusCalls.get() == 0) "queued" else "uploading"
                    jsonResponse(req, 200, """{"batch_id":"$stuckBatchId","state":"$state","files":{}}""")
                }
                "/sync/status" -> {
                    val c = statusCalls.incrementAndGet()
                    if (c == 1) jsonResponse(req, 200, """{"batch_id":"$stuckBatchId","state":"uploading","progress":0.0}""")
                    else jsonResponse(req, 200, """{"batch_id":"$stuckBatchId","state":"ready","progress":1.0}""")
                }
                "/sync/plan" -> jsonResponse(req, 200, JSONObject().put("items", JSONArray().put(JSONObject().put("file_hash", pHash).put("missing_stages", JSONArray().put("ocr")).put("needs_upload", true))).toString())
                "/sync/upload-drafts" -> {
                    val data = Buffer().also { req.body?.writeTo(it) }.readByteArray()
                    uploadedBytes.addAndGet(data.size)
                    jsonResponse(req, 200, """{"ok":true,"bytes_received":${data.size},"complete":true,"sha256_verified":true}""")
                }
                "/sync/trigger-upgrade" -> jsonResponse(req, 200, """{"ok":true,"state":"queued"}""")
                "/sync/pull-delta" -> {
                    val bid = req.url.queryParameter("batch_id").orEmpty()
                    val delta = JSONObject().put("batch_id", bid).put("items", JSONArray().put(JSONObject().apply {
                        put("file_hash", pHash)
                        put("all_required_stages_ok", true)
                        put("stages", JSONObject().put("ocr", "done"))
                        put("stage_results", JSONObject().put("ocr", JSONObject().put("ocr", JSONArray().put(JSONObject().put("text", "HEALED_UPLOAD")))))
                    })).put("people_updates", JSONArray()).toString()
                    jsonResponse(req, 200, delta, mapOf("X-Delta-Sha256" to sha256Hex(delta.toByteArray())))
                }
                "/sync/ack" -> jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()
        val syncClient = PcSyncClient(app, vm.repository, httpClientFactory = { reuploadClient }, baseUrlFactory = { h, p -> "https://$h:$p" })
        val outcome = syncClient.syncWithPairedPc(devId, pc)
        assertTrue("Expected Success, got $outcome", outcome is SyncRunOutcome.Success)
        assertTrue(uploadedBytes.get() > 0)
        assertEquals("HEALED_UPLOAD", vm.repository.dao.getMediaItemByHash(pHash)?.ocrText)
    }

    @Test
    fun pcSyncClient_unwrapsWrappedCertificateMismatch_andBlocksPc() = runBlocking {
        val pc = PairedPcEntity(
            pcId = "pc_cert_wrap",
            pcName = "Study PC",
            hostHint = "192.168.1.95",
            port = 8765,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_cert",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        vm.repository.savePairedPc(pc)

        val wrappedPinClient = OkHttpClient.Builder().addInterceptor { _ ->
            throw javax.net.ssl.SSLHandshakeException("Handshake failed").apply {
                initCause(
                    com.example.sync.CertificatePinMismatchException(
                        expectedSha256 = "a".repeat(64),
                        actualSha256 = "f".repeat(64)
                    )
                )
            }
        }.build()
        val syncClient = PcSyncClient(
            app,
            vm.repository,
            httpClientFactory = { wrappedPinClient },
            baseUrlFactory = { h, p -> "https://$h:$p" }
        )
        val outcome = syncClient.syncWithPairedPc("dev_cert", pc)
        assertTrue("Expected CertificateMismatch, got $outcome", outcome is SyncRunOutcome.CertificateMismatch)
        assertTrue(vm.repository.dao.getPairedPc(pc.pcId)?.certMismatchBlocked == true)
    }

    @Test
    fun pcSyncClient_retriesPullDeltaShaMismatch_sendsProxyInputKindForCacheOnly_andFailsFastOn401() = runBlocking {
        val pc = PairedPcEntity(
            pcId = "pc_pull_retry",
            pcName = "Study PC",
            hostHint = "192.168.1.96",
            port = 8765,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_pull",
            videoUploadMode = "proxy_720p",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        vm.repository.savePairedPc(pc)

        val vidHash = "3".repeat(64)
        val vidId = vm.repository.dao.insertMediaItem(
            MediaItemEntity(fileHash = vidHash, mediaType = "video", pcAnalysisState = "pending_pc", updatedAt = "2026-01-01T00:00:00Z")
        )
        val tempVid = File(app.cacheDir, "cache_only_vid.mp4").apply { writeBytes("VID_BYTES".toByteArray()) }
        tempFiles.add(tempVid)
        vm.repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = Uri.fromFile(tempVid).toString(),
                mediaId = vidId,
                displayName = "cache_only_vid.mp4",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "b_cam",
                sizeBytes = tempVid.length(),
                accessible = true,
                copyRemovalState = "active"
            )
        )

        val pullAttempts = AtomicInteger(0)
        val triggeredInputKind = AtomicInteger(0)
        var capturedTriggerInputKind = ""
        val retryClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_pull_retry","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                "/sync/plan" -> jsonResponse(
                    req,
                    200,
                    JSONObject().put(
                        "items",
                        JSONArray().put(
                            JSONObject().put("file_hash", vidHash).put("missing_stages", JSONArray().put("captions")).put("needs_upload", false)
                        )
                    ).toString()
                )
                "/sync/trigger-upgrade" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    val items = JSONObject(body).getJSONArray("media_items")
                    capturedTriggerInputKind = items.getJSONObject(0).getString("input_kind")
                    triggeredInputKind.incrementAndGet()
                    jsonResponse(req, 200, """{"ok":true,"state":"queued"}""")
                }
                "/sync/status" -> jsonResponse(req, 200, """{"state":"ready","progress":1.0}""")
                "/sync/pull-delta" -> {
                    val attempt = pullAttempts.incrementAndGet()
                    val bid = req.url.queryParameter("batch_id").orEmpty()
                    val delta = JSONObject().put("batch_id", bid).put("items", JSONArray().put(JSONObject().apply {
                        put("file_hash", vidHash)
                        put("all_required_stages_ok", true)
                        put("stages", JSONObject().put("captions", "done"))
                        put("scene_description", "Cached proxy video scene")
                    })).put("people_updates", JSONArray()).toString()
                    val badOrGoodSha = if (attempt == 1) "0".repeat(64) else sha256Hex(delta.toByteArray())
                    jsonResponse(req, 200, delta, mapOf("X-Delta-Sha256" to badOrGoodSha))
                }
                "/sync/ack" -> jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()

        val syncClient = PcSyncClient(app, vm.repository, httpClientFactory = { retryClient }, baseUrlFactory = { h, p -> "https://$h:$p" })
        val outcome = syncClient.syncWithPairedPc("dev_pull", pc)
        assertTrue("Expected Success after retry, got $outcome", outcome is SyncRunOutcome.Success)
        assertEquals(2, pullAttempts.get())
        assertEquals(1, triggeredInputKind.get())
        assertEquals("proxy_720p", capturedTriggerInputKind)
        assertEquals("Cached proxy video scene", vm.repository.dao.getMediaItemById(vidId)?.sceneDescription)

        // /sync/plan returning 401 fails fast instead of uploading everything blindly
        val plan401Client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_pull_retry","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                "/sync/plan" -> jsonResponse(req, 401, """{"detail":"revoked"}""")
                "/sync/ack" -> jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()
        vm.repository.dao.updateMediaItem(
            vm.repository.dao.getMediaItemById(vidId)!!.copy(pcAnalysisState = "pending_pc")
        )
        val failClient = PcSyncClient(app, vm.repository, httpClientFactory = { plan401Client }, baseUrlFactory = { h, p -> "https://$h:$p" })
        val failOutcome = failClient.syncWithPairedPc("dev_pull", pc)
        assertTrue("Expected Error on 401 /sync/plan, got $failOutcome", failOutcome is SyncRunOutcome.Error)
        assertTrue((failOutcome as SyncRunOutcome.Error).message.contains("Pairing expired", ignoreCase = true))
    }
}
