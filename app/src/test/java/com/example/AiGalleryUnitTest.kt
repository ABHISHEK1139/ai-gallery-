package com.example

import com.example.ai.EmbeddingGemmaEngine
import com.example.ai.OnDeviceAnalyzer
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.prefs.OperatingMode
import com.example.domain.LibraryQualityCounts
import com.example.domain.NetworkStatus
import com.example.domain.SettingsConflictGuard
import com.example.domain.SolarCalculator
import com.example.search.QueryParser
import com.example.sync.PcSyncClient
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiGalleryUnitTest {

    private val parser = QueryParser()

    private fun samplePeople(): List<PersonEntity> = listOf(
        PersonEntity(
            id = 1L,
            personUuid = "uuid-me",
            displayName = "Aarav",
            relationship = "me",
            isSelf = true,
            aliasesJson = """["me","myself","main"]""",
            updatedAt = "2026-01-01T00:00:00Z"
        ),
        PersonEntity(
            id = 2L,
            personUuid = "uuid-sis-1",
            displayName = "Ananya",
            relationship = "sister",
            aliasesJson = """["sister","sis","didi","दीदी"]""",
            updatedAt = "2026-01-01T00:00:00Z"
        ),
        PersonEntity(
            id = 3L,
            personUuid = "uuid-sis-2",
            displayName = "Riya",
            relationship = "sister",
            aliasesJson = """["sister","sis","didi","दीदी"]""",
            updatedAt = "2026-01-01T00:00:00Z"
        ),
        PersonEntity(
            id = 4L,
            personUuid = "uuid-bro",
            displayName = "Rohan",
            relationship = "brother",
            aliasesJson = """["brother","bhaiya","bhai","भैया"]""",
            updatedAt = "2026-01-01T00:00:00Z"
        ),
        PersonEntity(
            id = 5L,
            personUuid = "uuid-friend",
            displayName = "Kabir",
            relationship = "friend",
            aliasesJson = """["friend","dost"]""",
            updatedAt = "2026-01-01T00:00:00Z"
        )
    )

    @Test
    fun parseHinglishComplexQueryWithTwoSistersAndNight() {
        val parsed = parser.parse(
            rawQuery = "me with didi in Ayodhya on boat at raat",
            people = samplePeople(),
            knownPlaces = listOf("Ayodhya", "Jaipur")
        )
        assertEquals(2, parsed.personSlots.size)
        val sisterSlot = parsed.personSlots.first { it.matchedPersonIds.contains(2L) }
        assertTrue(sisterSlot.isAmbiguousGroup)
        assertEquals(setOf(2L, 3L), sisterSlot.matchedPersonIds)
        assertEquals("Ayodhya", parsed.placeFilter)
        assertTrue("night" in parsed.solarPhases)
        assertTrue(parsed.semanticTerms.any { it.equals("boat", ignoreCase = true) })
    }

    @Test
    fun parseDevanagariQueryAndGiftingActionExpansion() {
        val parsed = parser.parse(
            rawQuery = "दीदी gifting a book",
            people = samplePeople(),
            knownPlaces = listOf("Ayodhya")
        )
        assertEquals(1, parsed.personSlots.size)
        assertEquals(setOf(2L, 3L), parsed.personSlots.first().matchedPersonIds)
        assertTrue("giving" in parsed.expandedActionHints)
        assertTrue("handing" in parsed.expandedActionHints)
        assertTrue(parsed.semanticTerms.any { it.equals("book", ignoreCase = true) })
    }

    @Test
    fun voiceMishearingProducesNonSilentDidYouMeanChip() {
        val parsed = parser.parse(
            rawQuery = "me with Cab here in Ayodhya",
            people = samplePeople(),
            knownPlaces = listOf("Ayodhya")
        )
        assertEquals("me with Cab here in Ayodhya", parsed.rawQuery)
        assertTrue(parsed.suggestions.any { it.suggestedText.equals("Kabir", ignoreCase = true) })
    }

    @Test
    fun whatsappFilenameIsStrictlyDateOnlyNeverMidnightNight() {
        val parsed = SolarCalculator.parseFilenameDateFallback("IMG-20241114-WA0003.jpg")
        assertNotNull(parsed)
        assertEquals("2024-11-14", parsed!!.captureDateOnly)
        assertNull(parsed.capturedAtUtc)
        assertEquals("filename_date_only", parsed.source)

        val solar = SolarCalculator.classifyFromUtcAndCoords(parsed.capturedAtUtc, 26.7922, 82.1998)
        assertEquals("unknown", solar.phase)
    }

    @Test
    fun noaaSolarClassificationDistinguishesAyodhyaNoonAndMidnight() {
        // Ayodhya 26.7922 N, 82.1998 E: 06:30 UTC is ~12:00 IST (noon -> day)
        val noon = SolarCalculator.classifyFromUtcAndCoords("2024-11-14T06:30:00Z", 26.7922, 82.1998)
        assertEquals("day", noon.phase)
        assertTrue((noon.elevationDeg ?: 0.0) > 30.0)

        // 18:00 UTC is ~23:30 IST (late night -> night)
        val night = SolarCalculator.classifyFromUtcAndCoords("2024-11-14T18:00:00Z", 26.7922, 82.1998)
        assertEquals("night", night.phase)
        assertTrue((night.elevationDeg ?: 0.0) < -18.0)
    }

    @Test
    fun personRejectionsAlwaysCanonicalOrder() {
        val r1 = PersonRejectionEntity.canonical("uuid-z", "uuid-a", "2026-01-01T00:00:00Z")
        val r2 = PersonRejectionEntity.canonical("uuid-a", "uuid-z", "2026-01-01T00:00:00Z")
        assertEquals("uuid-a", r1.personAUuid)
        assertEquals("uuid-z", r1.personBUuid)
        assertEquals(r1.personAUuid, r2.personAUuid)
        assertEquals(r1.personBUuid, r2.personBUuid)
    }

    @Test
    fun pinSasCodeIsDeterministicAndMatchesFormat() {
        val sas1 = PcSyncClient.computeSasCode("abcdef0123456789abcdef0123456789", "482910")
        val sas2 = PcSyncClient.computeSasCode("ABCDEF0123456789ABCDEF0123456789", "482910")
        val sasDiff = PcSyncClient.computeSasCode("abcdef0123456789abcdef0123456789", "999999")
        assertEquals(sas1, sas2)
        assertTrue(sas1.matches(Regex("""^[0-9A-F]{4}-[0-9A-F]{4}$""")))
        assertFalse(sas1 == sasDiff)
    }

    @Test
    fun embeddingGemma2PromptMrlTruncationAndCrossDimCosine() {
        assertEquals(
            "task: search result | query: Haldiram bill in Jaipur",
            EmbeddingGemmaEngine.formatSearchQueryPrompt("  Haldiram bill in Jaipur ")
        )
        assertEquals(
            "title: Jaipur | text: Haldiram Restaurant GST Total 850",
            EmbeddingGemmaEngine.formatDocumentPrompt("Jaipur", "Haldiram Restaurant GST Total 850")
        )
        assertEquals(
            "title: none | text: family dinner",
            EmbeddingGemmaEngine.formatDocumentPrompt(null, "family dinner")
        )

        val full768 = FloatArray(768) { idx -> if (idx % 3 == 0) 2.0f else 0.5f }
        val mrl256 = EmbeddingGemmaEngine.truncateAndNormalize(full768, 256)
        assertEquals(256, mrl256.size)
        val norm = sqrt(mrl256.sumOf { (it * it).toDouble() })
        assertEquals(1.0, norm, 1e-4)

        val bytes = EmbeddingGemmaEngine.floatArrayToBytes(mrl256)
        val roundTripped = EmbeddingGemmaEngine.bytesToFloatArray(bytes)
        assertEquals(256, roundTripped.size)
        assertEquals(mrl256[0], roundTripped[0], 1e-6f)
        assertEquals(mrl256[255], roundTripped[255], 1e-6f)

        // Cross-dimension MRL cosine (256d phone query vs 768d PC vector sharing same prefix)
        val sim = EmbeddingGemmaEngine.cosineSimilarityMrl(mrl256, full768)
        assertEquals(1.0f, sim, 1e-4f)
    }

    @Test
    fun oldCameraFallbacksParseOcrDateStampAlbumYearAndClockHour() {
        val digicamStamp = SolarCalculator.parseOcrPrintedDateStamp("CANON 14/08/2006")
        assertNotNull(digicamStamp)
        assertEquals("2006-08-14", digicamStamp!!.captureDateOnly)
        assertNull(digicamStamp.capturedAtUtc)
        assertEquals("ocr_datestamp", digicamStamp.source)

        val billDate = SolarCalculator.parseOcrPrintedDateStamp("Invoice Date: 2025-11-09 Total ₹450")
        assertNotNull(billDate)
        assertEquals("2025-11-09", billDate!!.captureDateOnly)
        assertNull(billDate.capturedAtUtc)

        val albumYear = SolarCalculator.parseAlbumYearFallback("Goa Trip 2018")
        assertNotNull(albumYear)
        assertEquals("2018-01-01", albumYear!!.captureDateOnly)
        assertEquals("album_year_approx", albumYear.source)

        val clockNight = SolarCalculator.classifyFromLocalClockHour("2014:07:19 22:35:00")
        assertEquals("night", clockNight.phase)
        assertEquals("exif_clock_fallback", clockNight.source)

        val clockDay = SolarCalculator.classifyFromLocalClockHour("2014:07:19 13:15:00")
        assertEquals("day", clockDay.phase)

        // Date-only strings must NEVER be classified by clock hour
        val dateOnlyUnknown = SolarCalculator.classifyFromLocalClockHour("2014-07-19")
        assertEquals("unknown", dateOnlyUnknown.phase)
    }

    @Test
    fun ocrCategoryTagsDetectBillsRestaurantsTicketsAndMedical() {
        val restaurantBillTags = OnDeviceAnalyzer.detectOcrCategoryTags(
            "Haldiram Sweets & Restaurant | GST Invoice | Total ₹850"
        )
        assertTrue("bill" in restaurantBillTags)
        assertTrue("receipt" in restaurantBillTags)
        assertTrue("restaurant" in restaurantBillTags)
        assertTrue("food" in restaurantBillTags)

        val trainTicketTags = OnDeviceAnalyzer.detectOcrCategoryTags(
            "IRCTC E-Ticket PNR 2847193041 Train No 12419 Seat 42"
        )
        assertTrue("ticket" in trainTicketTags)
        assertTrue("travel" in trainTicketTags)
    }

    @Test
    fun pcScriptGeneratorContainsFamilyWebUiMultiMemberIsolationAnd2026Models() {
        val script = com.example.sync.PcCompanionScriptGenerator.generateRunnablePythonServer()
        assertTrue(script.contains("/sync/handshake"))
        assertTrue(script.contains("/sync/upload-drafts"))
        assertTrue(script.contains("/sync/trigger-upgrade"))
        assertTrue(script.contains("/sync/status"))
        assertTrue(script.contains("/sync/pull-delta"))
        assertTrue(script.contains("/sync/ack"))
        assertTrue(script.contains("google/embeddinggemma-2"))
        assertTrue(script.contains("embeddinggemma-2-multimodal-v1"))
        assertTrue(script.contains("PaddleOCR"))
        assertTrue(script.contains("faster-whisper-large-v3-turbo"))
        // Built-in local Web UI, zero-command bootstrap & strict multi-member family isolation
        assertTrue(script.contains("_bootstrap_self_managed_venv"))
        assertTrue(script.contains("class SelfManagedAiInstaller"))
        assertTrue(script.contains("/api/models/install"))
        assertTrue(script.contains("class FamilyMemberStore"))
        assertTrue(script.contains("verify_batch_owner"))
        assertTrue(script.contains("/api/dashboard"))
        assertTrue(script.contains("/api/members"))
        assertTrue(script.contains("JOB_QUEUE"))
    }

    @Test
    fun officialGoogleModelUrlAllowlistBlocksThirdPartyMirrors() {
        assertTrue(EmbeddingGemmaEngine.isOfficialGoogleModelUrl(EmbeddingGemmaEngine.DEFAULT_OFFICIAL_GOOGLE_URL))
        assertTrue(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://huggingface.co/google/embeddinggemma-2/resolve/main/model.litertlm"))
        assertTrue(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://storage.googleapis.com/ai-edge/embeddinggemma-2.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("http://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/model.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://random-mirror.example.com/embeddinggemma-2.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://huggingface.co/litert-community/embeddinggemma-2-../evil.litertlm"))
    }

    @Test
    fun safFolderScannerRecognizesPhotosAndVideosOnly() {
        assertTrue(com.example.media.SafFolderScanner.isSupportedMedia("image/jpeg", "IMG_001.jpg"))
        assertTrue(com.example.media.SafFolderScanner.isSupportedMedia("video/mp4", "VID_2025.mp4"))
        assertTrue(com.example.media.SafFolderScanner.isSupportedMedia("", "photo.heic"))
        assertFalse(com.example.media.SafFolderScanner.isSupportedMedia("application/pdf", "statement.pdf"))
        assertFalse(com.example.media.SafFolderScanner.isSupportedMedia("text/plain", "notes.txt"))
    }

    @Test
    fun conflictGuardBlocksOnlineDownloadWhenOfflineAndHidesPcInPhoneOnly() {
        val state = SettingsConflictGuard.resolve(
            mode = OperatingMode.PHONE_ONLY,
            network = NetworkStatus(isOnline = false, isUnmeteredWifi = false),
            isOptionalPackInstalled = false,
            isOptionalPackDownloading = false,
            pairedPcs = emptyList()
        )
        assertFalse(state.showPcCompanionSection)
        assertNull(state.pcPausedInPhoneOnlyNotice)
        assertNull(state.pcUnpairedInPcFirstNotice)
        assertFalse(state.canDownloadOptionalPackOnline)
        assertNotNull(state.onlineDownloadBlockedReason)
        assertNull(state.wifiWarningForDownload)
        assertFalse(state.canDeleteOptionalPack)
        assertTrue(state.coreAiAlwaysLockedOn)
    }

    @Test
    fun conflictGuardPausesPairedPcInPhoneOnlyAndWarnsWhenPcFirstIsUnpaired() {
        val samplePc = PairedPcEntity(
            pcId = "pc-1",
            pcName = "Home Workstation",
            hostHint = "192.168.1.42",
            port = 8765,
            tlsSha256 = "abcdef",
            sessionToken = "token"
        )
        val phoneOnlyWithPc = SettingsConflictGuard.resolve(
            mode = OperatingMode.PHONE_ONLY,
            network = NetworkStatus(isOnline = true, isUnmeteredWifi = true),
            isOptionalPackInstalled = true,
            isOptionalPackDownloading = false,
            pairedPcs = listOf(samplePc)
        )
        assertFalse(phoneOnlyWithPc.showPcCompanionSection)
        assertNotNull(phoneOnlyWithPc.pcPausedInPhoneOnlyNotice)
        assertTrue(phoneOnlyWithPc.canDeleteOptionalPack)
        assertFalse(phoneOnlyWithPc.canDownloadOptionalPackOnline)

        val pcFirstUnpaired = SettingsConflictGuard.resolve(
            mode = OperatingMode.PC_ASSISTED,
            network = NetworkStatus(isOnline = true, isUnmeteredWifi = false),
            isOptionalPackInstalled = false,
            isOptionalPackDownloading = false,
            pairedPcs = emptyList()
        )
        assertTrue(pcFirstUnpaired.showPcCompanionSection)
        assertNotNull(pcFirstUnpaired.pcUnpairedInPcFirstNotice)
        assertTrue(pcFirstUnpaired.canDownloadOptionalPackOnline)
        assertNotNull(pcFirstUnpaired.wifiWarningForDownload)
        assertTrue(pcFirstUnpaired.coreAiAlwaysLockedOn)
    }

    @Test
    fun conflictGuardLocksDeleteWhileOptionalPackDownloading() {
        val downloading = SettingsConflictGuard.resolve(
            mode = OperatingMode.HYBRID,
            network = NetworkStatus(isOnline = true, isUnmeteredWifi = true),
            isOptionalPackInstalled = false,
            isOptionalPackDownloading = true,
            pairedPcs = emptyList()
        )
        assertFalse(downloading.canDownloadOptionalPackOnline)
        assertNull(downloading.onlineDownloadBlockedReason)
        assertFalse(downloading.canDeleteOptionalPack)
        assertTrue(downloading.coreAiAlwaysLockedOn)
    }

    @Test
    fun modeTransitionPreservesPcHdWhenSwitchingToPhoneOnlyAndQueuesDraftsWhenSwitchingToPc() {
        val counts = LibraryQualityCounts(
            totalEligible = 15,
            pcHdCount = 8,
            mobileDraftCount = 5,
            pendingCount = 2
        )

        val toPhoneOnly = SettingsConflictGuard.planModeTransition(
            previousMode = OperatingMode.PC_ASSISTED,
            newMode = OperatingMode.PHONE_ONLY,
            counts = counts,
            hasPairedPc = true,
            isOptionalPackInstalled = false
        )
        assertTrue(toPhoneOnly.shouldCancelActivePcSync)
        assertTrue(toPhoneOnly.shouldTriggerLocalPendingIndex)
        assertTrue(toPhoneOnly.bannerMessage.contains("8 PC HD"))
        assertTrue(toPhoneOnly.bannerMessage.contains("never downgraded"))
        assertTrue(toPhoneOnly.bannerMessage.contains("2 pending"))

        val toHybrid = SettingsConflictGuard.planModeTransition(
            previousMode = OperatingMode.PHONE_ONLY,
            newMode = OperatingMode.HYBRID,
            counts = counts,
            hasPairedPc = false,
            isOptionalPackInstalled = true
        )
        assertFalse(toHybrid.shouldCancelActivePcSync)
        assertTrue(toHybrid.shouldTriggerLocalPendingIndex)
        assertTrue(toHybrid.bannerMessage.contains("7 Phone-Draft"))
        assertTrue(toHybrid.bannerMessage.contains("Pair your Home PC"))
    }
}
