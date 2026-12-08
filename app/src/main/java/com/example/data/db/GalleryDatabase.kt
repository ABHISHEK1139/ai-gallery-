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
    var isFts5Supported: Boolean = false

    @Volatile
    var isFuzzyFts5Supported: Boolean = false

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

        internal fun isFts5CompiledIn(db: SupportSQLiteDatabase): Boolean {
            return try {
                db.query("PRAGMA compile_options").use { cursor ->
                    while (cursor.moveToNext()) {
                        val opt = cursor.getString(0).orEmpty().trim()
                        if (opt.equals("ENABLE_FTS5", ignoreCase = true) ||
                            opt.equals("SQLITE_ENABLE_FTS5", ignoreCase = true)
                        ) {
                            return true
                        }
                    }
                }
                false
            } catch (_: Exception) {
                false
            }
        }

        private fun createFts4Table(db: SupportSQLiteDatabase) {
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
        }

        private fun createFuzzyFts4Table(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS media_fuzzy_fts USING fts4(
                    media_id,
                    moment_id,
                    person_exact_tokens,
                    person_phonetic_tokens,
                    person_ngram_tokens,
                    id_exact_tokens,
                    id_confusable_tokens,
                    id_ngram_tokens,
                    notindexed=media_id,
                    notindexed=moment_id,
                    tokenize=unicode61
                )
                """.trimIndent()
            )
        }

        internal fun ensureFtsTable(db: SupportSQLiteDatabase, instance: GalleryDatabase?) {
            synchronized(ftsInitLock) {
                val fts5Available = isFts5CompiledIn(db)

                // 1. Primary lexical index: media_fts
                var exists = false
                var usesFts5 = false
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
                } else if (fts5Available) {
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
                        createFts4Table(db)
                        instance?.isFts5Supported = false
                    }
                } else {
                    createFts4Table(db)
                    instance?.isFts5Supported = false
                }

                // 2. Companion fuzzy inverted index: media_fuzzy_fts (phonetics, trigrams, OCR-canonical IDs)
                var fuzzyExists = false
                var fuzzyUsesFts5 = false
                try {
                    db.query("SELECT sql FROM sqlite_master WHERE type='table' AND name='media_fuzzy_fts'").use { c ->
                        if (c.moveToFirst()) {
                            fuzzyExists = true
                            val ddl = c.getString(0).orEmpty().lowercase()
                            fuzzyUsesFts5 = ddl.contains("fts5")
                        }
                    }
                } catch (_: Exception) {
                }

                if (fuzzyExists) {
                    instance?.isFuzzyFts5Supported = fuzzyUsesFts5
                } else if (fts5Available) {
                    try {
                        db.execSQL(
                            """
                            CREATE VIRTUAL TABLE IF NOT EXISTS media_fuzzy_fts USING fts5(
                                media_id UNINDEXED,
                                moment_id UNINDEXED,
                                person_exact_tokens,
                                person_phonetic_tokens,
                                person_ngram_tokens,
                                id_exact_tokens,
                                id_confusable_tokens,
                                id_ngram_tokens,
                                tokenize = 'unicode61'
                            )
                            """.trimIndent()
                        )
                        instance?.isFuzzyFts5Supported = true
                    } catch (_: Exception) {
                        createFuzzyFts4Table(db)
                        instance?.isFuzzyFts5Supported = false
                    }
                } else {
                    createFuzzyFts4Table(db)
                    instance?.isFuzzyFts5Supported = false
                }
            }
        }
    }
}
