package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PersonEntity
import com.example.search.FtsFuzzyAlgorithms
import com.example.search.FtsFuzzyAlgorithms.MatchTier
import com.example.search.HybridRanker
import com.example.search.IdentifierQueryClassifier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive unit + Robolectric integration suite verifying advanced SQLite FTS5/FTS4
 * fuzzy matching algorithms for exact & near-match person names and ID numbers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Fts5FuzzyNameAndIdSearchTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository
    private lateinit var ranker: HybridRanker

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
        ranker = HybridRanker(repository)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertIndexedMedia(
        hash: String,
        ocrText: String = "",
        sceneDescription: String = "",
        visualLabels: String = "",
        placeName: String? = null,
        peopleNames: List<PersonEntity> = emptyList(),
        isScreenshot: Boolean = false
    ): Long {
        val mediaId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = "image",
                capturedAtUtc = "2025-02-10T10:00:00Z",
                captureDateOnly = "2025-02-10",
                captureTimeSource = "exif",
                solarPhase = "day",
                placeName = placeName,
                sceneDescription = sceneDescription,
                visualLabels = visualLabels,
                ocrText = ocrText,
                isScreenshot = isScreenshot,
                pcAnalysisState = "ready",
                updatedAt = "2025-02-10T10:00:00Z"
            )
        )
        db.galleryDao().upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/images/media/$hash",
                mediaId = mediaId,
                displayName = "$hash.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_camera",
                sizeBytes = 1024L,
                accessible = true,
                copyRemovalState = "active"
            )
        )
        for (person in peopleNames) {
            db.galleryDao().insertFace(
                FaceEntity(
                    faceUuid = "face_${mediaId}_${person.id}",
                    mediaId = mediaId,
                    personId = person.id,
                    pcId = "pc_main",
                    pcPersonId = "pc_p_${person.id}",
                    bboxNormJson = "[0.2,0.2,0.6,0.6]",
                    reviewState = "confirmed",
                    confidence = 0.98f,
                    qualityScore = 0.92f
                )
            )
        }
        repository.rebuildFtsForMediaInTx(mediaId)
        return mediaId
    }

    // =========================================================================
    // 1. Primitive fuzzy matching algorithms
    // =========================================================================

    @Test
    fun primitiveAlgorithms_damerauOcrWeightedJaroWinklerAndIndicPhonetic() {
        // Adjacent transposition costs 1 in Damerau-Levenshtein
        assertEquals(1, FtsFuzzyAlgorithms.damerauLevenshtein("bahrat", "bharat"))
        assertEquals(1, FtsFuzzyAlgorithms.damerauLevenshtein("123456789021", "123456789012"))
        assertEquals(0, FtsFuzzyAlgorithms.damerauLevenshtein("sharma", "sharma"))

        // OCR-weighted distance scores lookalike pairs (0/O, 1/I, 8/B, 5/S) as 0.25
        val ocrPlateDist = FtsFuzzyAlgorithms.ocrWeightedDamerauDistance("mh12dei433", "mh12de1433")
        assertTrue("Expected OCR lookalike distance ~0.25, got $ocrPlateDist", ocrPlateDist <= 0.30)

        val ocrPanDist = FtsFuzzyAlgorithms.ocrWeightedDamerauDistance("a8cpki234r", "abcpk1234r")
        assertTrue("Expected dual OCR lookalike distance ~0.50, got $ocrPanDist", ocrPanDist <= 0.55)

        val transposeIdDist = FtsFuzzyAlgorithms.ocrWeightedDamerauDistance("123456789021", "123456789012")
        assertTrue("Expected adjacent transposition distance ~0.85, got $transposeIdDist", transposeIdDist in 0.80..0.90)

        // Jaro-Winkler handles long multi-syllable names accurately
        val jw = FtsFuzzyAlgorithms.jaroWinklerSimilarity("krishnamurti", "krishnamurthy")
        assertTrue("Expected Jaro-Winkler >= 0.90 for Krishnamurti/Krishnamurthy, got $jw", jw >= 0.90)

        // Indic phonetic encoder collapses aspirated/sibilant/vowel spelling variants
        assertEquals(FtsFuzzyAlgorithms.indicPhoneticKey("Bharat"), FtsFuzzyAlgorithms.indicPhoneticKey("Bhaarat"))
        assertEquals(FtsFuzzyAlgorithms.indicPhoneticKey("Bharat"), FtsFuzzyAlgorithms.indicPhoneticKey("Bharath"))
        assertEquals(FtsFuzzyAlgorithms.indicPhoneticKey("Shweta"), FtsFuzzyAlgorithms.indicPhoneticKey("Sweta"))
        assertEquals(FtsFuzzyAlgorithms.indicPhoneticKey("Abhishek"), FtsFuzzyAlgorithms.indicPhoneticKey("Abishek"))
        assertEquals(FtsFuzzyAlgorithms.indicPhoneticKey("Raghav"), FtsFuzzyAlgorithms.indicPhoneticKey("Ragav"))

        // Short 4-char lead guard prevents unrelated first-letter word collisions
        assertEquals(MatchTier.NONE, FtsFuzzyAlgorithms.scorePersonTokenMatch("cake", "lake").tier)
        assertEquals(MatchTier.NONE, FtsFuzzyAlgorithms.scorePersonTokenMatch("food", "good").tier)
        assertNotEquals(MatchTier.NONE, FtsFuzzyAlgorithms.scorePersonTokenMatch("amti", "amit").tier)

        // N-grams include boundary-padded person trigrams and ID trailing-4 suffix tokens
        val pNgrams = FtsFuzzyAlgorithms.personNgramTokens("Bharat")
        assertTrue(pNgrams.contains("ng0bh"))
        assertTrue(pNgrams.contains("ngbha"))
        assertTrue(pNgrams.contains("ngat0"))

        val idNgrams = FtsFuzzyAlgorithms.idNgramTokens("123456789012")
        assertTrue(idNgrams.contains("ig123"))
        assertTrue(idNgrams.contains("is9012"))
    }

    // =========================================================================
    // 2. Direct SQLite FTS5 media_fuzzy_fts table queries & tier ordering
    // =========================================================================

    @Test
    fun mediaFuzzyFts_personNameTierOrderingAndStrictExactMode() = runBlocking {
        val exactId = insertIndexedMedia(
            hash = "doc_bharat_exact",
            ocrText = "Invitation for Bharat Sharma Family Wedding"
        )
        val phoneticId = insertIndexedMedia(
            hash = "doc_bhaarat_phonetic",
            ocrText = "Guest list: Bhaarat Shrma"
        )
        val longNameId = insertIndexedMedia(
            hash = "doc_krishnamurthy",
            ocrText = "Degree Certificate awarded to Krishnamurthy Iyer"
        )
        insertIndexedMedia(
            hash = "doc_unrelated",
            ocrText = "Grocery receipt apples bananas milk"
        )

        assertEquals(1, repository.ftsManager.countFuzzyRowsForMedia(exactId))
        assertEquals(1, repository.ftsManager.countFuzzyRowsForMedia(phoneticId))

        // Unquoted query: exact match ranks ahead of phonetic/fuzzy match
        val hits = repository.ftsManager.searchFuzzyPersonNames(
            rawNameTerms = listOf("Bharat", "Sharma"),
            strictExact = false
        )
        assertTrue("Expected both exact and phonetic docs, got $hits", hits.size >= 2)
        assertEquals(exactId, hits.first().mediaId)
        assertEquals(MatchTier.EXACT, hits.first().tier)
        val phoneticHit = hits.firstOrNull { it.mediaId == phoneticId }
        assertTrue("Expected phonetic/fuzzy match for Bhaarat Shrma", phoneticHit != null && phoneticHit.tier != MatchTier.EXACT)

        // Strict exact mode rejects fuzzy variant
        val strictHits = repository.ftsManager.searchFuzzyPersonNames(
            rawNameTerms = listOf("Bharat", "Sharma"),
            strictExact = true
        )
        assertEquals(listOf(exactId), strictHits.map { it.mediaId })

        // Long multi-syllable Jaro-Winkler lookup via trigrams in SQLite FTS5
        val jwHits = repository.ftsManager.searchFuzzyPersonNames(
            rawNameTerms = listOf("Krishnamurti"),
            strictExact = false
        )
        assertEquals(listOf(longNameId), jwHits.map { it.mediaId })

        val strictJwHits = repository.ftsManager.searchFuzzyPersonNames(
            rawNameTerms = listOf("Krishnamurti"),
            strictExact = true
        )
        assertTrue("Strict exact must reject Krishnamurti -> Krishnamurthy", strictJwHits.isEmpty())

        // Delete removes both media_fts and media_fuzzy_fts atomically
        repository.ftsManager.deleteAllForMedia(db.openHelper.writableDatabase, exactId)
        assertEquals(0, repository.ftsManager.countRowsForMedia(exactId))
        assertEquals(0, repository.ftsManager.countFuzzyRowsForMedia(exactId))
    }

    @Test
    fun mediaFuzzyFts_identifierTierOrderingSuffixAndStrictExact() = runBlocking {
        val exactAadhaar = insertIndexedMedia(
            hash = "id_aadhaar_exact",
            ocrText = "Government of India Aadhaar No: 1234 5678 9012"
        )
        val transposedAadhaar = insertIndexedMedia(
            hash = "id_aadhaar_transposed",
            ocrText = "Aadhaar copy 1234 5678 9021"
        )
        val exactPlate = insertIndexedMedia(
            hash = "id_plate_exact",
            ocrText = "Parking slip MH 12 DE 1433"
        )
        val ocrPlate = insertIndexedMedia(
            hash = "id_plate_ocr",
            ocrText = "Toll receipt MH 12 DE I433"
        )
        val exactPan = insertIndexedMedia(
            hash = "id_pan_exact",
            ocrText = "Income Tax Department PAN ABCPK1234R"
        )
        val ocrPan = insertIndexedMedia(
            hash = "id_pan_ocr",
            ocrText = "Scanned PAN card A8CPKI234R"
        )

        // Exact Aadhaar ranks #1 (EXACT), transposed ranks #2 (FUZZY_EDIT)
        val aadhaarHits = repository.ftsManager.searchFuzzyIdentifiers(
            rawCodes = listOf("1234 5678 9012"),
            strictExact = false
        )
        assertEquals(exactAadhaar, aadhaarHits.first().mediaId)
        assertEquals(MatchTier.EXACT, aadhaarHits.first().tier)
        assertTrue(aadhaarHits.any { it.mediaId == transposedAadhaar && it.tier == MatchTier.FUZZY_EDIT })

        // Partial suffix search ("5678 9012") retrieves exact Aadhaar via id_ngram_tokens/ids4_9012
        val suffixHits = repository.ftsManager.searchFuzzyIdentifiers(
            rawCodes = listOf("5678 9012"),
            strictExact = false
        )
        assertEquals(exactAadhaar, suffixHits.first().mediaId)
        assertEquals(MatchTier.EXACT, suffixHits.first().tier)

        // Vehicle plate: exact MH 12 DE 1433 ranks #1 (EXACT), OCR MH 12 DE I433 ranks #2 (PHONETIC_OR_OCR_NEAR)
        val plateHits = repository.ftsManager.searchFuzzyIdentifiers(
            rawCodes = listOf("MH 12 DE 1433"),
            strictExact = false
        )
        assertEquals(exactPlate, plateHits.first().mediaId)
        assertEquals(MatchTier.EXACT, plateHits.first().tier)
        assertTrue(plateHits.any { it.mediaId == ocrPlate && it.tier == MatchTier.PHONETIC_OR_OCR_NEAR })

        // PAN card: exact ABCPK1234R ranks #1, OCR lookalike A8CPKI234R ranks #2 (PHONETIC_OR_OCR_NEAR)
        val panHits = repository.ftsManager.searchFuzzyIdentifiers(
            rawCodes = listOf("ABCPK1234R"),
            strictExact = false
        )
        assertEquals(exactPan, panHits.first().mediaId)
        assertEquals(MatchTier.EXACT, panHits.first().tier)
        assertTrue(panHits.any { it.mediaId == ocrPan && it.tier == MatchTier.PHONETIC_OR_OCR_NEAR })

        // Strict exact rejects OCR lookalikes & transpositions
        val strictPlate = repository.ftsManager.searchFuzzyIdentifiers(
            rawCodes = listOf("MH 12 DE 1433"),
            strictExact = true
        )
        assertEquals(listOf(exactPlate), strictPlate.map { it.mediaId })

        val strictAadhaar = repository.ftsManager.searchFuzzyIdentifiers(
            rawCodes = listOf("1234 5678 9012"),
            strictExact = true
        )
        assertEquals(listOf(exactAadhaar), strictAadhaar.map { it.mediaId })
    }

    // =========================================================================
    // 3. End-to-End HybridRanker + QueryParser: Exact & Fuzzy Person Names
    // =========================================================================

    @Test
    fun hybridRanker_exactAndFuzzyPersonNamesAcrossFacesAndOcrDocuments() = runBlocking {
        val bharatId = db.galleryDao().insertPerson(
            PersonEntity(
                personUuid = "p_bharat",
                displayName = "Bharat Sharma",
                aliasesJson = """["Bharat","Bharath"]""",
                updatedAt = "2025-02-10T10:00:00Z"
            )
        )
        val bharatPerson = db.galleryDao().getPersonById(bharatId)!!

        val facePhotoId = insertIndexedMedia(
            hash = "bharat_face_photo",
            sceneDescription = "Portrait outdoors smiling",
            peopleNames = listOf(bharatPerson)
        )
        val ocrDocNoFaceId = insertIndexedMedia(
            hash = "bharat_ocr_certificate",
            ocrText = "Award Certificate presented to Bharat Sharma"
        )
        val untaggedLongNameDocId = insertIndexedMedia(
            hash = "krishnamurthy_doc",
            ocrText = "Official Transcript: Krishnamurthy Subramanian"
        )
        val untaggedIndicDocId = insertIndexedMedia(
            hash = "shweta_abhishek_card",
            ocrText = "Wedding Invite: Shweta weds Abhishek"
        )

        // 1. Exact known person query keeps fast metadata path, face photo in exactResults, OCR doc in relatedResults
        val exactPersonResp = ranker.search("Bharat Sharma")
        assertTrue(exactPersonResp.usedFastMetadataPath)
        assertTrue(exactPersonResp.exactResults.any { it.timelineItem.item?.id == facePhotoId })
        assertTrue(
            "Expected non-face OCR document mentioning Bharat Sharma in relatedResults",
            exactPersonResp.relatedResults.any { it.timelineItem.item?.id == ocrDocNoFaceId }
        )

        // 2. Transposed person name ("Bahrat Shrma") resolves known person via upgraded Damerau-Levenshtein QueryParser
        val transposedPersonResp = ranker.search("Bahrat Shrma")
        assertTrue(
            "Expected transposed 'Bahrat Shrma' to match Bharat Sharma face photo",
            transposedPersonResp.allResults.any { it.timelineItem.item?.id == facePhotoId }
        )

        // 3. Untagged OCR-only long name: exact -> exactResults, Jaro-Winkler fuzzy -> relatedResults, strict quoted -> empty
        val exactLongResp = ranker.search("Krishnamurthy")
        assertTrue(exactLongResp.exactResults.any { it.timelineItem.item?.id == untaggedLongNameDocId })

        val fuzzyLongResp = ranker.search("Krishnamurti")
        assertTrue(
            "Expected Jaro-Winkler FTS5 fuzzy match for 'Krishnamurti' -> 'Krishnamurthy'",
            fuzzyLongResp.relatedResults.any { it.timelineItem.item?.id == untaggedLongNameDocId }
        )
        assertTrue(
            "Fuzzy person typo should not pollute exactResults",
            fuzzyLongResp.exactResults.none { it.timelineItem.item?.id == untaggedLongNameDocId }
        )

        val strictQuotedLongResp = ranker.search("\"Krishnamurti\"")
        assertTrue("Strict quoted exact mode must reject fuzzy 'Krishnamurti'", strictQuotedLongResp.allResults.isEmpty())

        // 4. Untagged OCR-only Indic phonetic names: "Sweta" -> "Shweta", "Abishek" -> "Abhishek"
        val swetaResp = ranker.search("Sweta")
        assertTrue(
            "Expected Indic phonetic FTS5 hit for 'Sweta' -> 'Shweta'",
            swetaResp.relatedResults.any { it.timelineItem.item?.id == untaggedIndicDocId }
        )
        val abishekResp = ranker.search("Abishek")
        assertTrue(
            "Expected Indic phonetic FTS5 hit for 'Abishek' -> 'Abhishek'",
            abishekResp.relatedResults.any { it.timelineItem.item?.id == untaggedIndicDocId }
        )
        val strictSwetaResp = ranker.search("\"Sweta\"")
        assertTrue("Strict quoted '\"Sweta\"' must return 0 fuzzy hits", strictSwetaResp.allResults.isEmpty())
    }

    // =========================================================================
    // 4. End-to-End HybridRanker: Exact, OCR-Confusable, Transposed & Suffix IDs
    // =========================================================================

    @Test
    fun hybridRanker_exactAndFuzzyIdNumberSearchesWithStrictQuotedMode() = runBlocking {
        val aadhaarExactId = insertIndexedMedia(
            hash = "aadhaar_9012",
            ocrText = "UIDAI Aadhaar Number 1234 5678 9012"
        )
        val aadhaarTransposedId = insertIndexedMedia(
            hash = "aadhaar_9021",
            ocrText = "UIDAI Aadhaar Number 1234 5678 9021"
        )
        val panExactId = insertIndexedMedia(
            hash = "pan_exact",
            ocrText = "Permanent Account Number ABCPK1234R"
        )
        val plateExactId = insertIndexedMedia(
            hash = "plate_1433",
            ocrText = "Vehicle RC MH 12 DE 1433"
        )
        val invoiceExactId = insertIndexedMedia(
            hash = "invoice_8841",
            ocrText = "Tax Invoice INV-2024-8841 Total Rs 4500"
        )

        // Confirm vehicle plate OCR lookalike is properly classified as an identifier query
        val plateLookalikeAnalysis = IdentifierQueryClassifier.analyze("MH 12 DE I433")
        assertTrue("Expected MH 12 DE I433 to be classified as identifier", plateLookalikeAnalysis.identifierTokens.contains("mh12dei433"))

        // 1. Exact Aadhaar -> exactResults #1; transposed copy -> relatedResults
        val aadhaarResp = ranker.search("1234 5678 9012")
        assertEquals(aadhaarExactId, aadhaarResp.exactResults.firstOrNull()?.timelineItem?.item?.id)
        assertTrue(
            "Expected transposed Aadhaar card in relatedResults",
            aadhaarResp.relatedResults.any { it.timelineItem.item?.id == aadhaarTransposedId }
        )

        // 2. 2-edit typo on 12-digit Aadhaar ("1234 5678 9099") -> relatedResults
        val twoEditResp = ranker.search("1234 5678 9099")
        assertTrue(
            "Expected 2-edit typo on 12-digit Aadhaar to surface in relatedResults",
            twoEditResp.relatedResults.any { it.timelineItem.item?.id == aadhaarExactId }
        )
        assertTrue(twoEditResp.exactResults.isEmpty())

        // 3. Partial suffix search ("5678 9012") -> exactResults via FTS5 id_ngram_tokens
        val suffixResp = ranker.search("5678 9012")
        assertEquals(aadhaarExactId, suffixResp.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // 4. OCR lookalike PAN ("A8CPKI234R") -> relatedResults matching ABCPK1234R
        val panFuzzyResp = ranker.search("A8CPKI234R")
        assertTrue(
            "Expected OCR lookalike PAN 'A8CPKI234R' to find 'ABCPK1234R'",
            panFuzzyResp.relatedResults.any { it.timelineItem.item?.id == panExactId }
        )
        assertTrue(panFuzzyResp.exactResults.isEmpty())

        // 5. OCR lookalike Vehicle Plate ("MH 12 DE I433") -> relatedResults matching MH 12 DE 1433
        val plateFuzzyResp = ranker.search("MH 12 DE I433")
        assertTrue(
            "Expected OCR lookalike plate 'MH 12 DE I433' to find 'MH 12 DE 1433'",
            plateFuzzyResp.relatedResults.any { it.timelineItem.item?.id == plateExactId }
        )
        assertTrue(plateFuzzyResp.exactResults.isEmpty())

        // 6. Exact & 1-char typo Invoice ("INV-2024-8841" vs "INV-2024-8842")
        val invoiceExactResp = ranker.search("INV-2024-8841")
        assertEquals(invoiceExactId, invoiceExactResp.exactResults.firstOrNull()?.timelineItem?.item?.id)

        val invoiceTypoResp = ranker.search("INV-2024-8842")
        assertTrue(
            "Expected 1-char invoice typo to surface in relatedResults",
            invoiceTypoResp.relatedResults.any { it.timelineItem.item?.id == invoiceExactId }
        )

        // 7. Strict quoted mode disables all fuzzy/OCR near matches
        assertTrue(ranker.search("\"MH 12 DE I433\"").allResults.isEmpty())
        assertTrue(ranker.search("\"A8CPKI234R\"").allResults.isEmpty())
        assertTrue(ranker.search("\"INV-2024-8842\"").allResults.isEmpty())
        val strictExactPlate = ranker.search("\"MH 12 DE 1433\"")
        assertEquals(listOf(plateExactId), strictExactPlate.exactResults.mapNotNull { it.timelineItem.item?.id })
        assertTrue(strictExactPlate.relatedResults.isEmpty())
    }

    // =========================================================================
    // 5. FTS4 Fallback Parity (devices without SQLite ENABLE_FTS5)
    // =========================================================================

    @Test
    fun mediaFuzzyFts_fts4FallbackParityWorksWithoutErrors() = runBlocking {
        // Simulate an Android SQLite build without ENABLE_FTS5
        val sqlDb = db.openHelper.writableDatabase
        sqlDb.execSQL("DROP TABLE IF EXISTS media_fuzzy_fts")
        db.isFuzzyFts5Supported = false
        sqlDb.execSQL(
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
                tokenize=unicode61
            )
            """.trimIndent()
        )

        val docId = insertIndexedMedia(
            hash = "fts4_fallback_doc",
            ocrText = "Employee Card: Krishnamurthy Nair · ID ABCPK1234R · Vehicle MH 12 DE 1433"
        )
        assertFalse(db.isFuzzyFts5Supported)
        assertEquals(1, repository.ftsManager.countFuzzyRowsForMedia(docId))

        // Direct FTS4 fuzzy queries
        val nameHits = repository.ftsManager.searchFuzzyPersonNames(listOf("Krishnamurti"), strictExact = false)
        assertEquals(listOf(docId), nameHits.map { it.mediaId })

        val idHits = repository.ftsManager.searchFuzzyIdentifiers(listOf("A8CPKI234R"), strictExact = false)
        assertEquals(listOf(docId), idHits.map { it.mediaId })

        // End-to-end HybridRanker under FTS4 fallback
        val rankerNameResp = ranker.search("Krishnamurti")
        assertTrue(rankerNameResp.relatedResults.any { it.timelineItem.item?.id == docId })

        val rankerPlateResp = ranker.search("MH 12 DE I433")
        assertTrue(rankerPlateResp.relatedResults.any { it.timelineItem.item?.id == docId })
    }
}
