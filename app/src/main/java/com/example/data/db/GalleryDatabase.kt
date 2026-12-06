package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MediaItemEntity::class,
        MediaCopyEntity::class,
        VideoSegmentEntity::class,
        PersonEntity::class,
        FaceEntity::class,
        FaceCorrectionEntity::class,
        PersonEditLogEntity::class,
        PersonRejectionEntity::class,
        PersonRefCropEntity::class,
        MemoryNoteEntity::class,
        ExcludedAlbumEntity::class,
        ProcessingStatusEntity::class,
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
        internal set

    companion object {
        const val DB_NAME = "ai_gallery_index.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE media_items ADD COLUMN ocr_text TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE media_items ADD COLUMN mood_tags TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `media_embeddings` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `media_id` INTEGER NOT NULL,
                        `segment_id` INTEGER,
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
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_embeddings_media_id` ON `media_embeddings` (`media_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_embeddings_segment_id` ON `media_embeddings` (`segment_id`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_media_embeddings_media_id_modality_segment_id` ON `media_embeddings` (`media_id`, `modality`, `segment_id`)")
            }
        }

        @Volatile
        private var sharedInstance: GalleryDatabase? = null
        private val ftsLock = Any()

        fun create(context: Context, inMemory: Boolean = false): GalleryDatabase {
            if (inMemory) {
                return buildDatabase(context.applicationContext, inMemory = true)
            }
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: buildDatabase(context.applicationContext, inMemory = false).also {
                    sharedInstance = it
                }
            }
        }

        private fun buildDatabase(appContext: Context, inMemory: Boolean): GalleryDatabase {
            lateinit var dbInstance: GalleryDatabase
            val callback = object : Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    super.onCreate(db)
                    ensureFtsTable(db) { supported -> dbInstance.isFts5Supported = supported }
                }

                override fun onOpen(db: SupportSQLiteDatabase) {
                    super.onOpen(db)
                    db.execSQL("PRAGMA foreign_keys = ON;")
                    ensureFtsTable(db) { supported -> dbInstance.isFts5Supported = supported }
                }
            }
            val builder = if (inMemory) {
                Room.inMemoryDatabaseBuilder(appContext, GalleryDatabase::class.java)
                    .allowMainThreadQueries()
            } else {
                Room.databaseBuilder(appContext, GalleryDatabase::class.java, DB_NAME)
            }
            dbInstance = builder
                .addMigrations(MIGRATION_1_2)
                .addCallback(callback)
                .build()
            return dbInstance
        }

        private fun queryExistingFtsSql(db: SupportSQLiteDatabase): String? {
            db.query(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'media_fts'"
            ).use { cursor ->
                return if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }

        private fun hasFts5Module(db: SupportSQLiteDatabase): Boolean? {
            return try {
                var foundFts5 = false
                var sawAnyModule = false
                db.query("PRAGMA module_list").use { cursor ->
                    while (cursor.moveToNext()) {
                        sawAnyModule = true
                        if (cursor.getString(0).equals("fts5", ignoreCase = true)) {
                            foundFts5 = true
                            break
                        }
                    }
                }
                if (sawAnyModule) foundFts5 else null
            } catch (_: Exception) {
                null
            }
        }

        private fun ensureFtsTable(db: SupportSQLiteDatabase, onFtsModeDetected: (Boolean) -> Unit) {
            synchronized(ftsLock) {
                val existing = queryExistingFtsSql(db)
                if (!existing.isNullOrBlank()) {
                    onFtsModeDetected(existing.contains("fts5", ignoreCase = true))
                    return
                }

                val fts5Available = hasFts5Module(db)
                var created = false
                if (fts5Available != false) {
                    try {
                        db.execSQL(
                            """
                            CREATE VIRTUAL TABLE IF NOT EXISTS media_fts USING fts5(
                                media_id UNINDEXED,
                                segment_id UNINDEXED,
                                place_text,
                                visual_labels_text,
                                caption_text,
                                transcript_text,
                                people_text,
                                memory_note_text,
                                tokenize = 'unicode61'
                            )
                            """.trimIndent()
                        )
                        created = true
                    } catch (_: Exception) {
                        created = false
                    }
                }

                if (!created) {
                    val afterAttempt = queryExistingFtsSql(db)
                    if (afterAttempt.isNullOrBlank()) {
                        db.execSQL(
                            """
                            CREATE VIRTUAL TABLE IF NOT EXISTS media_fts USING fts4(
                                media_id,
                                segment_id,
                                place_text,
                                visual_labels_text,
                                caption_text,
                                transcript_text,
                                people_text,
                                memory_note_text,
                                notindexed=media_id,
                                notindexed=segment_id,
                                tokenize=unicode61
                            )
                            """.trimIndent()
                        )
                    }
                }

                val finalSql = queryExistingFtsSql(db)
                onFtsModeDetected(finalSql?.contains("fts5", ignoreCase = true) == true)
            }
        }
    }
}
