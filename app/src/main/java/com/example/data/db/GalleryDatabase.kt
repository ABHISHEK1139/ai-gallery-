package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MediaItemEntity::class,
        MediaCopyEntity::class,
        VideoMomentEntity::class,
        PendingManualCaptionEntity::class,
        PersonEntity::class,
        PcPersonLinkEntity::class,
        FaceEntity::class,
        FaceCorrectionEntity::class,
        PersonEditLogEntity::class,
        PersonRejectionEntity::class,
        PersonMergeEventEntity::class,
        PersonSplitEventEntity::class,
        MemoryNoteEntity::class,
        ExcludedAlbumEntity::class,
        PcTaskHistoryEntity::class,
        PairedPcEntity::class,
        SyncBatchEntity::class,
        SyncUploadEntity::class,
        MediaEmbeddingEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun galleryDao(): GalleryDao

    @Volatile
    var isFts5Supported: Boolean = true

    companion object {
        private const val DB_NAME = "ai_gallery_pc_only.db"

        @Volatile
        private var sharedInstance: GalleryDatabase? = null

        private val ftsInitLock = Any()

        fun create(context: Context, inMemory: Boolean = false): GalleryDatabase {
            if (!inMemory) {
                sharedInstance?.let { return it }
            }
            return synchronized(this) {
                if (!inMemory) {
                    sharedInstance?.let { return@synchronized it }
                }
                val appCtx = context.applicationContext
                val holder = arrayOfNulls<GalleryDatabase>(1)

                val callback = object : Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                        ensureFtsTable(db, holder[0])
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        ensureFtsTable(db, holder[0])
                    }
                }

                val builder = if (inMemory) {
                    Room.inMemoryDatabaseBuilder(appCtx, GalleryDatabase::class.java)
                        .allowMainThreadQueries()
                } else {
                    Room.databaseBuilder(appCtx, GalleryDatabase::class.java, DB_NAME)
                        .fallbackToDestructiveMigration(dropAllTables = true)
                }

                val db = builder.addCallback(callback).build()
                holder[0] = db

                // Force initial table + FTS creation synchronously so first search never hits missing virtual table
                ensureFtsTable(db.openHelper.writableDatabase, db)

                if (!inMemory) {
                    sharedInstance = db
                }
                db
            }
        }

        internal fun ensureFtsTable(db: SupportSQLiteDatabase, instance: GalleryDatabase?) {
            synchronized(ftsInitLock) {
                var exists = false
                var usesFts5 = true
                try {
                    db.query("SELECT sql FROM sqlite_master WHERE type='table' AND name='media_fts'").use { c ->
                        if (c.moveToFirst()) {
                            exists = true
                            val ddl = c.getString(0).orEmpty().lowercase()
                            usesFts5 = ddl.contains("fts5")
                        }
                    }
                } catch (_: Exception) {
                }

                if (exists) {
                    instance?.isFts5Supported = usesFts5
                    return
                }

                try {
                    db.execSQL(
                        """
                        CREATE VIRTUAL TABLE IF NOT EXISTS media_fts USING fts5(
                            media_id UNINDEXED,
                            moment_id UNINDEXED,
                            place_text,
                            scene_text,
                            visual_labels_text,
                            ocr_text,
                            transcript_text,
                            people_text,
                            memory_note_text,
                            album_text,
                            tokenize = 'unicode61'
                        )
                        """.trimIndent()
                    )
                    instance?.isFts5Supported = true
                } catch (_: Exception) {
                    db.execSQL(
                        """
                        CREATE VIRTUAL TABLE IF NOT EXISTS media_fts USING fts4(
                            media_id,
                            moment_id,
                            place_text,
                            scene_text,
                            visual_labels_text,
                            ocr_text,
                            transcript_text,
                            people_text,
                            memory_note_text,
                            album_text,
                            notindexed=media_id,
                            notindexed=moment_id,
                            tokenize=unicode61
                        )
                        """.trimIndent()
                    )
                    instance?.isFts5Supported = false
                }
            }
        }
    }
}
