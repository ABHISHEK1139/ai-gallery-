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
import com.example.data.db.PersonEntity
import com.example.data.db.VideoMomentEntity
import com.example.search.HybridRanker
import com.example.search.QueryParser
import kotlinx.coroutines.runBlocking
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
import kotlin.math.sqrt

/**
 * Comprehensive end-to-end Robolectric test suite validating multilingual natural-language search
 * (English, Hinglish, Hindi Devanagari, spelling variants, phonetic person names, and exact IDs)
 * across BOTH SQLite FTS5 / FTS4 and the 768D EmbeddingGemma 2 vector + RRF ranking pipeline.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultilingualFts5AndEmbeddingPipelineTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository
    private lateinit var embeddingEngine: EmbeddingGemmaEngine

    // Orthogonal semantic axes in 768D L2-normalized embedding space
    private val vecWinterChicken = unitBasisVector(0, 1)
    private val vecSummerChicken = unitBasisVector(1, 2)
    private val vecWedding = unitBasisVector(3, 4)
    private val vecGym = unitBasisVector(5, 6)
    private val vecGoaBeach = unitBasisVector(7, 8)
    private val vecDiwaliNight = unitBasisVector(9, 10)
    private val vecPizza = unitBasisVector(11, 12)
    private val vecDocumentId = unitBasisVector(13, 14)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
        embeddingEngine = EmbeddingGemmaEngine(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun unitBasisVector(vararg hotDims: Int): FloatArray {
        val v = FloatArray(EmbeddingGemmaEngine.FULL_DIMS)
        for (idx in hotDims) {
            v[idx] = 1f
        }
        return normalize(v)
    }

    private fun blendVectors(vararg weighted: Pair<FloatArray, Float>): FloatArray {
        val out = FloatArray(EmbeddingGemmaEngine.FULL_DIMS)
        for ((vec, w) in weighted) {
            for (i in out.indices) {
                out[i] += vec[i] * w
            }
        }
        return normalize(out)
    }

    private fun normalize(v: FloatArray): FloatArray {
        var sumSq = 0.0
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(v.size) { v[it] / norm }
    }

    /**
     * Deterministic multilingual query encoder simulating EmbeddingGemma 2 768D query vectors
     * across English, Hinglish, and Hindi Devanagari queries.
     */
    private fun buildMultilingualRanker(): HybridRanker {
        val encoder: suspend (String) -> FloatArray? = { semanticQuery ->
            val q = semanticQuery.lowercase()
            val components = mutableListOf<Pair<FloatArray, Float>>()
            if (q.contains("chicken") || q.contains("चिकन") || q.contains("murga") ||
                q.contains("tandoori") || q.contains("garam khana") || q.contains("poultry")
            ) {
                components.add(vecWinterChicken to 1.0f)
            }
            if (q.contains("winter") || q.contains("thand") || q.contains("sardi") || q.contains("ठंड")) {
                components.add(vecWinterChicken to 0.7f)
            }
            if (q.contains("wedding") || q.contains("saadi") || q.contains("shadi") ||
                q.contains("shaadi") || q.contains("शादी") || q.contains("vivah") || q.contains("mandap")
            ) {
                components.add(vecWedding to 1.0f)
            }
            if (q.contains("gym") || q.contains("workout") || q.contains("fitness")) {
                components.add(vecGym to 1.0f)
            }
            if (q.contains("goa") || q.contains("beach") || q.contains("samundar")) {
                components.add(vecGoaBeach to 1.0f)
            }
            if (q.contains("diwali") || q.contains("deepawali") || q.contains("दिवाली") || q.contains("diya")) {
                components.add(vecDiwaliNight to 1.0f)
            }
            if (q.contains("pizza")) {
                components.add(vecPizza to 1.0f)
            }
            if (q.contains("aadhaar") || q.contains("aadhar") || q.contains("plate") || q.contains("pan")) {
                components.add(vecDocumentId to 1.0f)
            }
            if (components.isEmpty()) null else blendVectors(*components.toTypedArray())
        }
        return HybridRanker(
            repository = repository,
            embeddingEngine = embeddingEngine,
            queryVectorProvider = encoder
        )
    }

    private suspend fun insertPerson(
        uuid: String,
        name: String,
        isSelf: Boolean = false,
        relationship: String? = null,
        aliases: List<String> = emptyList()
    ): Long {
        val merged = GalleryRepository.buildMergedAliases(name, relationship, aliases)
        return repository.dao.insertPerson(
            PersonEntity(
                personUuid = uuid,
                displayName = name,
                relationship = relationship,
                isSelf = isSelf,
                aliasesJson = GalleryRepository.encodeAliases(merged),
                updatedAt = "2024-12-01T10:00:00Z"
            )
        )
    }

    private suspend fun insertMedia(
        hash: String,
        mediaType: String = "image",
        dateOnly: String = "2024-01-15",
        capturedAt: String = "${dateOnly}T18:30:00Z",
        solarPhase: String = "day",
        placeName: String? = null,
        scene: String = "",
        labels: String = "",
        ocr: String = "",
        imageVector: FloatArray? = null,
        textVector: FloatArray? = null,
        videoMoments: List<Triple<Double, String, String>> = emptyList() // (sec, sceneCaption, transcript)
    ): Long {
        val id = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = mediaType,
                capturedAtUtc = capturedAt,
                captureDateOnly = dateOnly,
                captureTimeSource = "exif",
                solarPhase = solarPhase,
                placeName = placeName,
                isScreenshot = false,
                sceneDescription = scene,
                visualLabels = labels,
                ocrText = ocr,
                pcAnalysisState = "ready",
                updatedAt = "2024-12-01T10:00:00Z"
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$mediaType/$hash",
                mediaId = id,
                displayName = "$hash.${if (mediaType == "video") "mp4" else "jpg"}",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_camera",
                sizeBytes = 2048L,
                accessible = true,
                copyRemovalState = "active"
            )
        )
        if (imageVector != null) {
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = id,
                    modality = "image",
                    dims = imageVector.size,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(imageVector),
                    updatedAt = "2024-12-01T10:00:00Z"
                )
            )
        }
        if (textVector != null) {
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = id,
                    modality = "text",
                    dims = textVector.size,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(textVector),
                    updatedAt = "2024-12-01T10:00:00Z"
                )
            )
        }
        for ((sec, mScene, mTranscript) in videoMoments) {
            repository.dao.insertVideoMoment(
                VideoMomentEntity(
                    mediaId = id,
                    momentType = if (mTranscript.isNotBlank()) "speech_utterance" else "visual_scene",
                    startSec = sec,
                    endSec = sec + 4.0,
                    sceneCaption = mScene,
                    transcript = mTranscript,
                    visualLabels = labels
                )
            )
        }
        repository.rebuildFtsForMediaInTx(id)
        return id
    }

    private suspend fun attachFace(mediaId: Long, personId: Long) {
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "face_${mediaId}_$personId",
                mediaId = mediaId,
                personId = personId,
                pcId = "pc_main",
                pcPersonId = "pc_p_$personId",
                bboxNormJson = "[0.2,0.2,0.6,0.6]",
                reviewState = "confirmed",
                confidence = 0.95f,
                qualityScore = 0.9f
            )
        )
        repository.rebuildFtsForMediaInTx(mediaId)
    }

    @Test
    fun sqliteFtsEngine_matchesCompiledCapabilitiesAndSupportsBm25Search() = runBlocking {
        val rawDb = db.openHelper.readableDatabase
        val compiledFts5 = GalleryDatabase.isFts5CompiledIn(rawDb)
        assertEquals("isFts5Supported must match SQLite compile options", compiledFts5, db.isFts5Supported)

        var ddl = ""
        rawDb.query("SELECT sql FROM sqlite_master WHERE type='table' AND name='media_fts'").use { c ->
            assertTrue("media_fts virtual table must exist", c.moveToFirst())
            ddl = c.getString(0).orEmpty().lowercase()
        }
        if (compiledFts5) {
            assertTrue("Expected FTS5 virtual table DDL when ENABLE_FTS5 is compiled in, got: $ddl", ddl.contains("fts5"))
        } else {
            assertTrue("Expected FTS4 virtual table DDL when ENABLE_FTS5 is absent, got: $ddl", ddl.contains("fts4"))
        }

        // Verify direct FTS query indexing & scoring
        val id = insertMedia(
            hash = "fts_smoke_chicken",
            scene = "Hot roasted tandoori chicken platter in cold winter evening",
            labels = "chicken, winter, food"
        )
        val ftsHits = repository.ftsManager.search(listOf("chicken", "winter"))
        assertTrue("Expected direct FTS hit for chicken + winter", ftsHits.any { it.mediaId == id })
        assertTrue("Expected negative BM25/fallback relevance score", ftsHits.first().bm25Score < 0.0)
    }

    @Test
    fun woThandMaiChicken_ftsAnd768dEmbeddingRrf_ranksWinterChickenAndSemanticPoultry() = runBlocking {
        val selfId = insertPerson("p_self", "Aarav", isSelf = true)

        val winterChickenExactId = insertMedia(
            hash = "winter_tandoori_chicken",
            dateOnly = "2024-01-14",
            capturedAt = "2024-01-14T20:15:00Z",
            solarPhase = "night",
            scene = "Steaming plate of tandoori chicken curry served on a cold winter night",
            labels = "chicken, curry, dinner, winter",
            imageVector = vecWinterChicken,
            textVector = vecWinterChicken
        )
        // Semantic-only match: NO 'chicken' or 'winter' keyword in scene/labels, ONLY 768D vector + December EXIF date!
        val winterSemanticPoultryId = insertMedia(
            hash = "winter_semantic_poultry",
            dateOnly = "2024-12-22",
            capturedAt = "2024-12-22T19:45:00Z",
            solarPhase = "night",
            scene = "Cozy hearthside spicy roasted platter with warm spices",
            labels = "platter, dinner, fireplace",
            imageVector = vecWinterChicken
        )
        val summerChickenId = insertMedia(
            hash = "summer_grilled_chicken",
            dateOnly = "2024-06-18",
            capturedAt = "2024-06-18T13:00:00Z",
            scene = "Grilled chicken salad on a sunny summer patio",
            labels = "chicken, salad, summer",
            imageVector = vecSummerChicken
        )
        val summerPizzaWithSelfId = insertMedia(
            hash = "summer_pizza_self",
            dateOnly = "2024-07-05",
            capturedAt = "2024-07-05T15:00:00Z",
            scene = "Cheese pizza slice outdoors in July",
            labels = "pizza, food",
            imageVector = vecPizza
        )
        attachFace(summerPizzaWithSelfId, selfId)

        val ranker = buildMultilingualRanker()
        val response = ranker.search("wo thand mai chicken", includeScreenshots = false)

        // 1. Parser guarantees: 'mai' after 'thand' is postposition ("in"), NOT Self pronoun
        assertTrue("Postpositional 'mai' after 'thand' must NOT bind Self", response.parsed.personSlots.isEmpty())
        assertEquals("Winter", response.parsed.seasonHint)

        // 2. Hybrid pipeline guarantees: BOTH FTS + 768D EmbeddingGemma vector ranking + RRF active
        assertTrue("Expected 768D embedding vector ranking to be used", response.usedVectorRanking)
        assertTrue("Expected RRF fusion to be used", response.usedRrfFusion)
        assertTrue("Expected packed vector cache populated", ranker.cachedVectorCount() >= 4)

        // 3. Ranking guarantees
        assertEquals(
            "Winter tandoori chicken must rank #1 in exactResults",
            winterChickenExactId,
            response.exactResults.firstOrNull()?.timelineItem?.item?.id
        )
        assertTrue(
            "Semantic-only winter poultry photo (zero lexical 'chicken' overlap) must be retrieved via 768D embeddings",
            response.allResults.any { it.timelineItem.item?.id == winterSemanticPoultryId }
        )
        val winterIdx = response.allResults.indexOfFirst { it.timelineItem.item?.id == winterChickenExactId }
        val summerIdx = response.allResults.indexOfFirst { it.timelineItem.item?.id == summerChickenId }
        assertTrue("Winter chicken must outrank summer chicken", winterIdx >= 0 && (summerIdx < 0 || winterIdx < summerIdx))
        assertFalse(
            "Unrelated summer pizza with Self must NOT appear in exactResults",
            response.exactResults.any { it.timelineItem.item?.id == summerPizzaWithSelfId }
        )
    }

    @Test
    fun bharatKaSaadiWalaPhoto_ftsAnd768dEmbeddingRrf_ranksBharatWeddingPhotoFirst() = runBlocking {
        val bharatId = insertPerson("p_bharat", "Bharat")
        val rahulId = insertPerson("p_rahul", "Rahul")

        val bharatWeddingPhotoId = insertMedia(
            hash = "bharat_wedding_photo",
            mediaType = "image",
            dateOnly = "2024-02-10",
            scene = "Bharat smiling at an Indian wedding celebration wearing sherwani",
            labels = "wedding, bride, groom, sherwani, celebration",
            imageVector = vecWedding,
            textVector = vecWedding
        )
        // Semantic-only Bharat wedding photo (zero 'wedding'/'saadi' word in caption/labels, matched via 768D vector + face)
        val bharatMandapSemanticPhotoId = insertMedia(
            hash = "bharat_mandap_semantic",
            mediaType = "image",
            dateOnly = "2024-02-10",
            scene = "Bharat wearing golden turban with flower garlands under decorated canopy",
            labels = "turban, garland, ethnic",
            imageVector = vecWedding
        )
        val bharatWeddingVideoId = insertMedia(
            hash = "bharat_wedding_video",
            mediaType = "video",
            dateOnly = "2024-02-10",
            scene = "Bharat dancing at wedding baraat",
            labels = "wedding, dance, celebration",
            imageVector = vecWedding,
            videoMoments = listOf(Triple(5.0, "Bharat dancing in baraat", "shaadi mubarak bharat"))
        )
        val bharatGymPhotoId = insertMedia(
            hash = "bharat_gym_photo",
            mediaType = "image",
            dateOnly = "2024-03-04",
            scene = "Bharat lifting dumbbells inside fitness gym",
            labels = "gym, dumbbells, workout",
            imageVector = vecGym
        )
        val rahulWeddingPhotoId = insertMedia(
            hash = "rahul_wedding_photo",
            mediaType = "image",
            dateOnly = "2024-02-12",
            scene = "Rahul at a grand wedding reception stage",
            labels = "wedding, reception, celebration",
            imageVector = vecWedding
        )

        attachFace(bharatWeddingPhotoId, bharatId)
        attachFace(bharatMandapSemanticPhotoId, bharatId)
        attachFace(bharatWeddingVideoId, bharatId)
        attachFace(bharatGymPhotoId, bharatId)
        attachFace(rahulWeddingPhotoId, rahulId)

        val ranker = buildMultilingualRanker()
        val response = ranker.search("bharat ka saadi wala photo", includeScreenshots = false)

        // 1. Parser guarantees
        assertTrue("Expected Bharat person slot", response.parsed.personSlots.any { it.label == "Bharat" })
        assertEquals("Expected 'photo' to set image mediaTypeHint", "image", response.parsed.mediaTypeHint)
        assertTrue("Expected 768D embedding ranking active", response.usedVectorRanking)

        // 2. Top ranking guarantees
        assertEquals(
            "Bharat's wedding photo must rank #1 in exactResults",
            bharatWeddingPhotoId,
            response.exactResults.firstOrNull()?.timelineItem?.item?.id
        )
        assertTrue(
            "Semantic-only Bharat mandap photo must be recovered via Bharat face + 768D wedding embedding",
            response.exactResults.any { it.timelineItem.item?.id == bharatMandapSemanticPhotoId }
        )
        assertFalse(
            "Bharat's wedding VIDEO must NOT be in exactResults when query explicitly asks for 'photo'",
            response.exactResults.any { it.timelineItem.item?.id == bharatWeddingVideoId }
        )
        assertFalse(
            "Rahul's wedding photo (wrong person) must NOT be in exactResults",
            response.exactResults.any { it.timelineItem.item?.id == rahulWeddingPhotoId }
        )
        val weddingIdx = response.allResults.indexOfFirst { it.timelineItem.item?.id == bharatWeddingPhotoId }
        val gymIdx = response.allResults.indexOfFirst { it.timelineItem.item?.id == bharatGymPhotoId }
        assertTrue(
            "Bharat's wedding photo must rank ahead of Bharat's gym photo",
            weddingIdx >= 0 && (gymIdx < 0 || weddingIdx < gymIdx)
        )
    }

    @Test
    fun devanagariHinglishKinshipAndPronounQueries_workAcrossFtsAndEmbeddings() = runBlocking {
        val selfId = insertPerson("p_self", "Aarav", isSelf = true)
        val rahulId = insertPerson("p_rahul", "Rahul")
        val momId = insertPerson("p_mom", "Sunita", relationship = "mom")
        val sisterId = insertPerson("p_sister", "Priya", relationship = "sister")

        val selfAndRahulId = insertMedia(
            hash = "self_and_rahul_trip",
            dateOnly = "2024-05-11",
            placeName = "Manali",
            scene = "Aarav and Rahul smiling on a mountain road trip",
            labels = "friends, mountains, trip"
        )
        val momGoaBeachId = insertMedia(
            hash = "mom_goa_beach",
            dateOnly = "2024-11-20",
            placeName = "Goa",
            scene = "Sunita walking along golden sandy Goa beach at sunset",
            labels = "beach, ocean, sunset, goa",
            imageVector = vecGoaBeach
        )
        val sisterWeddingId = insertMedia(
            hash = "sister_wedding",
            dateOnly = "2024-11-28",
            scene = "Priya dressed as bride at family wedding mandap",
            labels = "wedding, bride, family",
            imageVector = vecWedding
        )
        val diwaliNightId = insertMedia(
            hash = "diwali_night_diyas",
            dateOnly = "2024-11-01",
            capturedAt = "2024-11-01T21:00:00Z",
            solarPhase = "night",
            scene = "Glowing oil diyas and colorful rangoli on Diwali night",
            labels = "diwali, diyas, festival, night",
            imageVector = vecDiwaliNight
        )
        val winterChickenId = insertMedia(
            hash = "dev_winter_chicken",
            dateOnly = "2024-12-19",
            scene = "Hot chicken soup and grilled chicken in winter chill",
            labels = "chicken, winter, soup",
            imageVector = vecWinterChicken
        )

        attachFace(selfAndRahulId, selfId)
        attachFace(selfAndRahulId, rahulId)
        attachFace(momGoaBeachId, momId)
        attachFace(sisterWeddingId, sisterId)

        val ranker = buildMultilingualRanker()

        // 1. Positional Hinglish "mai aur rahul" -> Self + Rahul
        val maiAurRahul = ranker.search("mai aur rahul", includeScreenshots = false)
        assertEquals(2, maiAurRahul.parsed.personSlots.size)
        assertEquals(selfAndRahulId, maiAurRahul.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // 2. Kinship + Place Hinglish: "mummy ke saath goa beach"
        val momGoa = ranker.search("mummy ke saath goa beach", includeScreenshots = false)
        assertTrue(momGoa.parsed.personSlots.any { momId in it.matchedPersonIds })
        assertEquals("Goa", momGoa.parsed.placeFilter)
        assertEquals(momGoaBeachId, momGoa.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // 3. Kinship + Wedding Hinglish: "didi ki shaadi"
        val didiShaadi = ranker.search("didi ki shaadi", includeScreenshots = false)
        assertTrue(didiShaadi.parsed.personSlots.any { sisterId in it.matchedPersonIds })
        assertEquals(sisterWeddingId, didiShaadi.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // 4. Devanagari: "शादी की फोटो"
        val devWedding = ranker.search("शादी की फोटो", includeScreenshots = false)
        assertEquals("image", devWedding.parsed.mediaTypeHint)
        assertTrue(devWedding.usedVectorRanking)
        assertEquals(sisterWeddingId, devWedding.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // 5. Devanagari: "ठंड में चिकन"
        val devChicken = ranker.search("ठंड में चिकन", includeScreenshots = false)
        assertEquals("Winter", devChicken.parsed.seasonHint)
        assertTrue(devChicken.usedVectorRanking)
        assertEquals(winterChickenId, devChicken.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // 6. Devanagari: "दिवाली की रात"
        val devDiwali = ranker.search("दिवाली की रात", includeScreenshots = false)
        assertTrue("Expected night solar phase for 'रात'", devDiwali.parsed.solarPhases.contains("night"))
        assertEquals(diwaliNightId, devDiwali.exactResults.firstOrNull()?.timelineItem?.item?.id)
    }

    @Test
    fun pureZeroLexicalEmbeddingRecall_andFts4FallbackParity_bothWorkCleanly() = runBlocking {
        val bharatId = insertPerson("p_bharat", "Bharat")

        val semanticOnlyWinterFoodId = insertMedia(
            hash = "semantic_only_winter_dish",
            dateOnly = "2024-01-20",
            scene = "Steaming aromatic platter beside cozy hearth",
            labels = "hearth, aroma, evening",
            imageVector = vecWinterChicken
        )
        val bharatWeddingId = insertMedia(
            hash = "bharat_wedding_fts4",
            dateOnly = "2024-02-14",
            scene = "Bharat smiling at traditional wedding celebration",
            labels = "wedding, celebration",
            imageVector = vecWedding
        )
        attachFace(bharatWeddingId, bharatId)

        val ranker = buildMultilingualRanker()

        // 1. Pure semantic query with ZERO FTS token overlap ("sardi me garam khana")
        val ftsZeroHits = repository.ftsManager.search(listOf("sardi", "garam", "khana"))
        assertTrue("Expected 0 lexical FTS hits for 'sardi garam khana'", ftsZeroHits.isEmpty())

        val semanticResp = ranker.search("sardi me garam khana", includeScreenshots = false)
        assertTrue("Expected vector ranking active", semanticResp.usedVectorRanking)
        assertTrue(
            "Embedding pipeline must surface semantic winter food match even when FTS returns 0 hits",
            semanticResp.allResults.any { it.timelineItem.item?.id == semanticOnlyWinterFoodId }
        )

        // 2. Explicitly force FTS4 table + fallback scoring path to verify parity on Android devices without FTS5
        val wdb = db.openHelper.writableDatabase
        wdb.execSQL("DROP TABLE IF EXISTS media_fts")
        wdb.execSQL(
            """
            CREATE VIRTUAL TABLE media_fts USING fts4(
                media_id, moment_id, place_text, scene_text, visual_labels_text,
                ocr_text, transcript_text, people_text, memory_note_text, album_text,
                notindexed=media_id, notindexed=moment_id, tokenize=unicode61
            )
            """.trimIndent()
        )
        db.isFts5Supported = false
        repository.rebuildFtsForMediaInTx(semanticOnlyWinterFoodId)
        repository.rebuildFtsForMediaInTx(bharatWeddingId)
        ranker.clearCaches()

        val fts4BharatResp = ranker.search("bharat ka saadi wala photo", includeScreenshots = false)
        assertFalse("Database must be in FTS4 mode for fallback verification", db.isFts5Supported)
        assertEquals(
            "FTS4 fallback + 768D embeddings must still rank Bharat's wedding photo #1",
            bharatWeddingId,
            fts4BharatResp.exactResults.firstOrNull()?.timelineItem?.item?.id
        )
    }

    @Test
    fun exactIdsOcrNearFallbackQuotedModeAndIndianPhoneticNames_workEndToEnd() = runBlocking {
        val bharatSharmaId = insertPerson("p_bharat_sharma", "Bharat Sharma")
        val shwetaId = insertPerson("p_shweta", "Shweta")

        val aadhaarId = insertMedia(
            hash = "bharat_aadhaar",
            ocr = "Unique Identification Authority of India Bharat Sharma 1234 5678 9012",
            imageVector = vecDocumentId
        )
        val exactPlateId = insertMedia(
            hash = "exact_plate",
            ocr = "MH 12 DE 1433 Pune RTO",
            imageVector = vecDocumentId
        )
        val ocrTypoPlateId = insertMedia(
            hash = "ocr_typo_plate",
            ocr = "MH 12 DE I433 Pune RTO",
            imageVector = vecDocumentId
        )
        val shwetaPhotoId = insertMedia(
            hash = "shweta_party",
            scene = "Shweta cutting birthday cake",
            labels = "birthday, cake"
        )
        attachFace(aadhaarId, bharatSharmaId)
        attachFace(shwetaPhotoId, shwetaId)

        val ranker = buildMultilingualRanker()

        // Multi-token exact ID + person
        val idResp = ranker.search("Bharat Sharma aadhaar 1234 5678 9012", includeScreenshots = true)
        assertNull("Embedded 4-digit ID chunks must not become yearFilter", idResp.parsed.yearFilter)
        assertEquals(aadhaarId, idResp.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // Exact plate in exactResults, 1-char OCR lookalike (I433) in relatedResults
        val plateResp = ranker.search("MH 12 DE 1433 photo", includeScreenshots = true)
        assertTrue(plateResp.exactResults.any { it.timelineItem.item?.id == exactPlateId })
        assertTrue(plateResp.relatedResults.any { it.timelineItem.item?.id == ocrTypoPlateId })
        assertFalse(plateResp.exactResults.any { it.timelineItem.item?.id == ocrTypoPlateId })

        // Strict quoted exact mode disables OCR near-match and fuzzy person fallback
        val strictPlate = ranker.search("\"MH 12 DE 1433\"", includeScreenshots = true)
        assertTrue(strictPlate.parsed.isStrictExactMode)
        assertTrue(strictPlate.exactResults.any { it.timelineItem.item?.id == exactPlateId })
        assertFalse(strictPlate.allResults.any { it.timelineItem.item?.id == ocrTypoPlateId })

        // Indian phonetic + multi-word fuzzy match + Did You Mean suggestion
        val fuzzyMulti = ranker.search("Bharat Shrma", includeScreenshots = false)
        assertTrue(fuzzyMulti.parsed.personSlots.any { it.label == "Bharat Sharma" && it.isFuzzyMatch })
        assertTrue(fuzzyMulti.parsed.suggestions.any { it.suggestedText == "Bharat Sharma" })

        val phoneticShweta = ranker.search("Sweta birthday", includeScreenshots = false)
        assertTrue(phoneticShweta.parsed.personSlots.any { it.label == "Shweta" && it.isFuzzyMatch })
        assertEquals(shwetaPhotoId, phoneticShweta.exactResults.firstOrNull()?.timelineItem?.item?.id)

        val strictMisspelled = ranker.search("\"Sweta\"", includeScreenshots = false)
        assertTrue(strictMisspelled.parsed.isStrictExactMode)
        assertTrue(strictMisspelled.parsed.personSlots.isEmpty())
    }
}
