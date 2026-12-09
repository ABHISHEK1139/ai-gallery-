package com.example.sync

import androidx.room.withTransaction
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PcTaskHistoryEntity
import com.example.data.db.PersonEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.VideoMomentEntity
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max

/**
 * Atomic Protocol v3 (`pc-stages-v1`) and legacy flat delta committer.
 *
 * Persists all PC-produced outputs in ONE Room transaction:
 * - Captions (`stage_results.captions.captions[]`) -> `MediaItemEntity.sceneDescription` + `visual_scene` video moments
 * - OCR (`stage_results.ocr.ocr[]`) -> `MediaItemEntity.ocrText`
 * - Speech (`stage_results.speech`) -> `speech_utterance` video moments + `transcript_status` (protecting `manual`/`legacy_unknown` captions)
 * - Multi-vector 768D EmbeddingGemma 2 embeddings (`stage_results.embedding.vectors[]`) linked to items & video moments
 * - Full per-item face observations (`item.faces[]` / `stage_results.faces.observations[]`) with immutable `observation_id`,
 *   respecting `manual_lock`, rejected faces, and `PersonRejectionEntity`
 * - Tracked video `appearance_intervals[]` -> `person_appearance` video moments
 * - `people_updates[]` cluster summaries -> `PcPersonLinkEntity`
 * - Accurate per-stage `PcTaskHistoryEntity` and `MediaItemEntity.pcAnalysisState`
 */
