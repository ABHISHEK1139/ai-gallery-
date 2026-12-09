package com.example

import android.content.Context
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRejectionEntity
import com.example.domain.SolarCalculator
import com.example.media.MediaMetadataIngestor
import com.example.search.FtsFuzzyAlgorithms
import com.example.search.HybridRanker
import com.example.search.QueryParser
import com.example.search.QueryRewriteResult
import com.example.security.SecureTokenCipher
import com.example.sync.PcSyncClient
import com.example.sync.PcSyncV3Protocol
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThirdPassBugFixesTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun indicPhoneticKey_keepsChAndChhDistinctFromHardCAndK() {
        val chandraKey = FtsFuzzyAlgorithms.indicPhoneticKey("Chandra")
        val kandraKey = FtsFuzzyAlgorithms.indicPhoneticKey("Kandra")
        val chhayaKey = FtsFuzzyAlgorithms.indicPhoneticKey("Chhaya")
        val chachaKey = FtsFuzzyAlgorithms.indicPhoneticKey("Chacha")

        assertNotEquals("chandra and kandra must not collide phonetically", kandraKey, chandraKey)
        assertTrue("chandra key should start with 'c', got $chandraKey", chandraKey.startsWith("c"))
        assertTrue("chhaya key should start with 'c', got $chhayaKey", chhayaKey.startsWith("c"))
        assertTrue("chacha key should start with 'c', got $chachaKey", chachaKey.startsWith("c"))
        assertEquals(
            "hard 'c' in Kartik/Cartik should still normalize to 'k'",
            FtsFuzzyAlgorithms.indicPhoneticKey("Kartik"),
            FtsFuzzyAlgorithms.indicPhoneticKey("Cartik")
        )
    }

    @Test
    fun queryParserApplyRewrite_doesNotSubstringMatchMonthsOrSeasons() {
        val parser = QueryParser()
        val base = parser.parse("photos", people = emptyList(), knownPlaces = emptyList())

        val rewriteJanamdin = parser.applyRewrite(
            base = base,
            rewrite = QueryRewriteResult(timeHint = "janamdin party", visualQuery = "cake"),
            people = emptyList(),
            knownPlaces = emptyList()
        )
        assertNull("janamdin must not trigger January month filter", rewriteJanamdin.monthFilter)

        val rewriteWaterfall = parser.applyRewrite(
            base = base,
            rewrite = QueryRewriteResult(timeHint = "waterfall maybe market", visualQuery = "waterfall"),
            people = emptyList(),
            knownPlaces = emptyList()
        )
        assertNull("maybe/market must not trigger month filter", rewriteWaterfall.monthFilter)
        assertNull("waterfall must not trigger autumn/fall season filter", rewriteWaterfall.seasonHint)

        val rewriteValid = parser.applyRewrite(
            base = base,
            rewrite = QueryRewriteResult(timeHint = "jan 2023 winter", visualQuery = "snow"),
            people = emptyList(),
            knownPlaces = emptyList()
        )
        assertEquals(1, rewriteValid.monthFilter)
        assertEquals(2023, rewriteValid.yearFilter)
        assertEquals("Winter", rewriteValid.seasonHint)
    }

    @Test
    fun solarCalculator_acceptsFractionalSecondsAndPre1990Dates() {
        val fractional = SolarCalculator.classifyFromUtcAndCoords(
            utcIso = "2024-06-15T06:30:00.456Z",
            lat = 28.6139,
            lon = 77.2090
        )
        assertNotEquals("Fractional-second UTC ISO must be parsed", "unknown", fractional.phase)
        assertNotNull(fractional.elevationDeg)

        val retro1985 = SolarCalculator.classifyFromUtcAndCoords(
            utcIso = "1985-06-15T06:30:00Z",
            lat = 28.6139,
            lon = 77.2090
        )
        assertNotEquals("1985 date must be supported for solar calculation", "unknown", retro1985.phase)
    }

    @Test
    fun backupRestore_rebuildsFtsForReconciledFaces_rejectsSelfMerge_andOmitsSyntheticClusterRejections() = runBlocking {
        val now = "2025-06-01T10:00:00Z"
        val fileHash = "a".repeat(64)

        val mediaId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = fileHash,
                mediaType = "image",
                capturedAtUtc = now,
                captureDateOnly = "2025-06-01",
                sceneDescription = "garden photo",
                pcAnalysisState = "ready",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$fileHash",
                mediaId = mediaId,
                displayName = "garden.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_cam",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "face-restore-1",
                mediaId = mediaId,
                personId = null,
                pcId = "pc1",
                pcPersonId = "cluster_x",
                bboxNormJson = "[0.1,0.1,0.4,0.5]",
                startSec = 0.0,
                reviewState = "pc_auto"
            )
        )
        repository.rebuildFtsForMediaInTx(mediaId)

        // Verify export skips synthetic local cluster:* rejections
        repository.dao.insertPersonRejection(
            PersonRejectionEntity.canonical("cluster:on_device::c1", "person-real-uuid", now)
        )
        repository.dao.insertPersonRejection(
            PersonRejectionEntity.canonical("person-a-uuid", "person-b-uuid", now)
        )
        val manager = BackupRestoreManager(repository)
        val exported = JSONObject(manager.exportBackupJson("dev_1"))
        val exportedRej = exported.getJSONArray("person_rejections")
        assertEquals(1, exportedRej.length())
        assertFalse(exportedRej.getJSONObject(0).getString("person_a_uuid").startsWith("cluster:"))

        // Verify self-merge cycle is rejected on preview
        val selfMergeJson = JSONObject().apply {
            put("format_version", BackupRestoreManager.FORMAT_VERSION)
            put("source_device_id", "dev_other")
            put("people", JSONArray().put(
                JSONObject().apply {
                    put("person_uuid", "p-self-loop")
                    put("edit_revision", 2)
                    put("display_name", "Loop")
                    put("merged_into_uuid", "p-self-loop")
                }
            ))
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray())
            put("person_rejections", JSONArray())
            put("manual_captions", JSONArray())
        }.toString()
        assertTrue("Self-merge cycle must fail backup validation", manager.previewRestore(selfMergeJson).isFailure)

        // Verify restoring a face correction reconciles face AND rebuilds FTS so person name is searchable immediately
        val restoreJson = JSONObject().apply {
            put("format_version", BackupRestoreManager.FORMAT_VERSION)
            put("source_device_id", "dev_other")
            put("people", JSONArray().put(
                JSONObject().apply {
                    put("person_uuid", "uuid-meera")
                    put("edit_revision", 3)
                    put("display_name", "Meera")
                    put("aliases_json", "[]")
                    put("updated_at", now)
                }
            ))
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray().put(
                JSONObject().apply {
                    put("correction_uuid", "corr-meera-1")
                    put("file_hash", fileHash)
                    put("bbox_norm_json", "[0.1,0.1,0.4,0.5]")
                    put("segment_time_sec", 0.0)
                    put("person_uuid", "uuid-meera")
                    put("action", "assign")
                    put("status", "applied")
                    put("edit_revision", 1)
                    put("updated_at", now)
                }
            ))
            put("person_rejections", JSONArray())
            put("manual_captions", JSONArray())
        }.toString()

        val preview = manager.previewRestore(restoreJson).getOrThrow()
        assertTrue(manager.applyRestore(preview).isSuccess)

        val ftsRows = db.openHelper.readableDatabase.query(
            "SELECT media_id FROM media_fts WHERE media_fts MATCH 'meera'"
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getLong(0))
            }
        }
        assertTrue("Restored face correction must rebuild FTS for media $mediaId", mediaId in ftsRows)
        val searchHits = HybridRanker(repository, null).search("Meera").exactResults.mapNotNull { it.timelineItem.item?.id }
        assertTrue("Restored face correction must be immediately searchable via HybridRanker", mediaId in searchHits)
    }

    @Test
    fun pcSyncClient_formatHttpsBaseUrl_bracketsIpv6AndPreservesIpv4AndHostnames() {
        assertEquals("https://192.168.1.24:8765", PcSyncClient.formatHttpsBaseUrl("192.168.1.24", 8765))
        assertEquals("https://home-pc.local:8765", PcSyncClient.formatHttpsBaseUrl("home-pc.local", 8765))
        assertEquals("https://[fd12:3456::1]:8765", PcSyncClient.formatHttpsBaseUrl("fd12:3456::1", 8765))
        assertEquals("https://[fe80::1]:8765", PcSyncClient.formatHttpsBaseUrl("[fe80::1]", 8765))
    }

    @Test
    fun secureTokenCipher_hasUsableSessionToken_rejectsPinPlaceholdersBlankAndCorruptPayloads() {
        assertFalse(SecureTokenCipher.hasUsableSessionToken(""))
        assertFalse(SecureTokenCipher.hasUsableSessionToken("   "))
        assertFalse(SecureTokenCipher.hasUsableSessionToken("pin_123456"))
        assertFalse(SecureTokenCipher.hasUsableSessionToken("ks_gcm_v1:malformed_without_colon"))
        assertTrue(SecureTokenCipher.hasUsableSessionToken("valid_session_token_abc"))
    }

    @Test
    fun pcSyncV3Protocol_chunksIdentityRequestsByUtf8ByteSizeForDevanagariNames() {
        val devanagariName = "प्रिया शर्मा ".repeat(6) // multi-byte UTF-8 (~198 bytes vs ~72 UTF-16 chars)
        val people = (1..8).map { i ->
            PersonEntity(
                id = i.toLong(),
                personUuid = "p-dev-$i",
                editRevision = 1,
                displayName = "$devanagariName$i",
                updatedAt = "2025-06-01T10:00:00Z"
            )
        }
        val maxBytes = 600
        val requests = PcSyncV3Protocol.buildIdentityDecisionRequests(
            peopleToSync = people,
            corrections = emptyList(),
            referenceFacesByPersonUuid = emptyMap(),
            mediaTypeByHash = emptyMap(),
            pcObservationsByHashAndBox = emptyMap(),
            maxRequestBytes = maxBytes
        )
        assertTrue("Expected multi-chunk split for multi-byte UTF-8 names", requests.size >= 3)
        for (req in requests) {
            val actualBytes = req.toString().toByteArray(Charsets.UTF_8).size
            assertTrue(
                "Chunk UTF-8 byte size $actualBytes exceeded budget $maxBytes",
                actualBytes <= maxBytes + 64
            )
        }
    }

    @Test
    fun mediaMetadataIngestor_normalizesPortraitExifAndVideoRotationDimensions() {
        assertEquals(3000 to 4000, MediaMetadataIngestor.normalizeDimensionsForExifOrientation(4000, 3000, ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(3000 to 4000, MediaMetadataIngestor.normalizeDimensionsForExifOrientation(4000, 3000, ExifInterface.ORIENTATION_ROTATE_270))
        assertEquals(3000 to 4000, MediaMetadataIngestor.normalizeDimensionsForExifOrientation(4000, 3000, ExifInterface.ORIENTATION_TRANSPOSE))
        assertEquals(3000 to 4000, MediaMetadataIngestor.normalizeDimensionsForExifOrientation(4000, 3000, ExifInterface.ORIENTATION_TRANSVERSE))
        assertEquals(4000 to 3000, MediaMetadataIngestor.normalizeDimensionsForExifOrientation(4000, 3000, ExifInterface.ORIENTATION_NORMAL))
        assertEquals(4000 to 3000, MediaMetadataIngestor.normalizeDimensionsForExifOrientation(4000, 3000, ExifInterface.ORIENTATION_ROTATE_180))

        assertEquals(1080 to 1920, MediaMetadataIngestor.normalizeDimensionsForVideoRotation(1920, 1080, 90))
        assertEquals(1080 to 1920, MediaMetadataIngestor.normalizeDimensionsForVideoRotation(1920, 1080, 270))
        assertEquals(1080 to 1920, MediaMetadataIngestor.normalizeDimensionsForVideoRotation(1920, 1080, -90))
        assertEquals(1920 to 1080, MediaMetadataIngestor.normalizeDimensionsForVideoRotation(1920, 1080, 0))
        assertEquals(1920 to 1080, MediaMetadataIngestor.normalizeDimensionsForVideoRotation(1920, 1080, 180))
    }
}
