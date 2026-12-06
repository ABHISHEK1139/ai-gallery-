package com.example

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.ai.OnDeviceAnalyzer
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.ExcludedAlbumEntity
import com.example.data.db.FaceEntity
import com.example.data.db.FtsIndexManager
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.TimelineMediaItem
import com.example.media.SafFolderScanner
import com.example.search.HybridRanker
import com.example.search.QueryParser
import com.example.sync.PcCompanionScriptGenerator
import com.example.sync.PcSyncClient
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AuditV5RegressionRobolectricTest {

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
    fun pcSyncClientParsesRealPythonJsonArrayAvailableModelsAndPreventsManualCaptionSuppressingSpeech() = runTest {
        val arrayAvail = syncClient.parseAvailableModels(
            JSONArray()
                .put("google/embeddinggemma-2@embeddinggemma-2-multimodal-v1")
                .put("paddleocr-v3(en+hi)")
        )
        assertNotNull(arrayAvail)
        assertEquals(true, arrayAvail!!["embeddings"])
        assertEquals(true, arrayAvail["ocr"])
        assertEquals(false, arrayAvail["speech"])

        val emptyAvail = syncClient.parseAvailableModels(JSONArray())
        assertEquals(mapOf("embeddings" to false, "ocr" to false, "speech" to false), emptyAvail)

        val pc = PairedPcEntity(
            pcId = "pc1",
            pcName = "Home PC",
            sessionToken = "tok",
            videoUploadMode = "proxy_720p"
        )
        // Video with manual caption (transcriptStatus="ready") but NO pc_speech status on mobile_draft MUST need speech upgrade!
        val manualCaptionedVideo = MediaItemEntity(
            id = 1L,
            fileHash = "vid_manual_1",
            mediaType = "video",
            transcriptStatus = "ready",
            indexTier = "pc_partial"
        )
        val speechAndEmbedAvail = mapOf("embeddings" to true, "ocr" to true, "speech" to true)
        assertTrue(
            "Manual caption must not mark pc_speech done when speech engine is available",
            syncClient.needsPcUpgrade(manualCaptionedVideo, pc, emptyMap(), hasCompatibleEmbedding = false, availableModels = speechAndEmbedAvail)
        )
        // When speech engine is NOT installed on PC (from JSONArray above) and transcript embedding not needed yet / failed previously cleanly:
        val imagePartial = MediaItemEntity(
            id = 2L,
            fileHash = "img_partial",
            mediaType = "image",
            indexTier = "pc_partial"
        )
        val noAiAvail = mapOf("embeddings" to false, "ocr" to false, "speech" to false)
        assertFalse(
            "pc_partial photo must not re-upload infinitely when PC reports zero models",
            syncClient.needsPcUpgrade(imagePartial, pc, emptyMap(), hasCompatibleEmbedding = false, availableModels = noAiAvail)
        )
    }

    @Test
    fun reincludeAndSyncScopeRespectUnderscoreSafLegacyBucketId() = runTest {
        val now = "2026-06-01T10:00:00Z"
        val legacyUnderscore = SafFolderScanner.deriveLegacyBucketId("Udaipur Trip")
        assertEquals("saf_udaipur_trip", legacyUnderscore)

        val mediaId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_legacy_underscore",
                mediaType = "image",
                indexTier = "excluded",
                updatedAt = now
            )
        )
        val copy = MediaCopyEntity(
            mobileUri = "content://test/udaipur_legacy",
            mediaId = mediaId,
            volumeName = "external_primary",
            bucketId = "bkt_999",
            album = "Udaipur Trip",
            accessible = true,
            copyRemovalState = "active"
        )
        db.galleryDao().upsertMediaCopy(copy)
        db.galleryDao().upsertExcludedAlbum(
            ExcludedAlbumEntity(
                deviceId = "dev1",
                volumeName = "external_primary",
                bucketId = legacyUnderscore,
                albumName = "Udaipur Trip",
                excludedAt = now
            )
        )
        val pc = PairedPcEntity(pcId = "pc1", pcName = "PC", sessionToken = "tok", selectedAlbumsJson = null)
        assertFalse("Legacy underscore exclusion must block sync copy", syncClient.isCopyStillAuthorizedForPc("pc1", pc, copy))

        repo.reincludeAlbum("dev1", "external_primary", "bkt_999")
        assertEquals("pending_pc_sync", db.galleryDao().getMediaItemById(mediaId)!!.indexTier)
        assertTrue("Re-including album clears legacy underscore exclusion", syncClient.isCopyStillAuthorizedForPc("pc1", pc, copy))
    }

    @Test
    fun migration4To5PreservesPcSpeechMachineUtterances() {
        val dbName = "mig45_pc_speech_test.db"
        ctx.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ctx)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE media_items (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, file_hash TEXT NOT NULL, media_type TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE sync_uploads (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, batch_id TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE processing_status (media_id INTEGER NOT NULL, stage TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(media_id, stage))")
                        db.execSQL("CREATE TABLE video_segments (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, media_id INTEGER NOT NULL, segment_type TEXT NOT NULL, source TEXT NOT NULL, transcript TEXT)")
                        db.execSQL("INSERT INTO media_items (id, file_hash, media_type) VALUES (1, 'h1', 'video'), (2, 'h2', 'video')")
                        db.execSQL("INSERT INTO processing_status (media_id, stage, state) VALUES (1, 'pc_speech', 'done')")
                        db.execSQL("INSERT INTO video_segments (id, media_id, segment_type, source, transcript) VALUES (10, 1, 'utterance', 'machine', 'hello'), (11, 2, 'utterance', 'machine', 'old manual')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        try {
            val sdb = helper.writableDatabase
            GalleryDatabase.MIGRATION_4_5.migrate(sdb)
            sdb.query("SELECT source FROM video_segments WHERE id = 10").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("machine", c.getString(0))
            }
            sdb.query("SELECT source FROM video_segments WHERE id = 11").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("legacy_unknown", c.getString(0))
            }
        } finally {
            helper.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test
    fun embeddingEnginePinsSha256VerifiesTamperedWeightsAndTightensUrlPrefix() {
        assertTrue(EmbeddingGemmaEngine.isValidSha256Hex(EmbeddingGemmaEngine.PINNED_MODEL_SHA256))
        assertTrue(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://storage.googleapis.com/ai-edge/embeddinggemma-2.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://storage.googleapis.com/ai-edge/embeddinggemma-2-evil/model.litertlm"))

        val engine = EmbeddingGemmaEngine(ctx)
        val modelFile = engine.modelFile
        modelFile.parentFile?.mkdirs()
        try {
            val content = ByteArray(10 * 1024 * 1024 + 512) { 0x11 }
            modelFile.writeBytes(content)
            val realSha = java.security.MessageDigest.getInstance("SHA-256")
                .digest(content)
                .joinToString("") { "%02x".format(it) }
            engine.writeVerifiedSidecar(modelFile, realSha)
            assertTrue(engine.verifyInstalledModelDigestLocked())

            // Flip one byte preserving size + lastModified -> SHA-256 verification MUST catch tampering!
            val origMod = modelFile.lastModified()
            content[100] = 0x22
            modelFile.writeBytes(content)
            modelFile.setLastModified(origMod)
            assertFalse(engine.verifyInstalledModelDigestLocked())
        } finally {
            modelFile.delete()
            engine.verifiedSidecarFile.delete()
        }
    }

    @Test
    fun ocrWordBoundaryAndRestorePreviewCaptionsAndQueryParserLongAlias() = runTest {
        assertFalse(OnDeviceAnalyzer.detectOcrCategoryTags("IMG_20250601_1200.jpg").contains("medical"))
        assertFalse(OnDeviceAnalyzer.detectOcrCategoryTags("contact test@gmail.com billboard").contains("bill"))
        assertTrue(OnDeviceAnalyzer.detectOcrCategoryTags("Paracetamol 500mg twice daily").contains("medical"))
        assertTrue(OnDeviceAnalyzer.detectOcrCategoryTags("Electricity Bill Rs. 450").contains("bill"))

        val hash = "cap_hash_1"
        db.galleryDao().insertMediaItem(MediaItemEntity(fileHash = hash, mediaType = "video"))
        val backupJson = JSONObject().apply {
            put("format_version", BackupRestoreManager.FORMAT_VERSION)
            put("source_device_id", "old-phone")
            put("exported_at_utc", "2026-06-01T10:00:00Z")
            put("people", JSONArray())
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray())
            put("person_rejections", JSONArray())
            put(
                "manual_captions",
                JSONArray()
                    .put(JSONObject().apply {
                        put("file_hash", hash)
                        put("start_sec", 1.0)
                        put("end_sec", 4.0)
                        put("transcript", "Birthday song")
                    })
                    .put(JSONObject().apply {
                        put("file_hash", "missing_vid_hash")
                        put("start_sec", 0.0)
                        put("end_sec", 3.0)
                        put("transcript", "Later clip")
                    })
            )
        }.toString()

        val preview = BackupRestoreManager(repo).previewRestore(backupJson).getOrThrow()
        assertEquals(1, preview.captionsLinkedCount)
        assertEquals(1, preview.captionsWaitingForOriginals)

        val longAliasPerson = PersonEntity(
            id = 5L,
            personUuid = "p-long",
            displayName = "Grandpa",
            aliasesJson = """["one two three four five six seven eight nine ten"]""",
            updatedAt = "2026-06-01T10:00:00Z"
        )
        val parsed = QueryParser().parse("one two three four five six seven eight nine ten", listOf(longAliasPerson), emptyList())
        assertEquals(listOf(5L), parsed.personSlots.flatMap { it.matchedPersonIds })

        val script = PcCompanionScriptGenerator.generateRunnablePythonServer(ctx)
        assertTrue(script.contains("sentence-transformers==6.3.0"))
        assertTrue(script.contains("transformers==5.26.0"))
    }

    @Test
    fun pcPartialVideoWithoutSpeechEngineDoesNotReuploadForTranscriptEmbeddingAndUrlRejectsEncodedTraversal() = runTest {
        val pc = PairedPcEntity(pcId = "pc1", pcName = "PC", sessionToken = "tok", videoUploadMode = "proxy_720p")
        val partialVideoNoSpeech = MediaItemEntity(
            id = 42L,
            fileHash = "vid_no_speech_engine",
            mediaType = "video",
            transcriptStatus = "none",
            indexTier = "pc_partial"
        )
        val missingSpeechAvail = mapOf("embeddings" to true, "ocr" to true, "speech" to false)
        assertFalse(
            "pc_partial video must not re-upload infinitely when PC lacks speech engine even if embeddings=true",
            syncClient.needsPcUpgrade(
                partialVideoNoSpeech,
                pc,
                emptyMap(),
                hasCompatibleEmbedding = false,
                availableModels = missingSpeechAvail
            )
        )

        val hdVideoNoSpeechNoTranscript = MediaItemEntity(
            id = 43L,
            fileHash = "vid_hd_no_speech_engine",
            mediaType = "video",
            transcriptStatus = "none",
            indexTier = "pc_hd"
        )
        assertFalse(
            "pc_hd video without speech engine and without transcript must not re-upload infinitely when embeddings=true",
            syncClient.needsPcUpgrade(
                hdVideoNoSpeechNoTranscript,
                pc,
                emptyMap(),
                hasCompatibleEmbedding = false,
                availableModels = missingSpeechAvail
            )
        )
        val skippedSpeechStatus = mapOf(
            "pc_speech" to ProcessingStatusEntity(
                mediaId = 43L,
                stage = "pc_speech",
                state = "skipped",
                producerVersion = "none",
                settingsDigest = "proxy_720p",
                updatedAt = "2026-06-01T10:00:00Z"
            )
        )
        assertFalse(
            "pc_hd video with skipped pc_speech and speechAvailable=false must not re-upload for transcript embedding",
            syncClient.needsPcUpgrade(
                hdVideoNoSpeechNoTranscript.copy(transcriptStatus = "ready"),
                pc,
                skippedSpeechStatus,
                hasCompatibleEmbedding = false,
                availableModels = missingSpeechAvail
            )
        )
        assertTrue(
            "pc_hd video with ready transcript (speech==null) and embeddings=true should still upgrade embedding even if speechAvailable=false",
            syncClient.needsPcUpgrade(
                hdVideoNoSpeechNoTranscript.copy(transcriptStatus = "done"),
                pc,
                emptyMap(),
                hasCompatibleEmbedding = false,
                availableModels = missingSpeechAvail
            )
        )
        val doneSpeechStatus = mapOf(
            "pc_speech" to ProcessingStatusEntity(
                mediaId = 43L,
                stage = "pc_speech",
                state = "done",
                producerVersion = "whisper-small",
                settingsDigest = "proxy_720p",
                inputKind = "proxy_720p",
                updatedAt = "2026-06-01T10:00:00Z"
            )
        )
        assertTrue(
            "pc_hd video with pc_speech done and embeddings=true should still upgrade embedding even if speechAvailable=false",
            syncClient.needsPcUpgrade(
                hdVideoNoSpeechNoTranscript,
                pc,
                doneSpeechStatus,
                hasCompatibleEmbedding = false,
                availableModels = missingSpeechAvail
            )
        )

        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/%2e%2e/evil.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://user:pass@huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/model.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/%40evil.litertlm"))
    }

    @Test
    fun reassignFaceAndUndoRefreshBothOldAndNewPersonCentroids() = runTest {
        val now = "2026-06-01T10:00:00Z"
        val mid = db.galleryDao().insertMediaItem(MediaItemEntity(fileHash = "face_recompute_1", mediaType = "image", updatedAt = now))
        val embJson = JSONArray(listOf(1.0, 0.0, 0.0, 0.0)).toString()
        val p1 = db.galleryDao().insertPerson(
            PersonEntity(personUuid = "p1", displayName = "Alice", mobileCentroidJson = embJson, updatedAt = now)
        )
        val p2 = db.galleryDao().insertPerson(
            PersonEntity(personUuid = "p2", displayName = "Bob", mobileCentroidJson = null, updatedAt = now)
        )
        val fid = db.galleryDao().insertFace(
            FaceEntity(
                faceUuid = "f1",
                mediaId = mid,
                bboxNormJson = "[0.1,0.1,0.3,0.3]",
                personId = p1,
                embeddingJson = embJson
            )
        )

        val editUuid = repo.reassignFace(fid, p2)
        assertTrue(editUuid.isNotBlank())
        assertEquals(null, db.galleryDao().getPersonById(p1)!!.mobileCentroidJson)
        assertNotNull(db.galleryDao().getPersonById(p2)!!.mobileCentroidJson)

        assertTrue(repo.undoEdit(editUuid))
        assertNotNull(db.galleryDao().getPersonById(p1)!!.mobileCentroidJson)
        assertEquals(null, db.galleryDao().getPersonById(p2)!!.mobileCentroidJson)
    }

    @Test
    fun backupHandlesNullAliasesRejectsInvalidCaptionTimesAndRankerExcludesAlbumYearApproxFromJanuary() = runTest {
        val now = "2026-06-01T10:00:00Z"
        val nullAliasesBackup = JSONObject().apply {
            put("format_version", BackupRestoreManager.FORMAT_VERSION)
            put("source_device_id", "dev1")
            put("exported_at_utc", now)
            put(
                "people",
                JSONArray().put(JSONObject().apply {
                    put("person_uuid", "p-null-alias")
                    put("edit_revision", 1)
                    put("display_name", "Mom")
                    put("aliases_json", JSONObject.NULL)
                })
            )
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray())
            put("person_rejections", JSONArray())
        }.toString()
        assertTrue(BackupRestoreManager(repo).previewRestore(nullAliasesBackup).isSuccess)

        val badCaptionBackup = JSONObject().apply {
            put("format_version", BackupRestoreManager.FORMAT_VERSION)
            put("source_device_id", "dev1")
            put("exported_at_utc", now)
            put("people", JSONArray())
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray())
            put("person_rejections", JSONArray())
            put(
                "manual_captions",
                JSONArray().put(JSONObject().apply {
                    put("file_hash", "h_bad_cap")
                    put("start_sec", -2.0)
                    put("end_sec", 3.0)
                    put("transcript", "Bad time")
                })
            )
        }.toString()
        assertTrue(BackupRestoreManager(repo).previewRestore(badCaptionBackup).isFailure)

        val mid = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "album_year_photo",
                mediaType = "image",
                captureDateOnly = "2024-01-01",
                captureTimeSource = "album_year_approx",
                visualLabels = "beach",
                updatedAt = now
            )
        )
        val copy = MediaCopyEntity(
            mobileUri = "content://test/album_year",
            mediaId = mid,
            volumeName = "external_primary",
            bucketId = "bkt_trip",
            album = "Goa 2024",
            accessible = true,
            copyRemovalState = "active"
        )
        db.galleryDao().upsertMediaCopy(copy)
        val fts = FtsIndexManager(db)
        fts.rebuildForMedia(mid)
        val ranker = HybridRanker(db.galleryDao(), fts, QueryParser())
        val resp = ranker.search(
            rawQuery = "beach january 2024",
            activeTimeline = listOf(TimelineMediaItem(copy, db.galleryDao().getMediaItemById(mid), null)),
            includeScreenshots = true
        )
        assertTrue(
            "album_year_approx synthetic Jan-01 photo must not match January",
            resp.results.none { it.timelineItem.item?.id == mid }
        )
    }
}
