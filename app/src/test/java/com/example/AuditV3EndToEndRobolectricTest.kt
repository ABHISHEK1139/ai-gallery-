package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.SyncUploadEntity
import com.example.data.db.VideoSegmentEntity
import com.example.sync.PcSyncClient
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AuditV3EndToEndRobolectricTest {

    private lateinit var ctx: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repo: GalleryRepository
    private lateinit var syncClient: PcSyncClient

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(ctx, inMemory = true)
        repo = GalleryRepository(db)
        syncClient = PcSyncClient(ctx, repo)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun realRoomUpgradeFromPopulatedV3WithForeignKeysEnabledPreservesHandwrittenCaptionsAndUploads() = runTest {
        val dbName = "real_v3_upgrade_${System.nanoTime()}.db"
        val dbFile = ctx.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        if (dbFile.exists()) dbFile.delete()

        try {
            // 1. Create a genuine populated v3 Room database on disk by copying current schema
            //    and rewinding v4/v5 tables to their exact v3 DDL, with user_version = 3 and FK ON.
            val seedDb = Room.databaseBuilder(ctx, GalleryDatabase::class.java, dbName)
                .allowMainThreadQueries()
                .build()
            val v5Open = seedDb.openHelper.writableDatabase
            v5Open.close()
            seedDb.close()

            val raw = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
            raw.execSQL("PRAGMA foreign_keys = OFF;")
            raw.execSQL("DROP TABLE IF EXISTS `pending_manual_captions`")
            raw.execSQL("DROP TABLE IF EXISTS `sync_uploads`")
            raw.execSQL("DROP TABLE IF EXISTS `sync_batches`")
            raw.execSQL(
                """
                CREATE TABLE `sync_batches` (
                    `device_id` TEXT NOT NULL,
                    `batch_id` TEXT NOT NULL,
                    `created_at` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `delta_sha256` TEXT,
                    `total_items` INTEGER NOT NULL,
                    `transferred_items` INTEGER NOT NULL,
                    `processed_items` INTEGER NOT NULL,
                    PRIMARY KEY(`device_id`, `batch_id`)
                )
                """.trimIndent()
            )
            raw.execSQL(
                """
                CREATE TABLE `sync_uploads` (
                    `device_id` TEXT NOT NULL,
                    `batch_id` TEXT NOT NULL,
                    `original_sha256` TEXT NOT NULL,
                    `payload_sha256` TEXT NOT NULL,
                    `payload_bytes` INTEGER NOT NULL,
                    `durable_offset` INTEGER NOT NULL,
                    PRIMARY KEY(`device_id`, `batch_id`, `original_sha256`),
                    FOREIGN KEY(`device_id`, `batch_id`) REFERENCES `sync_batches`(`device_id`, `batch_id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            raw.execSQL("DROP TABLE IF EXISTS `media_embeddings`")
            raw.execSQL(
                """
                CREATE TABLE `media_embeddings` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `media_id` INTEGER NOT NULL,
                    `segment_id` INTEGER,
                    `segment_key` INTEGER NOT NULL DEFAULT -1,
                    `modality` TEXT NOT NULL,
                    `model_id` TEXT NOT NULL,
                    `dims` INTEGER NOT NULL,
                    `vector_blob` BLOB NOT NULL,
                    `updated_at` TEXT NOT NULL,
                    FOREIGN KEY(`media_id`) REFERENCES `media_items`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                    FOREIGN KEY(`segment_id`) REFERENCES `video_segments`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            raw.execSQL("CREATE INDEX `index_media_embeddings_media_id` ON `media_embeddings` (`media_id`)")
            raw.execSQL("CREATE INDEX `index_media_embeddings_segment_id` ON `media_embeddings` (`segment_id`)")
            raw.execSQL("CREATE UNIQUE INDEX `index_media_embeddings_media_id_modality_segment_key` ON `media_embeddings` (`media_id`, `modality`, `segment_key`)")

            raw.execSQL("DROP TABLE IF EXISTS `faces`")
            raw.execSQL("DROP TABLE IF EXISTS `video_segments`")
            raw.execSQL(
                """
                CREATE TABLE `video_segments` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `media_id` INTEGER NOT NULL,
                    `segment_type` TEXT NOT NULL,
                    `start_sec` REAL NOT NULL,
                    `end_sec` REAL NOT NULL,
                    `transcript` TEXT,
                    `caption` TEXT,
                    `visual_labels` TEXT,
                    FOREIGN KEY(`media_id`) REFERENCES `media_items`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            raw.execSQL("CREATE INDEX `index_video_segments_media_id` ON `video_segments` (`media_id`)")
            raw.execSQL("CREATE INDEX `index_video_segments_segment_type` ON `video_segments` (`segment_type`)")
            raw.execSQL(
                """
                CREATE TABLE `faces` (
                    `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    `face_uuid` TEXT NOT NULL,
                    `media_id` INTEGER NOT NULL,
                    `person_id` INTEGER,
                    `segment_id` INTEGER,
                    `cluster_id` INTEGER,
                    `bbox_norm_json` TEXT NOT NULL,
                    `confidence` REAL NOT NULL,
                    `quality_score` REAL NOT NULL,
                    `manual_lock` INTEGER NOT NULL,
                    `face_descriptor_json` TEXT,
                    FOREIGN KEY(`media_id`) REFERENCES `media_items`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE,
                    FOREIGN KEY(`person_id`) REFERENCES `people`(`id`) ON UPDATE NO ACTION ON DELETE SET NULL,
                    FOREIGN KEY(`segment_id`) REFERENCES `video_segments`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                )
                """.trimIndent()
            )
            raw.execSQL("CREATE UNIQUE INDEX `index_faces_face_uuid` ON `faces` (`face_uuid`)")
            raw.execSQL("CREATE INDEX `index_faces_media_id` ON `faces` (`media_id`)")
            raw.execSQL("CREATE INDEX `index_faces_person_id` ON `faces` (`person_id`)")
            raw.execSQL("CREATE INDEX `index_faces_segment_id` ON `faces` (`segment_id`)")

            raw.execSQL("DROP TABLE IF EXISTS `face_corrections`")
            raw.execSQL(
                """
                CREATE TABLE `face_corrections` (
                    `correction_uuid` TEXT PRIMARY KEY NOT NULL,
                    `file_hash` TEXT NOT NULL,
                    `segment_time_sec` REAL NOT NULL,
                    `bbox_norm_json` TEXT NOT NULL,
                    `person_uuid` TEXT,
                    `action` TEXT NOT NULL,
                    `status` TEXT NOT NULL,
                    `updated_at` TEXT NOT NULL
                )
                """.trimIndent()
            )
            raw.execSQL("CREATE INDEX `index_face_corrections_file_hash` ON `face_corrections` (`file_hash`)")
            raw.execSQL("CREATE INDEX `index_face_corrections_person_uuid` ON `face_corrections` (`person_uuid`)")

            // Populate realistic v3 family video + handwritten subtitle + active sync batch/upload!
            raw.execSQL("PRAGMA foreign_keys = ON;")
            raw.execSQL(
                """
                INSERT INTO `media_items` (`id`, `file_hash`, `capture_time_source`, `media_type`, `width`, `height`, `duration_sec`, `solar_phase`, `is_screenshot`, `visual_labels`, `ocr_text`, `mood_tags`, `transcript_status`, `index_tier`, `updated_at`)
                VALUES (10, 'hash_family_vid_v3', 'exif', 'video', 1920, 1080, 45.0, 'day', 0, '', '', '', 'ready', 'mobile_draft', '2026-01-01T10:00:00Z')
                """.trimIndent()
            )
            raw.execSQL(
                """
                INSERT INTO `media_copies` (`mobile_uri`, `media_id`, `source_kind`, `volume_name`, `bucket_id`, `size_bytes`, `modified_epoch`, `generation_modified`, `album`, `display_name`, `accessible`, `copy_removal_state`)
                VALUES ('content://family/v3_vid.mp4', 10, 'picker_grant', 'external_primary', 'fam_b', 10240, 1700000000, 0, 'Family', 'v3_vid.mp4', 1, 'active')
                """.trimIndent()
            )
            raw.execSQL(
                """
                INSERT INTO `video_segments` (`media_id`, `segment_type`, `start_sec`, `end_sec`, `transcript`)
                VALUES (10, 'utterance', 4.0, 9.0, 'Grandma blessing Rohan on his birthday')
                """.trimIndent()
            )
            raw.execSQL(
                """
                INSERT INTO `sync_batches` (`device_id`, `batch_id`, `created_at`, `status`, `delta_sha256`, `total_items`, `transferred_items`, `processed_items`)
                VALUES ('dev1', 'v3_batch_1', '2026-01-01T10:00:00Z', 'receiving', NULL, 1, 0, 0)
                """.trimIndent()
            )
            raw.execSQL(
                """
                INSERT INTO `sync_uploads` (`device_id`, `batch_id`, `original_sha256`, `payload_sha256`, `payload_bytes`, `durable_offset`)
                VALUES ('dev1', 'v3_batch_1', 'hash_family_vid_v3', 'hash_family_vid_v3', 10240, 4096)
                """.trimIndent()
            )
            raw.execSQL("PRAGMA user_version = 3;")
            raw.close()

            // 2. Upgrade through ACTUAL production GalleryDatabase Room builder (with PRAGMA foreign_keys = ON + FTS)!
            val upgradedDb = GalleryDatabase.createAtPath(ctx, dbName)

            try {
                val upgradedRepo = GalleryRepository(upgradedDb)
                val upgradedSync = PcSyncClient(ctx, upgradedRepo)

                // Verify sync_uploads survived FK-safe swap with input_kind = 'original'
                val migratedUpload = upgradedDb.galleryDao().getSyncUpload("dev1", "", "v3_batch_1", "hash_family_vid_v3")
                assertNotNull("Populated v3 sync_upload must survive FK-safe v3->v5 upgrade!", migratedUpload)
                assertEquals("original", migratedUpload!!.inputKind)
                assertEquals(4096L, migratedUpload.durableOffset)

                // Verify legacy handwritten caption was tagged 'legacy_unknown' (NOT 'machine')
                val segsBeforeSync = upgradedDb.galleryDao().getSegmentsForMedia(10L)
                assertEquals(1, segsBeforeSync.size)
                assertEquals("legacy_unknown", segsBeforeSync.first().source)

                // Now import a PC machine transcript for the same video!
                val delta = JSONObject().apply {
                    put("items", JSONArray().apply {
                        put(JSONObject().apply {
                            put("file_hash", "hash_family_vid_v3")
                            put("transcript_status", "ready")
                            put("transcript_total_count", 1)
                            put("stages", JSONObject().apply {
                                put("speech", "done")
                                put("embedding", "not_applicable")
                            })
                            put("utterances", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("start_sec", 12.0)
                                    put("end_sec", 16.0)
                                    put("transcript", "Happy birthday everyone")
                                })
                            })
                            put("all_required_stages_ok", true)
                            put("ai_upgraded", true)
                        })
                    })
                }
                upgradedSync.commitDeltaAtomically("b_after_upg", "dev1", "d".repeat(64), delta, pcId = "pc1")

                val segsAfterSync = upgradedDb.galleryDao().getSegmentsForMedia(10L)
                assertTrue(
                    "Handwritten v3 caption MUST survive PC machine transcript import!",
                    segsAfterSync.any { it.transcript == "Grandma blessing Rohan on his birthday" && it.source == "legacy_unknown" }
                )
                assertTrue(
                    "New PC machine utterance must be added alongside legacy caption!",
                    segsAfterSync.any { it.transcript == "Happy birthday everyone" && it.source == "machine" }
                )
            } finally {
                upgradedDb.close()
            }
        } finally {
            dbFile.delete()
            ctx.getDatabasePath("$dbName-wal").delete()
            ctx.getDatabasePath("$dbName-shm").delete()
        }
    }

    @Test
    fun restoreBeforeScanPersistsManualCaptionsAndReconcilesAutomaticallyWhenVideoIndexed() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val backupMgr = BackupRestoreManager(repo)

        // Author a manual caption on phone #1 and export backup
        val vidId = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_future_wedding_vid", mediaType = "video", updatedAt = now)
        )
        repo.addOrUpdateVideoUtterance(vidId, 15.5, 22.0, "Dad singing at the reception")
        val exportedJson = backupMgr.exportBackupJson("old_phone")

        // On replacement phone #2 (fresh DB, video NOT scanned yet): Restore FIRST!
        val phone2Db = GalleryDatabase.create(ctx, inMemory = true)
        try {
            val phone2Repo = GalleryRepository(phone2Db)
            val phone2Backup = BackupRestoreManager(phone2Repo)

            val preview = phone2Backup.previewRestore(exportedJson).getOrThrow()
            val outcome = phone2Backup.applyRestore(preview).getOrThrow()
            assertEquals(1, outcome.waitingForOriginals)

            // Pending manual caption MUST be durably persisted in pending_manual_captions!
            val pending = phone2Repo.dao.getPendingManualCaptionsForHash("h_future_wedding_vid")
            assertEquals(1, pending.size)
            assertEquals("Dad singing at the reception", pending.first().transcript)

            // Re-exporting before scanning must still preserve the pending manual caption!
            val roundTripJson = phone2Backup.exportBackupJson("new_phone")
            assertTrue(roundTripJson.contains("Dad singing at the reception"))

            // Now user scans the video later -> reconciliation attaches the caption automatically!
            val scannedVidId = phone2Repo.dao.insertMediaItem(
                MediaItemEntity(fileHash = "h_future_wedding_vid", mediaType = "video", transcriptStatus = "unavailable", updatedAt = now)
            )
            phone2Repo.dao.upsertMediaCopy(
                MediaCopyEntity(mobileUri = "content://newphone/wedding.mp4", mediaId = scannedVidId, album = "Wedding", bucketId = "w1", displayName = "wedding.mp4")
            )
            val attached = phone2Repo.reconcilePendingManualCaptions("h_future_wedding_vid")
            assertEquals(1, attached)
            assertTrue(phone2Repo.dao.getPendingManualCaptionsForHash("h_future_wedding_vid").isEmpty())

            val segs = phone2Repo.dao.getSegmentsForMedia(scannedVidId)
            assertEquals(1, segs.size)
            assertEquals("manual", segs.first().source)
            assertEquals("Dad singing at the reception", segs.first().transcript)
            assertEquals("ready", phone2Repo.dao.getMediaItemById(scannedVidId)?.transcriptStatus)
            assertTrue(phone2Repo.ftsManager.search(listOf("reception")).isNotEmpty())
        } finally {
            phone2Db.close()
        }
    }

    @Test
    fun longVideoImportsOver2000UtterancesRejectsTruncatedAndSilentRunClearsStaleMachineSubtitles() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val vidId = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_long_lecture", mediaType = "video", indexTier = "mobile_draft", updatedAt = now)
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://vid/lecture.mp4", mediaId = vidId, album = "Lectures", bucketId = "lec", displayName = "lecture.mp4")
        )
        // Author a manual note caption on the same video
        repo.addOrUpdateVideoUtterance(vidId, 1.0, 3.0, "My handwritten intro note")

        // 1. Import 2,350 machine utterances -> NONE dropped after 2,000!
        val utterances2350 = JSONArray()
        for (i in 0 until 2350) {
            utterances2350.put(JSONObject().apply {
                put("start_sec", i * 2.0)
                put("end_sec", i * 2.0 + 1.5)
                put("transcript", "Segment line number $i")
            })
        }
        val longDelta = JSONObject().apply {
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "h_long_lecture")
                    put("transcript_status", "ready")
                    put("transcript_total_count", 2350)
                    put("transcript_truncated", false)
                    put("stages", JSONObject().apply {
                        put("speech", "done")
                        put("embedding", "not_applicable")
                    })
                    put("utterances", utterances2350)
                    put("all_required_stages_ok", true)
                    put("ai_upgraded", true)
                })
            })
        }
        syncClient.commitDeltaAtomically("b_long", "dev1", "a".repeat(64), longDelta, pcId = "pc1")
        val afterLong = repo.dao.getSegmentsForMedia(vidId)
        assertEquals("All 2,350 machine segments must be imported without silent 2,000 drop!", 2350, afterLong.count { it.source == "machine" })
        assertEquals("Manual caption must be preserved!", 1, afterLong.count { it.source == "manual" })
        assertTrue(afterLong.any { it.transcript == "Segment line number 2349" })

        // 2. Truncated transcript MUST be rejected (pc_speech = failed, not promoted to pc_hd)
        val truncVidId = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_trunc_vid", mediaType = "video", indexTier = "mobile_draft", transcriptStatus = "pending", updatedAt = now)
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://vid/trunc.mp4", mediaId = truncVidId, album = "Lectures", bucketId = "lec", displayName = "trunc.mp4")
        )
        val truncDelta = JSONObject().apply {
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "h_trunc_vid")
                    put("transcript_status", "ready")
                    put("transcript_total_count", 3000)
                    put("stages", JSONObject().apply { put("speech", "done"); put("embedding", "not_applicable") })
                    put("utterances", JSONArray().apply {
                        put(JSONObject().apply { put("start_sec", 0.0); put("end_sec", 2.0); put("transcript", "Partial only") })
                    })
                    put("all_required_stages_ok", true)
                    put("ai_upgraded", true)
                })
            })
        }
        syncClient.commitDeltaAtomically("b_trunc", "dev1", "b".repeat(64), truncDelta, pcId = "pc1")
        val truncSpeechStatus = repo.dao.getProcessingStatusForMedia(truncVidId).firstOrNull { it.stage == "pc_speech" }
        assertEquals("failed", truncSpeechStatus?.state)
        assertEquals("pending", repo.dao.getMediaItemById(truncVidId)?.transcriptStatus)

        // 3. Reprocessing video as confirmed silent (`speech: done`, `utterances: []`) MUST clear old machine segments
        //    while keeping the user's manual caption!
        val silentDelta = JSONObject().apply {
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "h_long_lecture")
                    put("transcript_status", "silent")
                    put("transcript_total_count", 0)
                    put("stages", JSONObject().apply { put("speech", "done"); put("embedding", "not_applicable") })
                    put("utterances", JSONArray())
                    put("all_required_stages_ok", true)
                    put("ai_upgraded", true)
                })
            })
        }
        syncClient.commitDeltaAtomically("b_silent", "dev1", "c".repeat(64), silentDelta, pcId = "pc1")
        val afterSilent = repo.dao.getSegmentsForMedia(vidId)
        assertEquals("Successful silent run must clear stale machine subtitles!", 0, afterSilent.count { it.source == "machine" })
        assertEquals("Manual caption must STILL be preserved after silent run!", 1, afterSilent.count { it.source == "manual" })
        assertEquals("silent", repo.dao.getMediaItemById(vidId)?.transcriptStatus)
    }

    @Test
    fun midChunkRevocationAndMissingPairingStopActiveTransferImmediately() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val pc = PairedPcEntity(
            pcId = "pc_revoke_test",
            pcName = "Home PC",
            hostHint = "192.168.1.44",
            port = 8443,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_revoke",
            selectedAlbumsJson = "[]"
        )
        repo.savePairedPc(pc)

        val mid = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_big_vid", mediaType = "video", updatedAt = now))
        val copy = MediaCopyEntity(
            mobileUri = "content://vid/big.mp4",
            mediaId = mid,
            volumeName = "external_primary",
            bucketId = "b_private",
            album = "Private",
            displayName = "big.mp4"
        )
        repo.dao.upsertMediaCopy(copy)
        repo.dao.upsertSyncBatch(SyncBatchEntity("dev1", pc.pcId, "batch_rev", now, "receiving", totalItems = 1))

        // 1. Mid-chunk album exclusion: 3 chunks total, exclude album immediately after chunk #1!
        val chunksSent = AtomicInteger(0)
        val totalSize = PcSyncClient.CHUNK_SIZE_BYTES * 2L + 512L // 3 chunks
        val payloadBytes = ByteArray(totalSize.toInt()) { (it % 251).toByte() }
        val mockClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                assertEquals("proxy_720p", req.header("X-Input-Kind"))
                chunksSent.incrementAndGet()
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"ok":true}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val result = syncClient.streamFileInChunks(
            client = mockClient,
            baseUrl = "https://192.168.1.44:8443",
            sessionToken = pc.sessionToken,
            deviceId = "dev1",
            pcId = pc.pcId,
            batchId = "batch_rev",
            fileHash = "h_big_vid",
            payloadSha256 = "e".repeat(64),
            totalBytes = totalSize,
            startOffset = 0L,
            inputKind = "proxy_720p",
            verifyAuthorizedBeforeChunk = {
                // Exclude album right after chunk 1 completes
                if (chunksSent.get() == 1) {
                    repo.excludeAlbum("dev1", "external_primary", "b_private", "Private")
                }
                syncClient.isCopyStillAuthorizedForPc(pc.pcId, copy)
            },
            openStream = { ByteArrayInputStream(payloadBytes) }
        )

        assertTrue("Mid-chunk revocation must fail with TransferRevokedException!", result.exceptionOrNull() is PcSyncClient.TransferRevokedException)
        assertEquals("Remaining chunks (2 & 3) MUST NOT be sent after album exclusion!", 1, chunksSent.get())

        // Verify persisted upload recorded actual input_kind = 'proxy_720p'
        val savedUpload = repo.dao.getSyncUpload("dev1", pc.pcId, "batch_rev", "h_big_vid")
        assertEquals("proxy_720p", savedUpload?.inputKind)

        // 2. Forgetting PC pairing MUST immediately treat authorization as REVOKED (never fall back to stale pc!)
        repo.reincludeAlbum("dev1", "external_primary", "b_private")
        assertTrue(syncClient.isCopyStillAuthorizedForPc(pc.pcId, copy))
        repo.forgetPairedPc(pc.pcId)
        assertFalse(
            "Missing pairing row MUST return false even if a stale fallbackPc is passed!",
            syncClient.isCopyStillAuthorizedForPc(pc.pcId, pc, copy)
        )
    }

    @Test
    fun proxy720pRescuesLargeVideosPagedEditsStayUnderLimitAndEmbeddingIdsSkipBlobs() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val hugeVideo = MediaItemEntity(id = 1L, fileHash = "h_3gb_vid", mediaType = "video", updatedAt = now) to
            MediaCopyEntity(mobileUri = "content://3gb.mp4", mediaId = 1L, sizeBytes = 3L * 1024L * 1024L * 1024L, displayName = "3gb.mp4")
        val smallPhoto = MediaItemEntity(id = 2L, fileHash = "h_small_img", mediaType = "image", updatedAt = now) to
            MediaCopyEntity(mobileUri = "content://p.jpg", mediaId = 2L, sizeBytes = 500_000L, displayName = "p.jpg")

        // Original mode rejects >2 GiB video up front; 720p proxy mode KEEPS it so proxy encoder can shrink it!
        val originalPlan = PcSyncClient.partitionIntoBoundedBatches(
            items = listOf(hugeVideo, smallPhoto),
            allowVideoProxyRescue = false
        )
        assertEquals(1, originalPlan.skippedOversized.size)
        assertEquals(1, originalPlan.batches.sumOf { it.size })

        val proxyPlan = PcSyncClient.partitionIntoBoundedBatches(
            items = listOf(hugeVideo, smallPhoto),
            allowVideoProxyRescue = true
        )
        assertEquals("720p proxy mode must NOT pre-reject >2 GiB video before transcoding!", 0, proxyPlan.skippedOversized.size)
        assertEquals(2, proxyPlan.batches.sumOf { it.size })

        // Paged edits: 500 large notes (~600 KiB) split cleanly into pages strictly under 128 KiB each
        val pc = PairedPcEntity("pc_notes", "Home PC", "192.168.1.50", 8443, "a".repeat(64), "tok_n")
        repo.savePairedPc(pc)
        val noteText = "Family trip memory note ".repeat(45) // ~1 KiB each
        for (i in 1..500) {
            val mid = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_note_$i", mediaType = "image", updatedAt = now))
            repo.dao.upsertMediaCopy(MediaCopyEntity("content://n_$i", mediaId = mid, album = "Cam", bucketId = "c1", displayName = "n_$i.jpg"))
            repo.dao.upsertMemoryNote(MemoryNoteEntity("h_note_$i", "$noteText #$i", revision = 1, updatedAt = now))
            if (i <= 5) {
                val vec = EmbeddingGemmaEngine.truncateAndNormalize(FloatArray(256) { 1f }, 256)
                repo.dao.upsertEmbedding(
                    MediaEmbeddingEntity(
                        mediaId = mid,
                        modality = "image",
                        modelId = EmbeddingGemmaEngine.MODEL_ID,
                        modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                        dims = 256,
                        vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                        updatedAt = now
                    )
                )
            }
        }
        val scope = syncClient.buildAuthorizedScope(pc)
        val pages = syncClient.buildEditPages("batch_notes", scope, maxPageBytes = 64 * 1024)
        assertTrue("Large note set must be partitioned into multiple bounded pages!", pages.size >= 6)
        assertTrue(pages.all { it.toString().toByteArray(Charsets.UTF_8).size < 128 * 1024 })
        assertEquals(500, pages.sumOf { it.getJSONArray("note_edits").length() })

        // Memory-safe ID-only embedding query returns exact 5 compatible media IDs without loading blobs
        val embIds = repo.dao.getEligibleEmbeddingMediaIds(EmbeddingGemmaEngine.MODEL_ID, EmbeddingGemmaEngine.MODEL_REVISION)
        assertEquals(5, embIds.size)
    }
}
