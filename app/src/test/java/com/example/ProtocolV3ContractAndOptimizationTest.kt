package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonEntity
import com.example.search.HybridRanker
import com.example.sync.PcDeltaCommitter
import com.example.sync.PcSyncClient
import com.example.sync.PcSyncV3Protocol
import com.example.sync.SyncProgressUpdate
import com.example.sync.SyncRunOutcome
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProtocolV3ContractAndOptimizationTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository
    private val tempFiles = mutableListOf<File>()
    private var activeServer: HttpServer? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
    }

    @After
    fun tearDown() {
        activeServer?.stop(0)
        activeServer = null
        tempFiles.forEach { runCatching { it.delete() } }
        tempFiles.clear()
        db.close()
    }

    private fun createTempMediaFile(prefix: String, ext: String, payloadBytes: ByteArray): Pair<File, String> {
        val file = File.createTempFile(prefix, ext, context.cacheDir)
        file.writeBytes(payloadBytes)
        tempFiles.add(file)
        val sha = MessageDigest.getInstance("SHA-256").digest(payloadBytes).joinToString("") { "%02x".format(it) }
        return file to sha
    }

    private fun sendJson(ex: HttpExchange, code: Int, body: String, extraHeaders: Map<String, String> = emptyMap()) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json")
        extraHeaders.forEach { (k, v) -> ex.responseHeaders.set(k, v) }
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun readBody(ex: HttpExchange): ByteArray {
        val out = ByteArrayOutputStream()
        ex.requestBody.use { it.copyTo(out) }
        return out.toByteArray()
    }

    private fun parseQuery(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        return rawQuery.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
        }.toMap()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun protocolV3EndToEnd_handshakeIdentityStatePlanPipelinedUploadAndStageDeltaCommit() = runBlocking {
        val now = repository.nowUtcIso()

        // Create 3 local media items: 1 cached-only on PC, 1 fresh photo, 1 fresh video
        val (_, cachedImgHash) = createTempMediaFile("cached_img", ".jpg", "cached-image-bytes".toByteArray())
        val (freshImgFile, freshImgHash) = createTempMediaFile("fresh_img", ".jpg", "fresh-image-payload-001".toByteArray())
        val (freshVidFile, freshVidHash) = createTempMediaFile("fresh_vid", ".mp4", "fresh-video-payload-002".toByteArray())

        val cachedImgId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = cachedImgHash,
                mediaType = "image",
                capturedAtUtc = "2024-07-01T10:00:00Z",
                captureDateOnly = "2024-07-01",
                pcAnalysisState = "pending_pc",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$cachedImgHash",
                mediaId = cachedImgId,
                displayName = "cached.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )

        val freshImgId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = freshImgHash,
                mediaType = "image",
                capturedAtUtc = "2024-07-02T11:00:00Z",
                captureDateOnly = "2024-07-02",
                pcAnalysisState = "pending_pc",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = freshImgFile.toURI().toString(),
                mediaId = freshImgId,
                displayName = "fresh.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )

        val freshVidId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = freshVidHash,
                mediaType = "video",
                capturedAtUtc = "2024-07-03T12:00:00Z",
                captureDateOnly = "2024-07-03",
                pcAnalysisState = "pending_pc",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = freshVidFile.toURI().toString(),
                mediaId = freshVidId,
                displayName = "fresh.mp4",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )

        // Seed 2 people, merge p2 into p1 (soft merge!), plus a local unassign/reject correction on cachedImgId
        val p1Id = repository.dao.insertPerson(
            PersonEntity(personUuid = "uuid-alice", displayName = "Alice", syncPending = true, updatedAt = now)
        )
        val p2Id = repository.dao.insertPerson(
            PersonEntity(personUuid = "uuid-alice-dup", displayName = "Alice Old", syncPending = true, updatedAt = now)
        )
        val existingFaceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "face-cached-0",
                mediaId = cachedImgId,
                personId = p1Id,
                pcId = "pc_v3",
                pcPersonId = "pc_cluster_1",
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                startSec = 0.0,
                reviewState = "pc_auto"
            )
        )
        repository.mergePeople(p1Id, listOf(p2Id))
        repository.reassignFace(existingFaceId, null) // creates an unassign -> must map to "reject" on PC!

        // Build deterministic 768D unit vectors
        val imgVec768 = FloatArray(768) { if (it == 0) 0.8f else if (it == 1) 0.6f else 0f }
        val momentVec768 = FloatArray(768) { if (it == 2) 1f else 0f }
        val imgVecB64 = EmbeddingGemmaEngine.floatArrayToBase64(imgVec768)
        val momentVecB64 = EmbeddingGemmaEngine.floatArrayToBase64(momentVec768)

        // Mock Protocol v3 PC Companion HTTP server
        val handshakeProtocols = CopyOnWriteArrayList<Int>()
        val identityStateCalls = AtomicInteger(0)
        val capturedDecisionPayloads = CopyOnWriteArrayList<JSONObject>()
        val uploadedHashes = CopyOnWriteArrayList<String>()
        val batchItemsByBatchId = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()
        val statusPollCounts = ConcurrentHashMap<String, AtomicInteger>()
        val ackedBatches = CopyOnWriteArrayList<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        activeServer = server
        server.executor = Executors.newCachedThreadPool()

        server.createContext("/sync/handshake") { ex ->
            val req = JSONObject(readBody(ex).toString(Charsets.UTF_8))
            handshakeProtocols.add(req.optInt("protocol_version", -1))
            val resp = JSONObject().apply {
                put("protocol_version", 3)
                put("schema_version", 2)
                put("result_schema", "pc-stages-v1")
                put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
                put("embedding_hub_revision", EmbeddingGemmaEngine.HUB_REVISION)
                put("embedding_dimensions", 768)
                put("max_chunk_bytes", 4 * 1024 * 1024)
                put("max_open_batches_per_member", 2)
                put("available_models", JSONObject().apply {
                    put("faces", "insightface-buffalo-l")
                    put("captions", "qwen3-vl-4b")
                    put("ocr", "qwen3-vl-4b")
                    put("speech", "whisper-small")
                    put("embedding", EmbeddingGemmaEngine.MODEL_ID)
                })
                put("upload_buffer", JSONObject().apply {
                    put("max_bytes", 2L * 1024L * 1024L * 1024L)
                    put("free_bytes", 2L * 1024L * 1024L * 1024L)
                    put("max_open_batches_per_member", 2)
                })
                put("batch_policy", JSONObject().apply {
                    put("image_group_items", 64)
                    put("video_group_items", 8)
                    put("image_batch_bytes", 256L * 1024L * 1024L)
                    put("video_batch_bytes", 1024L * 1024L * 1024L)
                })
                put("identity_sync", JSONObject().apply {
                    put("reference_photos_per_person", 15)
                })
            }
            sendJson(ex, 200, resp.toString())
        }

        server.createContext("/sync/identity-state") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val entity = q["entity"] ?: "people"
            val afterId = q["after_id"]
            val callNum = identityStateCalls.incrementAndGet()
            // Simulate a version change on page 2 of the very first attempt -> client MUST restart cleanly
            if (entity == "observations" && callNum == 2) {
                sendJson(ex, 409, JSONObject().put("error", "identity_state_changed").put("identity_version", 6).toString())
                return@createContext
            }
            val resp = if (entity == "people") {
                JSONObject().apply {
                    put("entity", "people")
                    put("identity_version", if (callNum <= 2) 5 else 6)
                    put("items", JSONArray().put(
                        JSONObject().put("person_uuid", "uuid-alice").put("display_name", "Alice").put("edit_revision", 1)
                    ))
                    put("next_after_id", JSONObject.NULL)
                }
            } else {
                // Return observation_id for cachedImgHash so Android backfills FaceEntity.observationId!
                val items = if (afterId == null) {
                    JSONArray().put(
                        JSONObject().apply {
                            put("observation_id", "obs_cached_001")
                            put("file_hash", cachedImgHash)
                            put("pc_person_id", "pc_cluster_1")
                            put("bbox_norm", JSONArray(listOf(0.1, 0.1, 0.4, 0.4)))
                            put("timestamp_sec", JSONObject.NULL)
                            put("quality_score", 0.91)
                            put("identity_basis", "auto_cluster")
                        }
                    )
                } else JSONArray()
                JSONObject().apply {
                    put("entity", "observations")
                    put("identity_version", 6)
                    put("items", items)
                    put("next_after_id", JSONObject.NULL)
                }
            }
            sendJson(ex, 200, resp.toString())
        }

        server.createContext("/sync/identity-decisions") { ex ->
            val req = JSONObject(readBody(ex).toString(Charsets.UTF_8))
            capturedDecisionPayloads.add(req)
            val resp = JSONObject().apply {
                put("ok", true)
                put("applied", JSONObject().apply {
                    put("identity_version", 7)
                    put("people", JSONArray())
                    put("decisions", JSONArray())
                })
                put("people_updates", JSONArray())
            }
            sendJson(ex, 200, resp.toString())
        }

        server.createContext("/sync/plan") { ex ->
            val req = JSONObject(readBody(ex).toString(Charsets.UTF_8))
            val items = req.getJSONArray("media_items")
            val planItems = JSONArray()
            for (i in 0 until items.length()) {
                val it = items.getJSONObject(i)
                val fh = it.getString("file_hash")
                val isCached = fh == cachedImgHash
                planItems.put(
                    JSONObject().apply {
                        put("file_hash", fh)
                        put("needs_upload", !isCached)
                        put("cached_stages", if (isCached) JSONArray(listOf("faces", "captions", "ocr", "embedding")) else JSONArray())
                        put("missing_stages", if (isCached) JSONArray() else JSONArray(listOf("faces", "captions", "ocr", "embedding")))
                    }
                )
            }
            sendJson(ex, 200, JSONObject().put("library_id", "lib_1").put("items", planItems).toString())
        }

        server.createContext("/sync/upload-drafts") { ex ->
            val fileHash = ex.requestHeaders.getFirst("X-File-Hash") ?: ""
            val bytes = readBody(ex)
            uploadedHashes.add(fileHash)
            sendJson(ex, 200, JSONObject().put("ok", true).put("received_bytes", bytes.size).toString())
        }

        server.createContext("/sync/trigger-upgrade") { ex ->
            val req = JSONObject(readBody(ex).toString(Charsets.UTF_8))
            val batchId = req.getString("batch_id")
            val mediaItems = req.optJSONArray("media_items") ?: JSONArray()
            val list = batchItemsByBatchId.computeIfAbsent(batchId) { CopyOnWriteArrayList() }
            for (i in 0 until mediaItems.length()) {
                val m = mediaItems.getJSONObject(i)
                list.add(m.getString("file_hash") to m.optString("media_type", "image"))
            }
            sendJson(ex, 200, JSONObject().put("ok", true).put("state", "queued").put("queue_depth", 1).toString())
        }

        server.createContext("/sync/status") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val batchId = q["batch_id"] ?: ""
            val polls = statusPollCounts.computeIfAbsent(batchId) { AtomicInteger(0) }.incrementAndGet()
            val itemCount = batchItemsByBatchId[batchId]?.size ?: 1
            val resp = if (polls == 1) {
                JSONObject().apply {
                    put("batch_id", batchId)
                    put("state", "processing")
                    put("progress", 0.5)
                    put("current_stage", "embedding")
                    put("completed_items", 0)
                    put("total_items", itemCount)
                    put("stage_progress", JSONObject().apply {
                        put("faces", 1.0)
                        put("captions", 1.0)
                        put("ocr", 1.0)
                        put("speech", 1.0)
                        put("embedding", 0.5)
                    })
                }
            } else {
                JSONObject().apply {
                    put("batch_id", batchId)
                    put("state", "ready")
                    put("progress", 1.0)
                    put("current_stage", "done")
                    put("completed_items", itemCount)
                    put("total_items", itemCount)
                    put("stage_progress", JSONObject().apply {
                        put("faces", 1.0)
                        put("captions", 1.0)
                        put("ocr", 1.0)
                        put("speech", 1.0)
                        put("embedding", 1.0)
                    })
                }
            }
            sendJson(ex, 200, resp.toString())
        }

        server.createContext("/sync/pull-delta") { ex ->
            val q = parseQuery(ex.requestURI.rawQuery)
            val batchId = q["batch_id"] ?: ""
            val batchEntries = batchItemsByBatchId[batchId].orEmpty()
            val itemsArr = JSONArray()
            val imgVecJson = JSONArray().apply { imgVec768.forEach { put(it.toDouble()) } }
            val momentVecJson = JSONArray().apply { momentVec768.forEach { put(it.toDouble()) } }
            for ((fh, mtype) in batchEntries) {
                val vectorsArr = JSONArray().apply {
                    put(JSONObject().apply {
                        put("kind", "visual")
                        put("start_sec", JSONObject.NULL)
                        put("end_sec", JSONObject.NULL)
                        put("vector", imgVecJson)
                    })
                    if (mtype == "video") {
                        put(JSONObject().apply {
                            put("kind", "speech")
                            put("start_sec", 4.0)
                            put("end_sec", 8.5)
                            put("vector", momentVecJson)
                        })
                    }
                }
                val stageResults = JSONObject().apply {
                    put("captions", JSONObject().apply {
                        put("model", "qwen3.5:0.8b")
                        put("captions", JSONArray().put(
                            JSONObject().apply {
                                put("text", if (mtype == "video") "Birthday party singing" else "Sunset beach portrait $fh")
                                put("start_sec", 0.0)
                                put("end_sec", if (mtype == "video") 10.0 else 0.0)
                            }
                        ))
                    })
                    put("ocr", JSONObject().apply {
                        put("model", "PP-OCRv5")
                        put("ocr", if (fh == freshImgHash) {
                            JSONArray().put(JSONObject().put("text", "WELCOME BOARD").put("language", "en"))
                        } else JSONArray())
                    })
                    if (mtype == "video") {
                        put("speech", JSONObject().apply {
                            put("model", "large-v3-turbo")
                            put("transcript_status", "ready")
                            put("utterances", JSONArray().put(
                                JSONObject().apply {
                                    put("start_sec", 4.0)
                                    put("end_sec", 8.5)
                                    put("transcript", "Happy birthday everyone")
                                }
                            ))
                        })
                    }
                    put("embedding", JSONObject().apply {
                        put("model", EmbeddingGemmaEngine.MODEL_ID)
                        put("revision", EmbeddingGemmaEngine.HUB_REVISION)
                        put("dimensions", 768)
                        put("vectors", vectorsArr)
                    })
                    if (fh == freshImgHash) {
                        val faceObs = JSONArray()
                        for (k in 0 until 4) {
                            faceObs.put(
                                JSONObject().apply {
                                    put("observation_id", "obs_fresh_$k")
                                    put("pc_person_id", "pc_group_${k % 2}")
                                    put("person_uuid", if (k == 0) "uuid-alice" else JSONObject.NULL)
                                    put("bbox_norm", JSONArray(listOf(0.05 + k * 0.2, 0.1, 0.2 + k * 0.2, 0.45)))
                                    put("timestamp_sec", JSONObject.NULL)
                                    put("quality_score", 0.8 + k * 0.03)
                                    put("confidence", 0.92)
                                    put("identity_basis", if (k == 0) "phone_confirmed" else "auto_cluster")
                                }
                            )
                        }
                        put("faces", JSONObject().apply {
                            put("model", "insightface-antelopev2-v1")
                            put("observations", faceObs)
                        })
                    } else if (mtype == "video") {
                        put("faces", JSONObject().apply {
                            put("model", "insightface-antelopev2-v1")
                            put("observations", JSONArray().put(
                                JSONObject().apply {
                                    put("observation_id", "obs_vid_1")
                                    put("pc_person_id", "pc_group_0")
                                    put("person_uuid", "uuid-alice")
                                    put("bbox_norm", JSONArray(listOf(0.2, 0.2, 0.5, 0.6)))
                                    put("timestamp_sec", 5.2)
                                    put("quality_score", 0.88)
                                    put("identity_basis", "phone_confirmed")
                                }
                            ))
                        })
                    }
                }
                itemsArr.put(
                    JSONObject().apply {
                        put("file_hash", fh)
                        put("media_type", mtype)
                        put("all_required_stages_ok", true)
                        put("ai_upgraded", true)
                        put("stages", JSONObject().apply {
                            put("prepare", "done")
                            put("faces", "done")
                            put("captions", "done")
                            put("ocr", "done")
                            put("speech", "done")
                            put("embedding", "done")
                        })
                        put("stage_results", stageResults)
                        if (mtype == "video") {
                            put("appearance_intervals", JSONArray().put(
                                JSONObject().apply {
                                    put("pc_person_id", "pc_group_0")
                                    put("person_uuid", "uuid-alice")
                                    put("start_sec", 5.0)
                                    put("end_sec", 9.0)
                                }
                            ))
                        }
                    }
                )
            }
            val deltaJson = JSONObject().apply {
                put("schema", "pc-stages-v1")
                put("batch_id", batchId)
                put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
                put("embedding_hub_revision", EmbeddingGemmaEngine.HUB_REVISION)
                put("items", itemsArr)
                put("people_updates", JSONArray().put(
                    JSONObject().apply {
                        put("pc_person_id", "pc_group_1")
                        put("person_uuid", JSONObject.NULL)
                        put("observation_count", 2)
                        put("sample_observations", JSONArray().put(
                            JSONObject().put("file_hash", freshImgHash).put("bbox_norm", JSONArray(listOf(0.25, 0.1, 0.4, 0.45)))
                        ))
                    }
                ))
            }.toString()
            sendJson(ex, 200, deltaJson, mapOf("X-Delta-Sha256" to sha256Hex(deltaJson.toByteArray(Charsets.UTF_8))))
        }

        server.createContext("/sync/ack") { ex ->
            val req = JSONObject(readBody(ex).toString(Charsets.UTF_8))
            ackedBatches.add(req.getString("batch_id"))
            sendJson(ex, 200, JSONObject().put("ok", true).put("acked", true).toString())
        }

        server.start()
        val port = server.address.port

        val pc = PairedPcEntity(
            pcId = "pc_v3",
            pcName = "Test Home PC",
            hostHint = "127.0.0.1",
            port = port,
            tlsSha256 = "a".repeat(64),
            sessionToken = "secret-token",
            videoUploadMode = "original"
        )
        repository.savePairedPc(pc)

        val syncClient = PcSyncClient(
            context = context,
            repository = repository,
            httpClientFactory = { OkHttpClient() },
            baseUrlFactory = { h, p -> "http://$h:$p" }
        )

        val progressEvents = CopyOnWriteArrayList<SyncProgressUpdate>()
        val outcome = syncClient.syncWithPairedPc(
            deviceId = "dev_test_1",
            pc = pc,
            onProgress = { progressEvents.add(it) }
        )

        assertTrue("Expected SyncRunOutcome.Success, got $outcome", outcome is SyncRunOutcome.Success)
        assertTrue("Expected protocol_version=3 handshake", handshakeProtocols.all { it == 3 })

        // Verify persisted PC capabilities & identity version
        val updatedPc = repository.dao.getPairedPc("pc_v3")!!
        assertEquals(3, updatedPc.protocolVersion)
        assertEquals(768, updatedPc.embeddingDimensions)
        assertEquals(7, updatedPc.lastSyncedIdentityVersion)

        // Verify startup identity-state 409 restart backfilled observation_id on cachedImgId's face
        val backfilledFace = repository.dao.getFaceById(existingFaceId)!!
        assertEquals("obs_cached_001", backfilledFace.observationId)

        // Verify identity-decisions payload format (merged_into_uuid + unassign->reject + image timestamp_sec=null)
        assertTrue("Expected identity-decisions POST", capturedDecisionPayloads.isNotEmpty())
        val allSentPeople = mutableListOf<JSONObject>()
        val allSentDecisions = mutableListOf<JSONObject>()
        for (payload in capturedDecisionPayloads) {
            val pa = payload.optJSONArray("people_edits") ?: JSONArray()
            for (i in 0 until pa.length()) allSentPeople.add(pa.getJSONObject(i))
            val da = payload.optJSONArray("decisions") ?: JSONArray()
            for (i in 0 until da.length()) allSentDecisions.add(da.getJSONObject(i))
        }
        val mergedPersonJson = allSentPeople.firstOrNull { it.optString("person_uuid") == "uuid-alice-dup" }
        assertNotNull("Soft-merged person must be sent with merged_into_uuid", mergedPersonJson)
        assertEquals("uuid-alice", mergedPersonJson!!.optString("merged_into_uuid"))

        val rejectDecision = allSentDecisions.firstOrNull { it.optString("action") == "reject" }
        assertNotNull("Unassigned face correction must map to action=reject", rejectDecision)
        assertEquals("uuid-alice", rejectDecision!!.optString("person_uuid"))
        assertEquals("obs_cached_001", rejectDecision.optString("observation_id"))

        // Also verify location-based image decisions send timestamp_sec = null (PC _decision_matches parity)
        val locationImageDecisions = allSentDecisions.filter { it.has("file_hash") && it.optString("file_hash") != freshVidHash }
        for (loc in locationImageDecisions) {
            assertTrue(
                "Image location decision must send timestamp_sec = null for PC _decision_matches parity",
                loc.isNull("timestamp_sec")
            )
        }

        // Verify cached_only item was NEVER uploaded via /sync/buffer/start
        assertFalse("cached_only photo must NOT be uploaded", cachedImgHash in uploadedHashes)
        assertTrue("fresh photo must be uploaded", freshImgHash in uploadedHashes)
        assertTrue("fresh video must be uploaded", freshVidHash in uploadedHashes)

        // Verify homogeneous batching (no upload batch mixes image and video!)
        for ((_, entries) in batchItemsByBatchId) {
            val types = entries.map { it.second }.toSet()
            assertTrue("Upload batch mixed images and videos: $types", types.size <= 1)
        }
        assertTrue("Expected at least 3 acked batches (cached, photo, video)", ackedBatches.size >= 3)

        // Verify pc-stages-v1 delta commits across all 3 items
        val freshImgAfter = repository.dao.getMediaItemById(freshImgId)!!
        assertEquals("ready", freshImgAfter.pcAnalysisState)
        assertEquals("WELCOME BOARD", freshImgAfter.ocrText)
        assertTrue(freshImgAfter.sceneDescription.contains("Sunset beach portrait"))

        // All 4 faces on freshImgId committed with immutable observation_id!
        val freshFaces = repository.dao.getFacesForMedia(freshImgId)
        assertEquals(4, freshFaces.size)
        assertEquals(setOf("obs_fresh_0", "obs_fresh_1", "obs_fresh_2", "obs_fresh_3"), freshFaces.mapNotNull { it.observationId }.toSet())

        // Video speech + appearance_intervals committed
        val vidMoments = repository.dao.getMomentsForMedia(freshVidId)
        assertTrue(vidMoments.any { it.momentType == "speech_utterance" && it.transcript == "Happy birthday everyone" })
        assertTrue(vidMoments.any { it.momentType == "person_appearance" && it.actorPersonUuid == "uuid-alice" && it.startSec == 5.0 })

        // 768D item & video-moment embeddings committed and normalized to MODEL_REVISION
        val freshImgEmbs = repository.dao.getEmbeddingsForMediaIdsCompatible(
            listOf(freshImgId),
            EmbeddingGemmaEngine.MODEL_ID,
            EmbeddingGemmaEngine.COMPATIBLE_REVISIONS
        )
        assertEquals(1, freshImgEmbs.size)
        assertEquals(768, freshImgEmbs.first().dims)
        assertEquals(EmbeddingGemmaEngine.MODEL_REVISION, freshImgEmbs.first().modelRevision)

        val vidEmbs = repository.dao.getEmbeddingsForMediaIdsCompatible(
            listOf(freshVidId),
            EmbeddingGemmaEngine.MODEL_ID,
            EmbeddingGemmaEngine.COMPATIBLE_REVISIONS
        )
        assertEquals("Expected item + moment 768D embeddings on video", 2, vidEmbs.size)

        // Live stage_progress updates reached the UI observer
        assertTrue(
            "Expected live embedding stage progress update",
            progressEvents.any { it.currentStage == "embedding" && it.stageProgress.embeddingsFraction >= 0.49f }
        )
    }

    @Test
    fun protocolV3_libraryScopedRevoke_withoutBatchId() = runBlocking {
        val capturedRevokes = CopyOnWriteArrayList<JSONObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        activeServer = server
        server.createContext("/sync/revoke-items") { ex ->
            capturedRevokes.add(JSONObject(readBody(ex).toString(Charsets.UTF_8)))
            sendJson(ex, 200, JSONObject().put("revoked_items", 2).toString())
        }
        server.start()

        val pc = PairedPcEntity(
            pcId = "pc_rev",
            pcName = "Revoke PC",
            hostHint = "127.0.0.1",
            port = server.address.port,
            tlsSha256 = "b".repeat(64),
            sessionToken = "tok"
        )
        val syncClient = PcSyncClient(
            context = context,
            repository = repository,
            httpClientFactory = { OkHttpClient() },
            baseUrlFactory = { h, p -> "http://$h:$p" }
        )

        assertTrue(syncClient.revokeExcludedItemsOnPc(pc, listOf("h1", "h2"), "external_primary", "b_priv"))
        assertTrue(syncClient.revokeDeletedItemsOnPc(pc, listOf("h3")))
        assertEquals(2, capturedRevokes.size)
        assertFalse("Library-scoped exclude revoke must not send fake batch_id", capturedRevokes[0].has("batch_id"))
        assertFalse("Library-scoped delete revoke must not send fake batch_id", capturedRevokes[1].has("batch_id"))
        assertEquals("album_excluded", capturedRevokes[0].getString("reason"))
        assertEquals("deleted_on_phone", capturedRevokes[1].getString("reason"))
    }

    @Test
    fun packed768DSearchCache_exactParity_compatibleRevisions_andAutoInvalidation() = runBlocking {
        val now = repository.nowUtcIso()
        val dim = EmbeddingGemmaEngine.FULL_DIMS
        assertEquals(768, dim)

        // Verify zero-allocation byte cosine similarity matches FloatArray cosine similarity identically
        val qVec = FloatArray(dim) { idx -> if (idx % 7 == 0) 0.5f else if (idx % 11 == 0) -0.25f else 0.01f }
        val dVec = FloatArray(dim) { idx -> if (idx % 7 == 0) 0.4f else if (idx % 5 == 0) 0.2f else -0.02f }
        val expectedSim = EmbeddingGemmaEngine.cosineSimilarityMrl(qVec, dVec)
        val zeroAllocSim = EmbeddingGemmaEngine.cosineSimilarityLittleEndianBytes(
            qVec,
            EmbeddingGemmaEngine.floatArrayToBytes(dVec)
        )
        assertTrue("Zero-alloc byte cosine diff too high: ${abs(expectedSim - zeroAllocSim)}", abs(expectedSim - zeroAllocSim) < 1e-5f)

        // Seed 600 items with 768D vectors (mix of MODEL_REVISION and HUB_REVISION)
        val targetVec = FloatArray(dim) { if (it == 13) 1f else 0f }
        val noiseVec = FloatArray(dim) { if (it == 200) 1f else 0f }
        val targetBlob = EmbeddingGemmaEngine.floatArrayToBytes(targetVec)
        val noiseBlob = EmbeddingGemmaEngine.floatArrayToBytes(noiseVec)

        var targetMediaId = -1L
        for (i in 1..600) {
            val hash = "vec768_$i"
            val mid = repository.dao.insertMediaItem(
                MediaItemEntity(
                    fileHash = hash,
                    mediaType = "image",
                    capturedAtUtc = "2024-09-01T10:00:00Z",
                    captureDateOnly = "2024-09-01",
                    sceneDescription = "",
                    pcAnalysisState = "ready",
                    updatedAt = now
                )
            )
            repository.dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/$hash",
                    mediaId = mid,
                    displayName = "$hash.jpg",
                    album = "Camera",
                    volumeName = "external_primary",
                    bucketId = "bucket_cam",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            val isTarget = i == 421
            if (isTarget) targetMediaId = mid
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = mid,
                    modality = "image",
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = if (isTarget) EmbeddingGemmaEngine.HUB_REVISION else EmbeddingGemmaEngine.MODEL_REVISION,
                    dims = dim,
                    vectorBlob = if (isTarget) targetBlob else noiseBlob,
                    updatedAt = now
                )
            )
        }

        val ranker = HybridRanker(
            repository = repository,
            embeddingEngine = null,
            queryVectorProvider = { targetVec }
        )

        val resp1 = ranker.search("aurora")
        assertTrue(resp1.usedVectorRanking)
        assertEquals(600, ranker.cachedVectorCount())
        assertEquals(1, resp1.exactResults.size)
        assertEquals(targetMediaId, resp1.exactResults.first().timelineItem.item?.id)

        // Add one more 768D vector matching targetVec -> packed cache MUST auto-invalidate via fingerprint!
        val addedId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "vec768_new",
                mediaType = "image",
                capturedAtUtc = "2024-09-02T10:00:00Z",
                captureDateOnly = "2024-09-02",
                sceneDescription = "",
                pcAnalysisState = "ready",
                updatedAt = "2024-09-02T10:00:00Z"
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/vec768_new",
                mediaId = addedId,
                displayName = "vec768_new.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = addedId,
                modality = "image",
                modelId = EmbeddingGemmaEngine.MODEL_ID,
                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                dims = dim,
                vectorBlob = targetBlob,
                updatedAt = "2024-09-02T10:00:00Z"
            )
        )
        repository.bumpLibraryRevision()

        val resp2 = ranker.search("aurora")
        assertEquals(601, ranker.cachedVectorCount())
        assertEquals(2, resp2.exactResults.size)
        assertTrue(resp2.exactResults.any { it.timelineItem.item?.id == addedId })
    }

    @Test
    fun testEmbeddingModelDownloadResolutionAndRedirectSecurity() {
        assertTrue(EmbeddingGemmaEngine.isOfficialGoogleModelUrl(EmbeddingGemmaEngine.DEFAULT_OFFICIAL_GOOGLE_URL))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://evil.example.com/embeddinggemma-2-text-270m.litertlm"))

        // Allowed official Hugging Face XetHub / regional CDN redirect hosts
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://cas-bridge.xethub.hf.co/xet-bridge-us/abc"))
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://transfer.xethub.hf.co/file"))
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://us.aws.cdn.hf.co/blob"))
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://cdn-lfs-us-1.huggingface.co/repos/abc"))
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://d12345.cloudfront.net/file.litertlm"))
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://storage.googleapis.com/litert-models/file.litertlm"))

        // Blocked redirects: HTTP, suffix-spoofing, local IPs, untrusted domains
        assertFalse(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("http://cas-bridge.xethub.hf.co/file"))
        assertFalse(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://hf.co.evil.com/file"))
        assertFalse(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://127.0.0.1/file"))
        assertFalse(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://evil.example.com/file.litertlm"))

        // Hugging Face Hub tree JSON artifact discovery (skips Qualcomm NPU-only file in favor of generic int4/base .litertlm)
        val sha = "a".repeat(64)
        val treeJson = """
            [
              {"type":"file","path":"README.md","size":1200},
              {"type":"file","path":"embeddinggemma-2-text-270m-qualcomm-qnn.litertlm","size":150000000,"lfs":{"oid":"${"b".repeat(64)}","size":150000000}},
              {"type":"file","path":"embeddinggemma-2-text-270m-int4.litertlm","size":173000000,"lfs":{"oid":"$sha","size":173000000}}
            ]
        """.trimIndent()
        val chosen = EmbeddingGemmaEngine.selectBestLiteRtLmArtifact(treeJson)
        assertNotNull(chosen)
        assertEquals("embeddinggemma-2-text-270m-int4.litertlm", chosen!!.path)
        assertEquals(173000000L, chosen.sizeBytes)
        assertEquals(sha, chosen.lfsSha256)

        // X-Linked-Etag SHA-256 header extraction
        assertEquals(sha, EmbeddingGemmaEngine.extractLinkedSha256Header("\"$sha\""))
        assertEquals(sha, EmbeddingGemmaEngine.extractLinkedSha256Header("W/\"$sha\""))
        assertNull(EmbeddingGemmaEngine.extractLinkedSha256Header("\"not-a-sha256\""))
    }

    @Test
    fun testReassignReferenceFaceSupersedesDecisionIdAndReconcilesCleanly() = runBlocking {
        val now = "2025-05-01T12:00:00Z"
        val hash = "f".repeat(64)
        val mediaId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = "image",
                capturedAtUtc = now,
                captureDateOnly = "2025-05-01",
                pcAnalysisState = "ready",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$hash",
                mediaId = mediaId,
                displayName = "portrait.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        val aliceId = repository.dao.insertPerson(
            PersonEntity(personUuid = "alice-uuid", editRevision = 1, displayName = "Alice", updatedAt = now)
        )
        val bobId = repository.dao.insertPerson(
            PersonEntity(personUuid = "bob-uuid", editRevision = 1, displayName = "Bob", updatedAt = now)
        )
        val faceUuid = "face-ref-001"
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = faceUuid,
                mediaId = mediaId,
                personId = aliceId,
                pcId = "pc-1",
                pcPersonId = "pcperson_1",
                observationId = "obs_1",
                bboxNormJson = "[0.1,0.1,0.4,0.5]",
                reviewState = "confirmed",
                decisionId = null,
                decisionRevision = 1
            )
        )

        // Reassigning a previously synced reference face must reuse "ref_<faceUuid>" at revision > 1
        repository.reassignFace(faceId, bobId)
        val updatedFace = repository.dao.getFaceById(faceId)!!
        assertEquals("ref_$faceUuid", updatedFace.decisionId)
        assertTrue(updatedFace.decisionRevision >= 2)
        val corr = repository.dao.getFaceCorrectionByUuid("ref_$faceUuid")!!
        assertEquals("reassign", corr.action)
        assertEquals("bob-uuid", corr.personUuid)
        assertEquals(updatedFace.decisionRevision, corr.editRevision)

        // Build v3 identity-decisions payload -> must contain ONLY ONE decision for this face (no duplicate ref + random UUID)
        val refs = repository.dao.getAuthorizedFacesForBootstrap().groupBy { it.personUuid }
        val reqs = PcSyncV3Protocol.buildIdentityDecisionRequests(
            peopleToSync = repository.dao.getAllPeople(),
            corrections = listOf(corr),
            referenceFacesByPersonUuid = refs,
            mediaTypeByHash = mapOf(hash to "image"),
            pcObservationsByHashAndBox = emptyMap()
        )
        val decisions = reqs.flatMap { r ->
            val arr = r.optJSONArray("decisions") ?: JSONArray()
            (0 until arr.length()).map { arr.getJSONObject(it) }
        }
        assertEquals(1, decisions.size)
        assertEquals("ref_$faceUuid", decisions[0].getString("decision_id"))
        assertEquals("bob-uuid", decisions[0].getString("person_uuid"))
        assertTrue(decisions[0].getInt("edit_revision") >= 2)

        // Reset face to unlocked/Alice and verify reconcileFaceCorrectionsInTx applies "reassign" -> Bob
        repository.dao.updateFace(updatedFace.copy(personId = aliceId, manualLock = false, reviewState = "pc_auto"))
        repository.reconcileFaceCorrectionsInTx(hash, now)
        val reconciled = repository.dao.getFaceById(faceId)!!
        assertEquals(bobId, reconciled.personId)
        assertTrue(reconciled.manualLock)
        assertEquals("confirmed", reconciled.reviewState)
    }

    @Test
    fun testDeltaCommitterHonorsPhoneConfirmedPerFaceOverClusterLinkAndMergeRedirectsVideoMoments() = runBlocking {
        val now = "2025-05-02T12:00:00Z"
        val hash = "e".repeat(64)
        val mediaId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = "video",
                capturedAtUtc = now,
                captureDateOnly = "2025-05-02",
                pcAnalysisState = "pending_pc",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$hash",
                mediaId = mediaId,
                displayName = "clip.mp4",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        val aliceId = repository.dao.insertPerson(
            PersonEntity(personUuid = "alice-uuid", editRevision = 1, displayName = "Alice", updatedAt = now)
        )
        val bobId = repository.dao.insertPerson(
            PersonEntity(personUuid = "bob-uuid", editRevision = 1, displayName = "Bob", updatedAt = now)
        )
        // Cluster pcperson_shared is locally linked to Alice
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity(
                pcId = "pc-1",
                pcPersonId = "pcperson_shared",
                personUuid = "alice-uuid",
                linkState = "confirmed",
                linkRevision = 1,
                observationCount = 2,
                updatedAt = now
            )
        )

        val deltaJson = JSONObject().apply {
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", hash)
                    put("faces", JSONArray().apply {
                        put(JSONObject().apply {
                            put("observation_id", "obs_bob_override")
                            put("pc_person_id", "pcperson_shared")
                            put("person_uuid", "bob-uuid")
                            put("identity_basis", "phone_confirmed")
                            put("bbox_norm", JSONArray(listOf(0.2, 0.2, 0.5, 0.6)))
                            put("timestamp_sec", 4.0)
                            put("quality", 0.92)
                        })
                    })
                    put("appearance_intervals", JSONArray().apply {
                        put(JSONObject().apply {
                            put("pc_person_id", "pcperson_shared")
                            put("person_uuid", "alice-uuid")
                            put("start_sec", 1.0)
                            put("end_sec", 3.0)
                        })
                    })
                })
            })
        }
        val committer = PcDeltaCommitter(repository)
        committer.commitDeltaAtomically(
            batchId = "batch-override",
            deviceId = "dev-1",
            pcId = "pc-1",
            deltaDigest = "digest-1",
            deltaJson = deltaJson
        )

        // The phone_confirmed face must resolve to Bob, NOT be overwritten by cluster link Alice
        val committedFaces = repository.dao.getFacesForMedia(mediaId)
        assertEquals(1, committedFaces.size)
        assertEquals(bobId, committedFaces[0].personId)

        // Merging Alice into Bob must redirect Alice's video_moments to Bob, and Undo must restore them to Alice
        val mergeRes = repository.mergePeople(targetPersonId = bobId, sourcePersonIds = listOf(aliceId))
        val momentsAfterMerge = repository.dao.getMomentsForMedia(mediaId).filter { it.momentType == "person_appearance" }
        assertTrue(momentsAfterMerge.isNotEmpty())
        assertTrue(momentsAfterMerge.all { it.actorPersonUuid == "bob-uuid" })

        assertTrue(repository.undoEdit(mergeRes.editUuid))
        val momentsAfterUndo = repository.dao.getMomentsForMedia(mediaId).filter { it.momentType == "person_appearance" }
        assertTrue(momentsAfterUndo.all { it.actorPersonUuid == "alice-uuid" })
    }
}
