package com.example

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.prefs.PreferencesRepository
import com.example.ui.screens.computeFittedImageRect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FourthPassMissingFeaturesTest {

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
    fun migration4To5_addsIsFavoriteColumnAndIndexPreservingExistingRows() {
        val helperConfig = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(null)
            .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE media_items (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            file_hash TEXT NOT NULL,
                            media_type TEXT NOT NULL,
                            width INTEGER NOT NULL,
                            height INTEGER NOT NULL,
                            duration_sec REAL NOT NULL,
                            captured_at_utc TEXT,
                            capture_date_only TEXT,
                            capture_year INTEGER,
                            capture_month INTEGER,
                            capture_day_of_week TEXT,
                            capture_hour_local INTEGER,
                            timezone_offset_min INTEGER,
                            gps_lat REAL,
                            gps_lon REAL,
                            place_name TEXT,
                            solar_phase TEXT,
                            solar_elevation_deg REAL,
                            pc_analysis_state TEXT NOT NULL,
                            ocr_text TEXT,
                            transcript_text TEXT,
                            caption_text TEXT,
                            embedding_version TEXT,
                            updated_at TEXT NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        INSERT INTO media_items (
                            file_hash, media_type, width, height, duration_sec,
                            pc_analysis_state, updated_at
                        ) VALUES ('hash_v4_row', 'image', 1920, 1080, 0.0, 'ready', '2026-01-01T00:00:00Z')
                        """.trimIndent()
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(helperConfig)
        try {
            val sqlDb = helper.writableDatabase
            GalleryDatabase.MIGRATION_4_5.migrate(sqlDb)

            sqlDb.query("SELECT file_hash, is_favorite FROM media_items WHERE file_hash = 'hash_v4_row'").use { cursor ->
                assertTrue("Existing v4 row must survive migration", cursor.moveToFirst())
                assertEquals("hash_v4_row", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
            }

            sqlDb.execSQL("UPDATE media_items SET is_favorite = 1 WHERE file_hash = 'hash_v4_row'")
            sqlDb.query("SELECT is_favorite FROM media_items WHERE file_hash = 'hash_v4_row'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }

            var hasFavoriteIndex = false
            sqlDb.query("PRAGMA index_list('media_items')").use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == "index_media_items_is_favorite") {
                        hasFavoriteIndex = true
                    }
                }
            }
            assertTrue("Expected index_media_items_is_favorite after MIGRATION_4_5", hasFavoriteIndex)
        } finally {
            helper.close()
        }
    }

    @Test
    fun favoritesToggleAndObserveFlows_updateReactivelyAndIgnoreRemovedCopies() = runBlocking {
        val dao = db.galleryDao()
        val now = "2026-01-01T10:00:00Z"
        val id1 = dao.insertMediaItem(
            MediaItemEntity(fileHash = "fav_hash_1", mediaType = "image", width = 1000, height = 800, updatedAt = now)
        )
        val id2 = dao.insertMediaItem(
            MediaItemEntity(fileHash = "fav_hash_2", mediaType = "video", width = 1920, height = 1080, durationSec = 12.0, updatedAt = now)
        )
        dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/images/media/101",
                mediaId = id1,
                album = "Camera",
                bucketId = "b_cam",
                displayName = "IMG_101.jpg"
            )
        )
        dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/video/media/102",
                mediaId = id2,
                album = "Camera",
                bucketId = "b_cam",
                displayName = "VID_102.mp4"
            )
        )

        assertEquals(0, repository.observeFavoriteCount().first())
        assertEquals(false, repository.observeIsFavorite(id1).first())

        val afterToggle1 = repository.toggleFavorite(id1)
        assertTrue(afterToggle1)
        assertEquals(true, repository.observeIsFavorite(id1).first())
        assertEquals(1, repository.observeFavoriteCount().first())

        repository.setFavorite(id2, true)
        assertEquals(2, repository.observeFavoriteCount().first())
        assertEquals(setOf("fav_hash_1", "fav_hash_2"), dao.getFavoriteFileHashes().toSet())

        // Hiding copy 2 removes it from active favorite count while keeping DB flag intact
        dao.updateCopyRemovalState("content://media/external/video/media/102", "removed_from_app", now)
        assertEquals(1, repository.observeFavoriteCount().first())

        val afterToggleOff = repository.toggleFavorite(id1)
        assertFalse(afterToggleOff)
        assertEquals(false, repository.observeIsFavorite(id1).first())
        assertEquals(0, repository.observeFavoriteCount().first())
    }

    @Test
    fun backupRestore_roundTripsFavoritesAndSupportsLegacyBackupWithoutFavoritesField() = runBlocking {
        val dao = db.galleryDao()
        val manager = BackupRestoreManager(repository)
        val now = "2026-01-01T10:00:00Z"
        val idFav = dao.insertMediaItem(
            MediaItemEntity(fileHash = "hash_fav_keep", mediaType = "image", isFavorite = true, updatedAt = now)
        )
        val idOther = dao.insertMediaItem(
            MediaItemEntity(fileHash = "hash_not_fav", mediaType = "image", isFavorite = false, updatedAt = now)
        )

        val exportedJson = manager.exportBackupJson(deviceId = "test-device-1")
        val exportedObj = JSONObject(exportedJson)
        val exportedFavs = exportedObj.getJSONArray("favorite_file_hashes")
        assertEquals(1, exportedFavs.length())
        assertEquals("hash_fav_keep", exportedFavs.getString(0))

        // Reset favorite locally and restore from backup
        dao.setMediaFavorite(idFav, false, "2026-01-02T00:00:00Z")
        assertEquals(false, dao.getMediaItemById(idFav)?.isFavorite)

        val preview = manager.previewRestore(exportedJson).getOrThrow()
        manager.applyRestore(preview).getOrThrow()
        assertEquals(true, dao.getMediaItemById(idFav)?.isFavorite)
        assertEquals(false, dao.getMediaItemById(idOther)?.isFavorite)

        // Legacy backup JSON without favorite_file_hashes must parse and restore cleanly
        val legacyJson = JSONObject(exportedJson).apply {
            remove("favorite_file_hashes")
        }.toString()
        val legacyPreview = manager.previewRestore(legacyJson).getOrThrow()
        val legacyOutcome = manager.applyRestore(legacyPreview)
        assertTrue("Legacy backup without favorite_file_hashes must succeed", legacyOutcome.isSuccess)
    }

    @Test
    fun computeFittedImageRect_handlesLandscapePortraitSquareAndUnknownDimensions() {
        // Landscape photo (1600x800, aspect 2.0) in portrait container (400x800, aspect 0.5)
        // Width fills 400, height = 200, letterboxed top=300
        val landscapeInPortrait = computeFittedImageRect(
            containerW = 400f,
            containerH = 800f,
            imageW = 1600,
            imageH = 800
        )
        assertEquals(0f, landscapeInPortrait.left, 0.01f)
        assertEquals(300f, landscapeInPortrait.top, 0.01f)
        assertEquals(400f, landscapeInPortrait.width, 0.01f)
        assertEquals(200f, landscapeInPortrait.height, 0.01f)

        // Portrait photo (600x1200, aspect 0.5) in landscape container (1000x500, aspect 2.0)
        // Height fills 500, width = 250, pillarboxed left=375
        val portraitInLandscape = computeFittedImageRect(
            containerW = 1000f,
            containerH = 500f,
            imageW = 600,
            imageH = 1200
        )
        assertEquals(375f, portraitInLandscape.left, 0.01f)
        assertEquals(0f, portraitInLandscape.top, 0.01f)
        assertEquals(250f, portraitInLandscape.width, 0.01f)
        assertEquals(500f, portraitInLandscape.height, 0.01f)

        // Unknown dimensions (0x0) fall back to full container bounds
        val unknownDims = computeFittedImageRect(
            containerW = 360f,
            containerH = 640f,
            imageW = 0,
            imageH = 0
        )
        assertEquals(0f, unknownDims.left, 0.01f)
        assertEquals(0f, unknownDims.top, 0.01f)
        assertEquals(360f, unknownDims.width, 0.01f)
        assertEquals(640f, unknownDims.height, 0.01f)
    }

    @Test
    fun preferencesRepository_addsAndDisconnectsConnectedSafFolders() = runBlocking {
        val prefsRepo = PreferencesRepository(context)
        val uriA = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
        val uriB = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FWhatsApp"

        prefsRepo.addConnectedFolderUri(uriA)
        prefsRepo.addConnectedFolderUri(uriB)
        assertTrue(prefsRepo.preferences.first().connectedFolderUris.containsAll(setOf(uriA, uriB)))

        prefsRepo.removeConnectedFolderUri(uriA)
        val afterRemove = prefsRepo.preferences.first().connectedFolderUris
        assertFalse(uriA in afterRemove)
        assertTrue(uriB in afterRemove)

        prefsRepo.removeConnectedFolderUri(uriB)
        assertFalse(uriB in prefsRepo.preferences.first().connectedFolderUris)
    }
}