internal class PcDeltaCommitter(
    private val repository: GalleryRepository
) {
    suspend fun commitDeltaAtomically(
        batchId: String,
        deviceId: String,
        pcId: String,
        deltaDigest: String,
        deltaJson: JSONObject
    ): DeltaCommitResult {
        val now = repository.nowUtcIso()
        var readyCount = 0
        var partialCount = 0
        var failedCount = 0
        var totalProcessed = 0
        var newUnnamedPeopleCount = 0

        val deltaEmbeddingModel = deltaJson.optString("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
        val deltaEmbeddingRev = deltaJson.optString("embedding_revision", EmbeddingGemmaEngine.MODEL_REVISION)
        val deltaEmbeddingHubRev = deltaJson.optString("embedding_hub_revision", EmbeddingGemmaEngine.HUB_REVISION)

        repository.database.withTransaction {
            val rejections = repository.dao.getAllPersonRejections()
            val rejectedPairs = rejections.map { it.personAUuid to it.personBUuid }.toSet()
            fun isPairRejected(u1: String, u2: String): Boolean {
                val a = if (u1 < u2) u1 else u2
                val b = if (u1 < u2) u2 else u1
                return (a to b) in rejectedPairs
            }

            // Cache PC person links & people lookups inside the transaction
            val linkCache = repository.dao.getAllPcPersonLinksForPc(pcId)
                .associateBy { it.pcPersonId }
                .toMutableMap()
            val allPeople = repository.dao.getAllPeople()
            val personByUuidCache = allPeople
                .associateBy { it.personUuid }
                .toMutableMap()
            val personByIdCache = allPeople
                .associateBy { it.id }

            fun resolveCanonicalPerson(uuid: String?): PersonEntity? {
                if (uuid.isNullOrBlank()) return null
                var cur: String? = uuid
                val visited = HashSet<String>()
                while (!cur.isNullOrBlank() && visited.add(cur)) {
                    val p = personByUuidCache[cur] ?: return null
                    if (p.deleted) return null
                    if (!p.mergedIntoUuid.isNullOrBlank()) {
                        cur = p.mergedIntoUuid
                    } else {
                        return p
                    }
                }
                return null
            }

            fun resolvePersonForCluster(
                pcPersonId: String,
                hintedUuid: String?,
                identityBasis: String? = null
            ): PersonEntity? {
                if (identityBasis == "phone_confirmed" && !hintedUuid.isNullOrBlank()) {
                    return resolveCanonicalPerson(hintedUuid)
                }
                val existingLink = linkCache[pcPersonId]
                return when {
                    existingLink?.linkState == "confirmed" && !existingLink.personUuid.isNullOrBlank() ->
                        resolveCanonicalPerson(existingLink.personUuid)
                    existingLink?.linkState in setOf("rejected", "hidden") -> null
                    !hintedUuid.isNullOrBlank() -> resolveCanonicalPerson(hintedUuid)
                    else -> null
                }
            }

            val items = deltaJson.optJSONArray("items") ?: JSONArray()
            val touchedMediaIds = LinkedHashSet<Long>()
            val samplesByPcPerson = LinkedHashMap<String, MutableList<JSONObject>>()
            val obsCountByPcPerson = LinkedHashMap<String, Int>()

            // 1. Commit per-item stage results, embeddings, moments, and full face observations
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                if (obj.optBoolean("revoked", false)) continue
                val fileHash = obj.optString("file_hash", "").trim()
                if (fileHash.isBlank()) continue
                val existing = repository.dao.getMediaItemByHash(fileHash) ?: continue
                if (existing.pcAnalysisState == "excluded" || repository.dao.countEligibleCopiesForMedia(existing.id) == 0) {
                    continue
                }
                totalProcessed++

                val inputKind = obj.optString("input_kind", "original").ifBlank { "original" }
                val stageResults = obj.optJSONObject("stage_results")

                // Extract captions from pc-stages-v1 OR legacy flat keys
                val captionsObj = stageResults?.optJSONObject("captions")
                val captionsArr = captionsObj?.optJSONArray("captions")
                val captionTexts = mutableListOf<String>()
                val visualMomentsToInsert = mutableListOf<VideoMomentEntity>()
                if (captionsArr != null) {
                    for (cIdx in 0 until captionsArr.length()) {
                        val cObj = captionsArr.optJSONObject(cIdx) ?: continue
                        val text = cObj.optString("text", cObj.optString("caption", "")).trim()
                        if (text.isNotBlank()) {
                            captionTexts.add(text)
                            if (existing.mediaType == "video") {
                                val st = cObj.optDouble("start_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                                val en = cObj.optDouble("end_sec", st + 2.0).takeIf { it.isFinite() }?.coerceAtLeast(st) ?: (st + 2.0)
                                visualMomentsToInsert.add(
                                    VideoMomentEntity(
                                        mediaId = existing.id,
                                        momentType = "visual_scene",
                                        startSec = st,
                                        endSec = max(en, st + 0.5),
                                        sceneCaption = text,
                                        source = "pc_machine"
                                    )
                                )
                            }
                        }
                    }
                }
                val flatSceneDesc = obj.optString("scene_description", obj.optString("caption", "")).trim()
                val sceneDesc = flatSceneDesc.ifBlank { captionTexts.distinct().joinToString(" · ") }
                val visualLabels = obj.optString("visual_labels", "").trim()

                // Extract OCR from pc-stages-v1 OR legacy flat key
                val ocrObj = stageResults?.optJSONObject("ocr")
                val ocrArr = ocrObj?.optJSONArray("ocr")
                val ocrParts = mutableListOf<String>()
                if (ocrArr != null) {
                    for (oIdx in 0 until ocrArr.length()) {
                        val oObj = ocrArr.optJSONObject(oIdx) ?: continue
                        val text = oObj.optString("text", "").trim()
                        if (text.isNotBlank()) ocrParts.add(text)
                    }
                }
                val ocrText = obj.optString("ocr_text", "").trim().ifBlank {
                    ocrParts.distinct().joinToString("\n")
                }

                val placeName = obj.optString("place_name", "").trim().takeIf { it.isNotBlank() }
                val moodTags = obj.optString("mood_tags", "").trim()

                // Extract speech utterances & status from pc-stages-v1 OR legacy keys
                val speechObj = stageResults?.optJSONObject("speech")
                val utterancesArr = speechObj?.optJSONArray("utterances")
                    ?: obj.optJSONArray("utterances")
                    ?: obj.optJSONArray("transcript_segments")
                val transcriptStatus = speechObj?.optString("transcript_status", "")?.trim()?.takeIf { it.isNotBlank() }
                    ?: obj.optString("transcript_status", "").trim().takeIf { it.isNotBlank() }

                val stagesObj = obj.optJSONObject("stages")
                var anyStageFailed = false
                val stageEntries = mutableListOf<PcTaskHistoryEntity>()
                if (stagesObj != null) {
                    val keys = stagesObj.keys()
                    while (keys.hasNext()) {
                        val rawStage = keys.next()
                        val stVal = stagesObj.optString(rawStage, "done")
                        val canonicalStage = when (rawStage.lowercase(Locale.US)) {
                            "embedding", "embeddings" -> "embeddings"
                            "ocr", "text" -> "text"
                            "speech", "subtitles" -> "subtitles"
                            "faces", "people" -> "people"
                            "caption", "captions", "scenes", "scene" -> "scenes"
                            "prepare" -> "prepare"
                            else -> rawStage.lowercase(Locale.US)
                        }
                        if (stVal in setOf("failed", "error")) anyStageFailed = true
                        val rev = if (canonicalStage == "embeddings") EmbeddingGemmaEngine.MODEL_REVISION else "pc_v3"
                        stageEntries.add(
                            PcTaskHistoryEntity(
                                pcId = pcId,
                                fileHash = fileHash,
                                stage = canonicalStage,
                                state = stVal,
                                modelRevision = rev,
                                settingsDigest = batchId,
                                inputKind = inputKind,
                                updatedAt = now
                            )
                        )
                    }
                }

                // Import video moments & capture inserted IDs so timestamped embeddings can link to them
                val insertedMomentsByKey = LinkedHashMap<String, Long>()
                val momentsArr = obj.optJSONArray("video_moments")
                if (momentsArr != null && momentsArr.length() > 0) {
                    repository.dao.deleteMachineMomentsByType(existing.id, "visual_scene")
                    repository.dao.deleteMachineMomentsByType(existing.id, "speech_utterance")
                    repository.dao.deleteMachineMomentsByType(existing.id, "person_appearance")
                    for (mIdx in 0 until momentsArr.length()) {
                        val mObj = momentsArr.optJSONObject(mIdx) ?: continue
                        val mType = mObj.optString("moment_type", "visual_scene")
                        val st = mObj.optDouble("start_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                        val en = mObj.optDouble("end_sec", st + 1.0).takeIf { it.isFinite() }?.coerceAtLeast(st) ?: (st + 1.0)
                        val insertedId = repository.dao.insertVideoMoment(
                            VideoMomentEntity(
                                mediaId = existing.id,
                                momentType = mType,
                                startSec = st,
                                endSec = en,
                                transcript = mObj.optString("transcript", "").takeIf { it.isNotBlank() },
                                sceneCaption = mObj.optString("scene_caption", "").takeIf { it.isNotBlank() },
                                visualLabels = mObj.optString("visual_labels", "").takeIf { it.isNotBlank() },
                                actorPersonUuid = mObj.optString("actor_person_uuid", "").takeIf { it.isNotBlank() },
                                actorConfidence = if (mObj.has("actor_confidence")) mObj.optDouble("actor_confidence", 0.0).toFloat() else null,
                                source = "pc_machine"
                            )
                        )
                        insertedMomentsByKey[momentKey(mType, st)] = insertedId
                    }
                } else {
                    if (visualMomentsToInsert.isNotEmpty()) {
                        repository.dao.deleteMachineMomentsByType(existing.id, "visual_scene")
                        for (vm in visualMomentsToInsert) {
                            val insertedId = repository.dao.insertVideoMoment(vm)
                            insertedMomentsByKey[momentKey("visual_scene", vm.startSec)] = insertedId
                        }
                    }
                    if (utterancesArr != null) {
                        repository.dao.deleteMachineMomentsByType(existing.id, "speech_utterance")
                        for (uIdx in 0 until utterancesArr.length()) {
                            val uObj = utterancesArr.optJSONObject(uIdx) ?: continue
                            val text = uObj.optString("transcript", uObj.optString("text", "")).trim()
                            if (text.isNotBlank()) {
                                val st = uObj.optDouble("start_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                                val en = uObj.optDouble("end_sec", st + 1.0).takeIf { it.isFinite() }?.coerceAtLeast(st) ?: (st + 1.0)
                                val insertedId = repository.dao.insertVideoMoment(
                                    VideoMomentEntity(
                                        mediaId = existing.id,
                                        momentType = "speech_utterance",
                                        startSec = st,
                                        endSec = max(en, st + 0.5),
                                        transcript = text,
                                        source = "pc_machine"
                                    )
                                )
                                insertedMomentsByKey[momentKey("speech_utterance", st)] = insertedId
                            }
                        }
                    }
                }

                // Import embeddings: multi-vector pc-stages-v1 `stage_results.embedding.vectors[]` OR flat fallback
                var storedAnyEmbedding = false
                val embedStageObj = stageResults?.optJSONObject("embedding")
                val embedVectorsArr = embedStageObj?.optJSONArray("vectors")
                if (embedVectorsArr != null && embedVectorsArr.length() > 0) {
                    val vecModel = embedStageObj.optString("model", deltaEmbeddingModel)
                    val vecRev = embedStageObj.optString("revision", deltaEmbeddingRev)
                    val compatible = EmbeddingGemmaEngine.isCompatibleModel(vecModel, vecRev) ||
                        EmbeddingGemmaEngine.isCompatibleModel(vecModel, deltaEmbeddingHubRev)
                    if (compatible) {
                        val decodedVectors = mutableListOf<Pair<JSONObject, FloatArray>>()
                        for (vIdx in 0 until embedVectorsArr.length()) {
                            val vObj = embedVectorsArr.optJSONObject(vIdx) ?: continue
                            val floats = decodeFloatArray(vObj.optJSONArray("vector"), vObj.optString("vector_b64", ""))
                                ?: continue
                            if (!isValidEmbeddingVector(floats)) continue
                            decodedVectors.add(vObj to floats)
                        }
                        if (decodedVectors.isNotEmpty()) {
                            repository.dao.deleteEmbeddingsForMedia(existing.id)
                        }
                        var storedPrimaryVisual = false
                        for ((vObj, floats) in decodedVectors) {
                            val kind = vObj.optString("kind", "visual").lowercase(Locale.US)
                            val startSec = if (vObj.isNull("start_sec")) null else vObj.optDouble("start_sec", 0.0)
                            val linkedMomentId: Long? = when {
                                existing.mediaType != "video" -> null
                                kind == "speech" && startSec != null ->
                                    findNearestMomentId(insertedMomentsByKey, "speech_utterance", startSec)
                                (kind == "caption" || kind == "visual") && startSec != null ->
                                    findNearestMomentId(insertedMomentsByKey, "visual_scene", startSec)
                                else -> null
                            }
                            val modality = when (kind) {
                                "speech" -> "speech"
                                "caption", "text" -> "text"
                                else -> if (existing.mediaType == "video") "video_frame" else "image"
                            }
                            // Normalize stored modelRevision to MODEL_REVISION so queries stay unified
                            repository.dao.upsertEmbedding(
                                MediaEmbeddingEntity(
                                    mediaId = existing.id,
                                    momentId = linkedMomentId,
                                    modality = modality,
                                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                                    dims = floats.size,
                                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(floats),
                                    updatedAt = now
                                )
                            )
                            if (linkedMomentId == null && (modality == "image" || modality == "video_frame")) {
                                storedPrimaryVisual = true
                            }
                            storedAnyEmbedding = true
                        }
                        // Ensure item-level embedding exists for videos if all vectors were moment-linked
                        if (!storedPrimaryVisual && storedAnyEmbedding) {
                            val firstFloats = decodedVectors.firstOrNull()?.second
                            if (firstFloats != null && isValidEmbeddingVector(firstFloats)) {
                                repository.dao.upsertEmbedding(
                                    MediaEmbeddingEntity(
                                        mediaId = existing.id,
                                        momentId = null,
                                        modality = if (existing.mediaType == "video") "video_frame" else "image",
                                        modelId = EmbeddingGemmaEngine.MODEL_ID,
                                        modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                                        dims = firstFloats.size,
                                        vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(firstFloats),
                                        updatedAt = now
                                    )
                                )
                            }
                        }
                    } else {
                        anyStageFailed = true
                    }
                } else {
                    // Legacy flat embedding_vector / embedding_b64 fallback
                    val decodedFloats = decodeFloatArray(
                        obj.optJSONArray("embedding_vector"),
                        obj.optString("embedding_b64", "")
                    )
                    if (decodedFloats != null && decodedFloats.isNotEmpty()) {
                        val vecModel = obj.optString("embedding_model", deltaEmbeddingModel)
                        val vecRev = obj.optString("embedding_revision", deltaEmbeddingRev)
                        if (EmbeddingGemmaEngine.isCompatibleModel(vecModel, vecRev) && isValidEmbeddingVector(decodedFloats)) {
                            repository.dao.upsertEmbedding(
                                MediaEmbeddingEntity(
                                    mediaId = existing.id,
                                    momentId = null,
                                    modality = if (existing.mediaType == "video") "text" else "image",
                                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                                    dims = decodedFloats.size,
                                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(decodedFloats),
                                    updatedAt = now
                                )
                            )
                            storedAnyEmbedding = true
                        } else {
                            anyStageFailed = true
                        }
                    }
                }

                if (storedAnyEmbedding) {
                    stageEntries.add(
                        PcTaskHistoryEntity(
                            pcId = pcId,
                            fileHash = fileHash,
                            stage = "embeddings",
                            state = "done",
                            modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                            settingsDigest = batchId,
                            inputKind = inputKind,
                            updatedAt = now
                        )
                    )
                }

                // Import FULL per-item face observations (`item.faces[]` or `stage_results.faces.observations[]`)
                val itemFacesArr = obj.optJSONArray("faces")
                    ?: stageResults?.optJSONObject("faces")?.optJSONArray("observations")
                var importedItemFaces = 0
                if (itemFacesArr != null) {
                    val activeCopyUri = repository.dao.getCopiesForMedia(existing.id)
                        .firstOrNull { it.accessible && it.copyRemovalState == "active" }?.mobileUri
                    val existingFaces = repository.dao.getFacesForMedia(existing.id).toMutableList()
                    for (fIdx in 0 until itemFacesArr.length()) {
                        val fObj = itemFacesArr.optJSONObject(fIdx) ?: continue
                        val pcPersonId = fObj.optString("pc_person_id", "").trim()
                        if (pcPersonId.isBlank()) continue
                        val obsId = fObj.optString("observation_id", "").trim().takeIf { it.isNotBlank() }
                        val hintedUuid = fObj.optString("person_uuid", "").trim().takeIf { it.isNotBlank() }
                        val identityBasis = fObj.optString("identity_basis", "unresolved").ifBlank { "unresolved" }
                        val resolvedPerson = resolvePersonForCluster(pcPersonId, hintedUuid, identityBasis)
                        val existingLink = linkCache[pcPersonId]

                        val bboxArr = fObj.optJSONArray("bbox_norm") ?: fObj.optJSONArray("bbox")
                        val bboxJson = if (bboxArr != null && bboxArr.length() == 4) bboxArr.toString() else "[0.2,0.2,0.8,0.8]"
                        val bboxParsed = GalleryRepository.parseBbox(bboxJson)
                        val startSec = if (fObj.isNull("timestamp_sec")) {
                            fObj.optDouble("start_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                        } else {
                            fObj.optDouble("timestamp_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                        }
                        val endSec = fObj.optDouble("end_sec", startSec).takeIf { it.isFinite() }?.coerceAtLeast(startSec) ?: startSec
                        val confidence = fObj.optDouble("confidence", fObj.optDouble("quality", 0.85)).toFloat().coerceIn(0f, 1f)
                        val quality = fObj.optDouble("quality", fObj.optDouble("quality_score", confidence.toDouble())).toFloat().coerceIn(0f, 1f)
                        val isUncertain = fObj.optBoolean("uncertain", false) ||
                            (identityBasis == "pc_group_inferred" && confidence < 0.62f)

                        obsCountByPcPerson[pcPersonId] = (obsCountByPcPerson[pcPersonId] ?: 0) + 1
                        val sampleList = samplesByPcPerson.getOrPut(pcPersonId) { mutableListOf() }
                        if (sampleList.size < 6) {
                            sampleList.add(
                                JSONObject().apply {
                                    put("file_hash", fileHash)
                                    put("mobile_uri", activeCopyUri ?: JSONObject.NULL)
                                    put("bbox", JSONArray(bboxJson))
                                    put("start_sec", startSec)
                                }
                            )
                        }

                        // Match existing face by immutable observation_id first, then IoU + timestamp
                        val matchingFace = existingFaces.firstOrNull { ef ->
                            (obsId != null && ef.observationId == obsId) || (
                                abs(ef.startSec - startSec) < 1.5 &&
                                    bboxParsed != null &&
                                    GalleryRepository.parseBbox(ef.bboxNormJson)?.let {
                                        GalleryRepository.computeBboxIou(bboxParsed, it) >= 0.45f
                                    } == true
                                )
                        }
                        if (matchingFace != null && matchingFace.manualLock) {
                            // Preserve manual lock while backfilling immutable observation_id if missing!
                            if (obsId != null && matchingFace.observationId != obsId) {
                                val nextRev = if (matchingFace.personId != null && matchingFace.observationId.isNullOrBlank()) {
                                    max(matchingFace.decisionRevision, 1) + 1
                                } else {
                                    matchingFace.decisionRevision
                                }
                                repository.dao.updateFace(
                                    matchingFace.copy(
                                        pcId = pcId,
                                        pcPersonId = pcPersonId,
                                        observationId = obsId,
                                        decisionRevision = nextRev
                                    )
                                )
                            }
                            continue
                        }
                        if (matchingFace != null && matchingFace.reviewState == "rejected") {
                            continue
                        }

                        val rejectedConflict = resolvedPerson != null && existingFaces.any { ef ->
                            val otherUuid = ef.personId?.let { personByIdCache[it]?.personUuid }
                            otherUuid != null && otherUuid != resolvedPerson.personUuid &&
                                isPairRejected(otherUuid, resolvedPerson.personUuid) &&
                                ef.pcPersonId == pcPersonId
                        }
                        if (rejectedConflict) continue

                        val reviewState = when {
                            existingLink?.linkState == "rejected" -> "rejected"
                            isUncertain -> "uncertain"
                            resolvedPerson != null -> "confirmed"
                            else -> "pc_auto"
                        }

                        val faceEntity = FaceEntity(
                            id = matchingFace?.id ?: 0L,
                            faceUuid = matchingFace?.faceUuid ?: UUID.randomUUID().toString(),
                            mediaId = existing.id,
                            personId = if (isUncertain) null else resolvedPerson?.id,
                            pcId = pcId,
                            pcPersonId = pcPersonId,
                            observationId = obsId ?: matchingFace?.observationId,
                            identityBasis = identityBasis,
                            decisionId = matchingFace?.decisionId,
                            decisionRevision = max(matchingFace?.decisionRevision ?: 0, fObj.optInt("decision_revision", 0)),
                            bboxNormJson = bboxJson,
                            startSec = startSec,
                            endSec = endSec,
                            confidence = confidence,
                            qualityScore = quality,
                            manualLock = false,
                            reviewState = reviewState,
                            suggestedPersonUuid = if (isUncertain) resolvedPerson?.personUuid ?: hintedUuid else null,
                            descriptorB64 = matchingFace?.descriptorB64
                        )
                        val insertedId = repository.dao.insertFace(faceEntity)
                        val savedFace = faceEntity.copy(id = insertedId)
                        if (matchingFace == null) {
                            existingFaces.add(savedFace)
                        } else {
                            val existingIdx = existingFaces.indexOfFirst { it.id == matchingFace.id }
                            if (existingIdx >= 0) existingFaces[existingIdx] = savedFace else existingFaces.add(savedFace)
                        }
                        importedItemFaces++
                    }
                }

                // Import tracked video appearance_intervals[] as timestamped person_appearance moments
                val appearanceArr = obj.optJSONArray("appearance_intervals")
                if (existing.mediaType == "video" && appearanceArr != null && appearanceArr.length() > 0) {
                    repository.dao.deleteMachineMomentsByType(existing.id, "person_appearance")
                    for (aIdx in 0 until appearanceArr.length()) {
                        val aObj = appearanceArr.optJSONObject(aIdx) ?: continue
                        val pcPersonId = aObj.optString("pc_person_id", "").trim()
                        val hintedUuid = aObj.optString("person_uuid", "").trim().takeIf { it.isNotBlank() }
                        val resolvedPerson = resolvePersonForCluster(pcPersonId, hintedUuid) ?: continue
                        val st = aObj.optDouble("start_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                        val en = max(aObj.optDouble("end_sec", st + 1.0).takeIf { it.isFinite() } ?: (st + 1.0), st + 1.0)
                        repository.dao.insertVideoMoment(
                            VideoMomentEntity(
                                mediaId = existing.id,
                                momentType = "person_appearance",
                                startSec = st,
                                endSec = en,
                                actorPersonUuid = resolvedPerson.personUuid,
                                actorConfidence = aObj.optDouble("confidence", 0.85).toFloat(),
                                source = "pc_machine"
                            )
                        )
                    }
                }

                if (stageEntries.isNotEmpty()) {
                    repository.dao.upsertPcTaskHistoryBatch(stageEntries)
                }

                val hasOutput = sceneDesc.isNotBlank() || visualLabels.isNotBlank() || ocrText.isNotBlank() ||
                    storedAnyEmbedding || importedItemFaces > 0 || (momentsArr?.length() ?: 0) > 0 ||
                    visualMomentsToInsert.isNotEmpty() || (utterancesArr?.length() ?: 0) > 0 ||
                    transcriptStatus == "silent"

                val allStagesTerminalOk = stageEntries.isNotEmpty() &&
                    stageEntries.all { it.state.lowercase(Locale.US) in setOf("done", "skipped", "cached", "not_applicable") }
                val allRequiredOk = obj.optBoolean(
                    "all_required_stages_ok",
                    !anyStageFailed && (hasOutput || allStagesTerminalOk)
                )
                val nextState = when {
                    anyStageFailed && hasOutput -> "partial"
                    anyStageFailed -> "failed"
                    allRequiredOk || hasOutput -> "ready"
                    else -> existing.pcAnalysisState
                }
                when (nextState) {
                    "ready" -> readyCount++
                    "partial" -> partialCount++
                    "failed" -> failedCount++
                }

                val hasProtectedManualCaption = if (transcriptStatus != null && transcriptStatus != "ready") {
                    repository.dao.getMomentsForMedia(existing.id).any { m ->
                        m.source in setOf("manual", "legacy_unknown") && !m.transcript.isNullOrBlank()
                    }
                } else {
                    false
                }
                val effectiveTranscriptStatus = if (hasProtectedManualCaption) {
                    "ready"
                } else {
                    transcriptStatus ?: existing.transcriptStatus
                }

                repository.dao.updateMediaItem(
                    existing.copy(
                        sceneDescription = sceneDesc.ifBlank { existing.sceneDescription },
                        visualLabels = visualLabels.ifBlank { existing.visualLabels },
                        ocrText = ocrText.ifBlank { existing.ocrText },
                        placeName = placeName ?: existing.placeName,
                        moodTags = moodTags.ifBlank { existing.moodTags },
                        transcriptStatus = effectiveTranscriptStatus,
                        pcAnalysisState = nextState,
                        reportedIncorrect = false,
                        updatedAt = now
                    )
                )
                touchedMediaIds.add(existing.id)
            }

            // 2. Commit PC-discovered People cluster summaries (`people_updates` or `pc_people_groups`)
            val peopleUpdates = deltaJson.optJSONArray("people_updates")
                ?: deltaJson.optJSONArray("pc_people_groups")
                ?: JSONArray()

            for (pIdx in 0 until peopleUpdates.length()) {
                val pObj = peopleUpdates.optJSONObject(pIdx) ?: continue
                val pcPersonId = pObj.optString("pc_person_id", "").trim()
                if (pcPersonId.isBlank()) continue
                val hintedUuid = pObj.optString("person_uuid", "").trim().takeIf { it.isNotBlank() }
                val isHiddenOnPc = pObj.optBoolean("is_hidden", false)
                val observations = pObj.optJSONArray("observations")
                    ?: pObj.optJSONArray("sample_observations")
                    ?: JSONArray()

                val existingLink = linkCache[pcPersonId]
                val resolvedPerson = resolvePersonForCluster(pcPersonId, hintedUuid)

                val sampleJsonArr = JSONArray()
                samplesByPcPerson[pcPersonId]?.forEach { sampleJsonArr.put(it) }
                var eligibleObsCount = obsCountByPcPerson[pcPersonId] ?: 0

                for (oIdx in 0 until observations.length()) {
                    val oObj = observations.optJSONObject(oIdx) ?: continue
                    val fileHash = oObj.optString("file_hash", "").trim()
                    val media = repository.dao.getMediaItemByHash(fileHash) ?: continue
                    if (media.pcAnalysisState == "excluded" || repository.dao.countEligibleCopiesForMedia(media.id) == 0) {
                        continue
                    }
                    if (obsCountByPcPerson[pcPersonId] == null) {
                        eligibleObsCount++
                    }

                    val obsId = oObj.optString("observation_id", "").trim().takeIf { it.isNotBlank() }
                    val bboxArr = oObj.optJSONArray("bbox_norm") ?: oObj.optJSONArray("bbox")
                    val bboxJson = if (bboxArr != null && bboxArr.length() == 4) bboxArr.toString() else "[0.2,0.2,0.8,0.8]"
                    val bboxParsed = GalleryRepository.parseBbox(bboxJson)
                    val startSec = if (oObj.isNull("timestamp_sec")) {
                        oObj.optDouble("start_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                    } else {
                        oObj.optDouble("timestamp_sec", 0.0).takeIf { it.isFinite() }?.coerceAtLeast(0.0) ?: 0.0
                    }
                    val endSec = oObj.optDouble("end_sec", startSec).takeIf { it.isFinite() }?.coerceAtLeast(startSec) ?: startSec
                    val confidence = oObj.optDouble("confidence", oObj.optDouble("quality", 0.85)).toFloat().coerceIn(0f, 1f)
                    val quality = oObj.optDouble("quality", oObj.optDouble("quality_score", confidence.toDouble())).toFloat().coerceIn(0f, 1f)
                    val identityBasis = oObj.optString("identity_basis", "unresolved").ifBlank { "unresolved" }
                    val isUncertain = oObj.optBoolean("uncertain", false)

                    if (sampleJsonArr.length() < 6) {
                        val copyUri = repository.dao.getCopiesForMedia(media.id)
                            .firstOrNull { it.accessible && it.copyRemovalState == "active" }?.mobileUri
                        val alreadyHasSample = (0 until sampleJsonArr.length()).any { idx ->
                            val s = sampleJsonArr.optJSONObject(idx)
                            s?.optString("file_hash") == fileHash && abs((s.optDouble("start_sec", 0.0)) - startSec) < 0.5
                        }
                        if (!alreadyHasSample) {
                            sampleJsonArr.put(
                                JSONObject().apply {
                                    put("file_hash", fileHash)
                                    put("mobile_uri", copyUri ?: JSONObject.NULL)
                                    put("bbox", JSONArray(bboxJson))
                                    put("start_sec", startSec)
                                }
                            )
                        }
                    }

                    val obsHintedUuid = oObj.optString("person_uuid", "").trim().takeIf { it.isNotBlank() } ?: hintedUuid
                    val obsResolvedPerson = resolvePersonForCluster(pcPersonId, obsHintedUuid, identityBasis)
                    val existingFaces = repository.dao.getFacesForMedia(media.id)
                    val matchingFace = existingFaces.firstOrNull { ef ->
                        (obsId != null && ef.observationId == obsId) || (
                            abs(ef.startSec - startSec) < 1.5 &&
                                bboxParsed != null &&
                                GalleryRepository.parseBbox(ef.bboxNormJson)?.let {
                                    GalleryRepository.computeBboxIou(bboxParsed, it) >= 0.45f
                                } == true
                            )
                    }
                    if (matchingFace != null && matchingFace.manualLock) {
                        if (obsId != null && matchingFace.observationId != obsId) {
                            val nextRev = if (matchingFace.personId != null && matchingFace.observationId.isNullOrBlank()) {
                                max(matchingFace.decisionRevision, 1) + 1
                            } else {
                                matchingFace.decisionRevision
                            }
                            repository.dao.updateFace(
                                matchingFace.copy(
                                    pcId = pcId,
                                    pcPersonId = pcPersonId,
                                    observationId = obsId,
                                    decisionRevision = nextRev
                                )
                            )
                        }
                        continue
                    }
                    if (matchingFace != null && matchingFace.reviewState == "rejected") continue

                    val rejectedConflict = obsResolvedPerson != null && existingFaces.any { ef ->
                        val otherUuid = ef.personId?.let { personByIdCache[it]?.personUuid }
                        otherUuid != null && otherUuid != obsResolvedPerson.personUuid &&
                            isPairRejected(otherUuid, obsResolvedPerson.personUuid) &&
                            ef.pcPersonId == pcPersonId
                    }
                    if (rejectedConflict) continue

                    val reviewState = when {
                        existingLink?.linkState == "rejected" -> "rejected"
                        isUncertain -> "uncertain"
                        obsResolvedPerson != null -> "confirmed"
                        else -> "pc_auto"
                    }

                    repository.dao.insertFace(
                        FaceEntity(
                            id = matchingFace?.id ?: 0L,
                            faceUuid = matchingFace?.faceUuid ?: UUID.randomUUID().toString(),
                            mediaId = media.id,
                            personId = if (isUncertain) null else obsResolvedPerson?.id,
                            pcId = pcId,
                            pcPersonId = pcPersonId,
                            observationId = obsId ?: matchingFace?.observationId,
                            identityBasis = identityBasis,
                            decisionId = matchingFace?.decisionId,
                            decisionRevision = max(matchingFace?.decisionRevision ?: 0, oObj.optInt("decision_revision", 0)),
                            bboxNormJson = bboxJson,
                            startSec = startSec,
                            endSec = endSec,
                            confidence = confidence,
                            qualityScore = quality,
                            manualLock = false,
                            reviewState = reviewState,
                            suggestedPersonUuid = if (isUncertain) obsResolvedPerson?.personUuid ?: obsHintedUuid else null,
                            descriptorB64 = matchingFace?.descriptorB64
                        )
                    )
                    if (media.mediaType == "video" && obsResolvedPerson != null && !isUncertain) {
                        val existingMoments = repository.dao.getMomentsForMedia(media.id)
                        val hasNearby = existingMoments.any {
                            it.momentType == "person_appearance" &&
                                it.actorPersonUuid == obsResolvedPerson.personUuid &&
                                abs(it.startSec - startSec) < 1.5
                        }
                        if (!hasNearby) {
                            repository.dao.insertVideoMoment(
                                VideoMomentEntity(
                                    mediaId = media.id,
                                    momentType = "person_appearance",
                                    startSec = startSec,
                                    endSec = max(endSec, startSec + 1.0),
                                    actorPersonUuid = obsResolvedPerson.personUuid,
                                    actorConfidence = confidence,
                                    source = "pc_machine"
                                )
                            )
                        }
                    }
                    touchedMediaIds.add(media.id)
                }

                val reportedObsCount = max(eligibleObsCount, pObj.optInt("observation_count", eligibleObsCount))
                if (reportedObsCount > 0 && existingLink?.linkState !in setOf("rejected", "hidden")) {
                    val nextLinkState = when {
                        isHiddenOnPc -> "hidden"
                        resolvedPerson != null -> "confirmed"
                        else -> "unnamed"
                    }
                    if (existingLink == null && nextLinkState == "unnamed") {
                        newUnnamedPeopleCount++
                    }
                    val updatedLink = PcPersonLinkEntity(
                        pcId = pcId,
                        pcPersonId = pcPersonId,
                        personUuid = resolvedPerson?.personUuid ?: existingLink?.personUuid,
                        linkState = nextLinkState,
                        linkRevision = max(existingLink?.linkRevision ?: 1, pObj.optInt("link_revision", 1)),
                        observationCount = reportedObsCount,
                        sampleObservationsJson = sampleJsonArr.toString(),
                        updatedAt = now
                    )
                    repository.dao.upsertPcPersonLink(updatedLink)
                    linkCache[pcPersonId] = updatedLink
                }
            }

            // Reconcile any pending face corrections and rebuild FTS for all touched items
            for (mid in touchedMediaIds) {
                repository.dao.getMediaItemById(mid)?.let { m ->
                    repository.reconcileFaceCorrectionsInTx(m.fileHash, now)
                }
                repository.rebuildFtsForMediaInTx(mid)
            }

            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    pcId = pcId,
                    batchId = batchId,
                    createdAt = now,
                    status = "ready",
                    deltaSha256 = deltaDigest,
                    totalItems = totalProcessed,
                    transferredItems = totalProcessed,
                    processedItems = readyCount
                )
            )
        }

        repository.bumpLibraryRevision()
        return DeltaCommitResult(
            readyCount = readyCount,
            partialCount = partialCount,
            failedCount = failedCount,
            totalProcessed = totalProcessed,
            newUnnamedPeopleCount = newUnnamedPeopleCount
        )
    }

    /**
     * Applies `people_updates[]` returned by `POST /sync/identity-decisions` so cluster link states
     * and observation IDs stay synchronized even when no new media batches are uploaded.
     */
    suspend fun applyPeopleUpdates(pcId: String, peopleUpdates: JSONArray) {
        if (peopleUpdates.length() == 0) return
        val now = repository.nowUtcIso()
        repository.database.withTransaction {
            val linkCache = repository.dao.getAllPcPersonLinksForPc(pcId)
                .associateBy { it.pcPersonId }
                .toMutableMap()
            val personByUuidCache = repository.dao.getAllPeople()
                .associateBy { it.personUuid }

            fun resolveCanonicalPerson(uuid: String?): PersonEntity? {
                if (uuid.isNullOrBlank()) return null
                var cur: String? = uuid
                val visited = HashSet<String>()
                while (!cur.isNullOrBlank() && visited.add(cur)) {
                    val p = personByUuidCache[cur] ?: return null
                    if (p.deleted) return null
                    if (!p.mergedIntoUuid.isNullOrBlank()) cur = p.mergedIntoUuid else return p
                }
                return null
            }

            for (i in 0 until peopleUpdates.length()) {
                val pObj = peopleUpdates.optJSONObject(i) ?: continue
                val pcPersonId = pObj.optString("pc_person_id", "").trim()
                if (pcPersonId.isBlank()) continue
                val existingLink = linkCache[pcPersonId]
                if (existingLink?.linkState in setOf("rejected", "hidden")) continue
                val hintedUuid = pObj.optString("person_uuid", "").trim().takeIf { it.isNotBlank() }
                val pcStatus = pObj.optString("status", "").trim()
                val resolvedPerson = when {
                    !hintedUuid.isNullOrBlank() -> resolveCanonicalPerson(hintedUuid)
                    pcStatus == "needs_review" -> null
                    existingLink?.linkState == "confirmed" -> resolveCanonicalPerson(existingLink.personUuid)
                    else -> null
                }
                val obsCount = pObj.optInt("observation_count", existingLink?.observationCount ?: 0)
                if (obsCount <= 0 && existingLink == null) continue
                val nextState = when {
                    pObj.optBoolean("is_hidden", false) -> "hidden"
                    resolvedPerson != null -> "confirmed"
                    else -> "unnamed"
                }
                val updatedLink = PcPersonLinkEntity(
                    pcId = pcId,
                    pcPersonId = pcPersonId,
                    personUuid = resolvedPerson?.personUuid,
                    linkState = nextState,
                    linkRevision = max(existingLink?.linkRevision ?: 1, pObj.optInt("link_revision", 1)),
                    observationCount = max(obsCount, existingLink?.observationCount ?: 0),
                    sampleObservationsJson = existingLink?.sampleObservationsJson ?: "[]",
                    updatedAt = now
                )
                repository.dao.upsertPcPersonLink(updatedLink)
                linkCache[pcPersonId] = updatedLink
            }
        }
        repository.bumpLibraryRevision()
    }

    private fun decodeFloatArray(vecArr: JSONArray?, vecB64: String?): FloatArray? = runCatching {
        when {
            vecArr != null && vecArr.length() in 1..2048 ->
                FloatArray(vecArr.length()) { idx -> vecArr.getDouble(idx).toFloat() }
            !vecB64.isNullOrBlank() -> EmbeddingGemmaEngine.base64ToFloatArray(vecB64)
            else -> null
        }
    }.getOrNull()

    private fun isValidEmbeddingVector(vec: FloatArray): Boolean {
        val validDims = vec.size == EmbeddingGemmaEngine.FULL_DIMS || vec.size == EmbeddingGemmaEngine.LEGACY_MRL_DIMS
        if (!validDims) return false
        var nonZero = false
        for (v in vec) {
            if (!v.isFinite()) return false
            if (abs(v) > 1e-6f) nonZero = true
        }
        return nonZero
    }

    private fun momentKey(momentType: String, startSec: Double): String =
        "$momentType::${(startSec * 10.0).toLong()}"

    private fun findNearestMomentId(
        map: Map<String, Long>,
        momentType: String,
        startSec: Double
    ): Long? {
        val exact = map[momentKey(momentType, startSec)]
        if (exact != null) return exact
        val prefix = "$momentType::"
        val targetTenths = (startSec * 10.0).toLong()
        var bestId: Long? = null
        var bestDist = Long.MAX_VALUE
        for ((k, id) in map) {
            if (!k.startsWith(prefix)) continue
            val t = k.removePrefix(prefix).toLongOrNull() ?: continue
            val d = abs(t - targetTenths)
            if (d <= 25L && d < bestDist) {
                bestDist = d
                bestId = id
            }
        }
        return bestId
    }
}
