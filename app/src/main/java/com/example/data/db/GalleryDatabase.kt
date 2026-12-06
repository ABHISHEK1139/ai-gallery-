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
    version = 4,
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

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_items_index_tier` ON `media_items` (`index_tier`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `media_embeddings_new` (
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
                db.execSQL(
                    """
                    INSERT INTO `media_embeddings_new` (`id`, `media_id`, `segment_id`, `segment_key`, `modality`, `model_id`, `dims`, `vector_blob`, `updated_at`)
                    SELECT `id`, `media_id`, `segment_id`, COALESCE(`segment_id`, -1), `modality`, `model_id`, `dims`, `vector_blob`, `updated_at`
                    FROM `media_embeddings`
                    WHERE `id` IN (
                        SELECT MAX(`id`) FROM `media_embeddings`
                        GROUP BY `media_id`, `modality`, COALESCE(`segment_id`, -1)
                    )
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `media_embeddings`")
                db.execSQL("ALTER TABLE `media_embeddings_new` RENAME TO `media_embeddings`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_embeddings_media_id` ON `media_embeddings` (`media_id`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_embeddings_segment_id` ON `media_embeddings` (`segment_id`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_media_embeddings_media_id_modality_segment_key` ON `media_embeddings` (`media_id`, `modality`, `segment_key`)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Key sync_batches & sync_uploads by destination pc_id so multiple paired PCs never collide
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_batches_new` (
                        `device_id` TEXT NOT NULL,
                        `pc_id` TEXT NOT NULL DEFAULT '',
                        `batch_id` TEXT NOT NULL,
                        `created_at` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `delta_sha256` TEXT,
                        `total_items` INTEGER NOT NULL,
                        `transferred_items` INTEGER NOT NULL,
                        `processed_items` INTEGER NOT NULL,
                        PRIMARY KEY(`device_id`, `pc_id`, `batch_id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `sync_batches_new` (`device_id`, `pc_id`, `batch_id`, `created_at`, `status`, `delta_sha256`, `total_items`, `transferred_items`, `processed_items`)
                    SELECT `device_id`, '', `batch_id`, `created_at`,
                           CASE WHEN `status` IN ('receiving', 'processing', 'ready') THEN 'cancelled' ELSE `status` END,
                           `delta_sha256`, `total_items`, `transferred_items`, `processed_items`
                    FROM `sync_batches`
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sync_uploads_new` (
                        `device_id` TEXT NOT NULL,
                        `pc_id` TEXT NOT NULL DEFAULT '',
                        `batch_id` TEXT NOT NULL,
                        `original_sha256` TEXT NOT NULL,
                        `payload_sha256` TEXT NOT NULL,
                        `payload_bytes` INTEGER NOT NULL,
                        `durable_offset` INTEGER NOT NULL,
                        PRIMARY KEY(`device_id`, `pc_id`, `batch_id`, `original_sha256`),
                        FOREIGN KEY(`device_id`, `pc_id`, `batch_id`) REFERENCES `sync_batches`(`device_id`, `pc_id`, `batch_id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `sync_uploads_new` (`device_id`, `pc_id`, `batch_id`, `original_sha256`, `payload_sha256`, `payload_bytes`, `durable_offset`)
                    SELECT `device_id`, '', `batch_id`, `original_sha256`, `payload_sha256`, `payload_bytes`, `durable_offset`
                    FROM `sync_uploads`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `sync_uploads`")
                db.execSQL("DROP TABLE `sync_batches`")
                db.execSQL("ALTER TABLE `sync_batches_new` RENAME TO `sync_batches`")
                db.execSQL("ALTER TABLE `sync_uploads_new` RENAME TO `sync_uploads`")

                // 2. Add model_revision to media_embeddings & invalidate legacy unverified PC-produced vectors
                db.execSQL("ALTER TABLE `media_embeddings` ADD COLUMN `model_revision` TEXT NOT NULL DEFAULT 'embeddinggemma-2-multimodal-v1'")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_media_embeddings_model_id_model_revision` ON `media_embeddings` (`model_id`, `model_revision`)")
                // Remove potentially incompatible PC-produced vectors from earlier companion builds (e.g. MPNet labeled as Gemma)
                db.execSQL(
                    """
                    DELETE FROM `media_embeddings`
                    WHERE `media_id` IN (SELECT `id` FROM `media_items` WHERE `index_tier` = 'pc_hd')
                    """.trimIndent()
                )
                // Re-queue those items for authentic multimodal PC embedding rebuild without discarding OCR/captions/transcripts/faces
                db.execSQL("DELETE FROM `processing_status` WHERE `stage` IN ('pc_embedding', 'pc_embeddings', 'pc_hd_upgrade')")
                db.execSQL("UPDATE `media_items` SET `index_tier` = 'mobile_draft' WHERE `index_tier` = 'pc_hd'")

                // 3. Preserve manually authored spoken captions separately from machine transcripts (R03)
                db.execSQL("ALTER TABLE `video_segments` ADD COLUMN `source` TEXT NOT NULL DEFAULT 'machine'")

                // 4. Add monotonic edit sequence and separate reconciliation timestamp on face_corrections (R18, R19)
                db.execSQL("ALTER TABLE `face_corrections` ADD COLUMN `edit_sequence` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `face_corrections` ADD COLUMN `last_reconciled_at` TEXT")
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
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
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
                        try {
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
                        } catch (_: Exception) {
                            // Keep DB openable even if SQLite build lacks both FTS5 and FTS4
                        }
                    }
                }

                val finalSql = queryExistingFtsSql(db)
                onFtsModeDetected(finalSql?.contains("fts5", ignoreCase = true) == true)
            }
        }
    }
}
