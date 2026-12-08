package com.example

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.search.HybridRanker
import com.example.sync.PcDeltaCommitter
import com.example.ui.GalleryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phone200CorpusEndToEndTest {

    private lateinit var context: Application
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository

    private val bundleFile = File(
        """C:\Users\ak612\.gemini\antigravity\brain\3f06dedc-92e1-4f85-ac5d-c55944aec3e0\scratch\pc_sim_results_200\deltas_bundle.json"""
    )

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
    fun full200MediaPcSync_personNaming_andDiverseHumanPersonaSearches() = runBlocking {
        Assume.assumeTrue("200-media PC deltas_bundle.json not present yet", bundleFile.isFile)

        val root = JSONObject(bundleFile.readText(Charsets.UTF_8))
        val imagesArr = root.getJSONArray("images")
        val videosArr = root.getJSONArray("videos")
        val deltasArr = root.getJSONArray("deltas")
        val totalAvailable = imagesArr.length() + videosArr.length()
        assertTrue("Expected >=100 images in manifest, got ${imagesArr.length()}", imagesArr.length() >= 100)
        assertTrue("Expected >=40 videos in manifest, got ${videosArr.length()}", videosArr.length() >= 40)

        val now = repository.nowUtcIso()
        val pcId = "pc_sim_200"
        val deviceId = "phone_sim_200"
        repository.dao.upsertPairedPc(
            PairedPcEntity(
                pcId = pcId,
                pcName = "Home PC Sim 200",
                hostHint = "127.0.0.1",
                port = 8765,
                tlsSha256 = "0".repeat(64),
                sessionToken = "tok_sim",
                lastSyncUtc = now
            )
        )

        val captureDates = listOf(
            "2024-01-15" to "2024-01-15T11:30:00Z",
            "2024-07-10" to "2024-07-10T18:15:00Z",
            "2024-12-20" to "2024-12-20T13:00:00Z",
            "2025-05-03" to "2025-05-03T16:45:00Z"
        )

        suspend fun registerCorpusArray(arr: org.json.JSONArray, mediaType: String, album: String) {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val sha = obj.getString("sha256")
                val fileName = File(obj.getString("local_path")).name
                val (dateOnly, capturedAt) = captureDates[i % captureDates.size]
                val mediaId = repository.dao.insertMediaItem(
                    MediaItemEntity(
                        fileHash = sha,
                        mediaType = mediaType,
                        capturedAtUtc = capturedAt,
                        captureDateOnly = dateOnly,
                        captureTimeSource = "exif",
                        pcAnalysisState = "pending",
                        updatedAt = now
                    )
                )
                repository.dao.upsertMediaCopy(
                    MediaCopyEntity(
                        mobileUri = "content://media/external/$mediaType/$i/$fileName",
                        mediaId = mediaId,
                        displayName = fileName,
                        album = album,
                        volumeName = "external_primary",
                        bucketId = "bucket_$mediaType",
                        accessible = true,
                        copyRemovalState = "active"
                    )
                )
            }
        }

        registerCorpusArray(imagesArr, "image", "InternetTest")
        registerCorpusArray(videosArr, "video", "InternetVideos")

        val committer = PcDeltaCommitter(repository)
        var committedTotal = 0
        var committedFailed = 0
        for (dIdx in 0 until deltasArr.length()) {
            val dWrap = deltasArr.getJSONObject(dIdx)
            val batchId = dWrap.getString("batch_id")
            val delta = dWrap.getJSONObject("delta")
            val res = committer.commitDeltaAtomically(
                batchId = batchId,
                deviceId = deviceId,
                pcId = pcId,
                deltaDigest = "digest_$batchId",
                deltaJson = delta
            )
            committedTotal += res.totalProcessed
            committedFailed += res.failedCount
        }

        assertEquals("Expected all $totalAvailable items processed via PcDeltaCommitter", totalAvailable, committedTotal)
        assertEquals("Expected 0 failed items in commit", 0, committedFailed)

        val allItems = repository.dao.getAllMediaItems()
        assertEquals(totalAvailable, allItems.size)
        val withCaptions = allItems.count { it.sceneDescription.isNotBlank() }
        val withOcr = allItems.count { it.ocrText.isNotBlank() }
        val embeddedIds = repository.dao.getCompatibleEmbeddingMediaIdsForRevisions(
            EmbeddingGemmaEngine.MODEL_ID,
            EmbeddingGemmaEngine.COMPATIBLE_REVISIONS
        )
        assertTrue("Expected >=90% items to have captions, got $withCaptions/$totalAvailable", withCaptions >= (totalAvailable * 9) / 10)
        assertTrue("Expected OCR hits in internet corpus, got $withOcr", withOcr >= 15)
        assertTrue("Expected >=95% items with 768D embeddings, got ${embeddedIds.size}/$totalAvailable", embeddedIds.size >= (totalAvailable * 95) / 100)

        // Name discovered PC character clusters ("also name charcher in those to test that also")
        val links = repository.dao.getAllPcPersonLinksForPc(pcId)
            .filter { it.observationCount > 0 }
        assertTrue("Expected real discovered person clusters across corpus, got ${links.size}", links.size >= 3)

        val allFaces = repository.dao.getFacesForPc(pcId)
        val itemTypeById = allItems.associate { it.id to it.mediaType }
        val photoLinks = links.filter { link ->
            allFaces.any { f -> f.pcPersonId == link.pcPersonId && itemTypeById[f.mediaId] == "image" }
        }.sortedByDescending { link ->
            allFaces.count { f -> f.pcPersonId == link.pcPersonId && itemTypeById[f.mediaId] == "image" }
        }
        val videoLinks = links.filter { link ->
            allFaces.any { f -> f.pcPersonId == link.pcPersonId && itemTypeById[f.mediaId] == "video" }
        }.sortedByDescending { it.observationCount }
        assertTrue("Expected image face clusters, got ${photoLinks.size}", photoLinks.size >= 2)
        assertTrue("Expected video face clusters, got ${videoLinks.size}", videoLinks.isNotEmpty())

        val selectedClusters = linkedMapOf<String, Triple<String, String, Boolean>>()
        selectedClusters[photoLinks[0].pcPersonId] = Triple("Rahul", "me", true)
        selectedClusters[photoLinks[1].pcPersonId] = Triple("Priya", "sister", false)
        videoLinks.firstOrNull { it.pcPersonId !in selectedClusters }?.let {
            selectedClusters[it.pcPersonId] = Triple("Grandpa", "grandfather", false)
        }
        photoLinks.drop(2).firstOrNull { it.pcPersonId !in selectedClusters }?.let {
            selectedClusters[it.pcPersonId] = Triple("Mom", "mother", false)
        }

        val namedPeople = mutableListOf<Pair<String, String>>()
        for ((pcPersonId, info) in selectedClusters) {
            val (name, rel, isSelf) = info
            repository.namePcPersonGroup(
                pcId = pcId,
                pcPersonId = pcPersonId,
                displayName = name,
                relationship = rel,
                isSelf = isSelf
            )
            namedPeople.add(pcPersonId to name)
        }

        val ranker = HybridRanker(repository)

        // Persona 1: Casual self query & named character search ("me", "Rahul", "Priya", "my sister", "Grandpa videos")
        val meSearch = ranker.search("eg Rahul pictures etc etc")
        assertTrue(
            "Expected named self cluster Rahul to return matches, got ${meSearch.allResults.size}",
            meSearch.exactResults.isNotEmpty()
        )
        val pronounMe = ranker.search("pics of me")
        assertTrue(
            "Expected 'me' to resolve to Rahul (isSelf=true), got ${pronounMe.exactResults.size}",
            pronounMe.exactResults.isNotEmpty()
        )
        val sisterSearch = ranker.search("OMG where is my sister Priyaaa?!!")
        assertTrue(
            "Expected relationship + elongated name 'sister Priyaaa' to find Priya, got ${sisterSearch.allResults.size}",
            sisterSearch.allResults.isNotEmpty()
        )
        val politeShowMeSister = ranker.search("show me Priya")
        assertTrue(
            "Polite imperative 'show me Priya' must find Priya even when 'me' is Rahul (isSelf=true), got ${politeShowMeSister.allResults.size}",
            politeShowMeSister.allResults.isNotEmpty()
        )
        if (selectedClusters.values.any { it.first == "Grandpa" }) {
            val grandpaVideos = ranker.search("Grandpa videos")
            assertTrue(
                "Named video character 'Grandpa videos' should return Grandpa videos, got ${grandpaVideos.allResults.size}",
                grandpaVideos.exactResults.any { it.timelineItem.item?.mediaType == "video" }
            )
        }

        // Persona 2: Low-tech elderly simple 1-word query + mild typo against real captions
        val allCaptionTokens = allItems
            .flatMap { it.sceneDescription.lowercase().split(Regex("[^a-z]+")) }
            .filter { it.length >= 6 }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key }
        assertTrue("Expected rich caption vocabulary across 200 items", allCaptionTokens.isNotEmpty())
        val topWord = allCaptionTokens.first()
        val simpleRes = ranker.search(topWord)
        assertTrue("Simple query '$topWord' should return exact matches", simpleRes.exactResults.isNotEmpty())

        // Swap two middle characters to simulate an elderly/hurried typing mistake on >=6-char real word
        val typoWord = topWord.substring(0, 2) + topWord[3] + topWord[2] + topWord.substring(4)
        val typoRes = ranker.search(typoWord)
        assertTrue(
            "Typo query '$typoWord' (for '$topWord') should recover results",
            typoRes.allResults.isNotEmpty()
        )

        // Persona 3: Over-excited teenager (ALL CAPS + stretched vowels + punctuation + slang)
        val stretched = Regex("[aeiou]").find(topWord)?.let { m ->
            topWord.replaceRange(m.range, m.value.repeat(3))
        } ?: topWord
        val excitedQuery = "OMG WOOOWW show me ${stretched.uppercase()} pics right now!!!"
        val excitedRes = ranker.search(excitedQuery)
        assertTrue(
            "Excited stretched query '$excitedQuery' should find matches",
            excitedRes.allResults.isNotEmpty()
        )

        // Persona 4: Document / Receipt / ID Hunter (real >=5 digit OCR token vs nonexistent numeric ID)
        val numericOcrMatch = allItems.firstNotNullOfOrNull { item ->
            Regex("""\b\d{5,}\b""").find(item.ocrText)?.value?.let { code -> item to code }
        }
        if (numericOcrMatch != null) {
            val (expectedItem, realCode) = numericOcrMatch
            val idHit = ranker.search(realCode)
            assertTrue(
                "Real OCR numeric ID '$realCode' should return exact hit ${expectedItem.fileHash}",
                idHit.exactResults.any { it.timelineItem.item?.fileHash == expectedItem.fileHash }
            )
        }
        val bogusNumeric = ranker.search("998877665544")
        assertTrue(
            "Unseen numeric ID must NOT return bogus Visual match fallback, got ${bogusNumeric.allResults.size}",
            bogusNumeric.allResults.isEmpty()
        )

        // Persona 5: Video speech/caption moment hunter
        val videoItemWithContent = allItems.firstOrNull {
            it.mediaType == "video" && (it.sceneDescription.length > 20 || it.ocrText.length > 10)
        }
        assertNotNull("Expected processed videos with rich content", videoItemWithContent)
        val videoWords = (videoItemWithContent!!.sceneDescription + " " + videoItemWithContent.ocrText)
            .lowercase()
            .split(Regex("[^a-z]+"))
            .filter { it.length >= 6 }
            .distinct()
        if (videoWords.isNotEmpty()) {
            val vidQuery = "video ${videoWords.first()}"
            val vidRes = ranker.search(vidQuery)
            assertTrue(
                "Video query '$vidQuery' should return video matches",
                vidRes.allResults.any { it.timelineItem.item?.mediaType == "video" }
            )
        }

        // Persona 6: End-to-end ViewModel UI state test against persistent Room DB
        val vm = GalleryViewModel(context)
        try {
            withContext(Dispatchers.IO) { vm.database.clearAllTables() }
            // Seed paired PC + top item into VM DB and submit search through ViewModel
            val seededId = vm.repository.dao.insertMediaItem(
                MediaItemEntity(
                    fileHash = "vm_picnic_test",
                    mediaType = "image",
                    capturedAtUtc = "2024-12-20T13:00:00Z",
                    captureDateOnly = "2024-12-20",
                    captureTimeSource = "exif",
                    sceneDescription = "Family picnic in snow during winter eating roasted chicken meal",
                    visualLabels = "picnic, chicken, winter",
                    pcAnalysisState = "ready",
                    updatedAt = now
                )
            )
            vm.repository.dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/image/vm_picnic.jpg",
                    mediaId = seededId,
                    displayName = "picnic_winter.jpg",
                    album = "Camera",
                    volumeName = "external_primary",
                    bucketId = "cam",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            val selfPersonId = vm.repository.dao.insertPerson(
                com.example.data.db.PersonEntity(
                    personUuid = "vm-self-rahul",
                    displayName = "Rahul",
                    relationship = "me",
                    isSelf = true,
                    updatedAt = now
                )
            )
            vm.repository.dao.insertFace(
                com.example.data.db.FaceEntity(
                    faceUuid = "vm-face-1",
                    mediaId = seededId,
                    personId = selfPersonId,
                    bboxNormJson = "[0.1,0.1,0.4,0.5]",
                    confidence = 0.95f,
                    reviewState = "confirmed"
                )
            )
            vm.repository.rebuildFtsForMedia(seededId)
            vm.submitSearchQuery("eg me doing picnic and eating chicken in winter etc etc")
            for (step in 0..40) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (vm.searchResponse.value != null) break
                delay(50)
            }
            val uiResp = vm.searchResponse.value
            assertNotNull("GalleryViewModel searchResponse should populate", uiResp)
            assertTrue(
                "GalleryViewModel search should return vm_picnic_test",
                uiResp!!.exactResults.any { it.timelineItem.item?.fileHash == "vm_picnic_test" }
            )
            assertFalse(vm.isSearching.value)
        } finally {
            withContext(Dispatchers.IO) { vm.database.clearAllTables() }
        }
    }
}
