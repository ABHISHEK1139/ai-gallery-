package com.example.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.ai.EmbeddingGemmaEngine
import com.example.ai.OnDeviceAnalyzer
import com.example.data.GalleryRepository
import com.example.data.db.GalleryDatabase
import com.example.data.prefs.OperatingMode
import com.example.data.prefs.PreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background WorkManager job that ensures Core Phone AI (OCR, scenes, faces & smiles)
 * finishes indexing any pending photos across ALL operating modes, and also computes optional
 * EmbeddingGemma 2 740M vectors whenever that optional pack is installed.
 */
class LocalIndexWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefsRepo = PreferencesRepository(applicationContext)
        val prefs = prefsRepo.preferences.first()
        if (prefs.localIndexingPaused) {
            return Result.success()
        }
        val db = GalleryDatabase.create(applicationContext)
        val embeddingEngine = EmbeddingGemmaEngine(applicationContext)
        var analyzer: OnDeviceAnalyzer? = null
        val pausedFlag = AtomicBoolean(prefs.localIndexingPaused)
        val pauseObserverJob: Job = CoroutineScope(Dispatchers.IO).launch {
            try {
                prefsRepo.preferences.collect { latest ->
                    pausedFlag.set(latest.localIndexingPaused)
                }
            } catch (_: CancellationException) {
            } catch (_: Exception) {
            }
        }
        val isPausedCheck: () -> Boolean = { isStopped || pausedFlag.get() }
        return try {
            val repo = GalleryRepository(db)
            analyzer = OnDeviceAnalyzer(applicationContext, repo, embeddingEngine)
            analyzer.analyzePendingOnDevice(
                enableVisual = prefs.onDeviceVisualEnabled,
                enableFaces = prefs.onDeviceFacesEnabled,
                isPaused = isPausedCheck
            )
            if (!isPausedCheck() && embeddingEngine.isModelReady()) {
                analyzer.backfillMissingEmbeddingsOnDevice(isPaused = isPausedCheck)
            }
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        } finally {
            pauseObserverJob.cancel()
            analyzer?.close()
            embeddingEngine.closeEngine()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "ai_gallery_local_index_charging"
        private const val IMMEDIATE_WORK_NAME = "ai_gallery_local_index_immediate"

        fun enqueueImmediatePendingWork(context: Context, isPaused: Boolean = false) {
            val wm = WorkManager.getInstance(context)
            if (isPaused) {
                wm.cancelUniqueWork(IMMEDIATE_WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val req = OneTimeWorkRequestBuilder<LocalIndexWorker>()
                .setConstraints(constraints)
                .build()
            wm.enqueueUniqueWork(IMMEDIATE_WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun scheduleOrCancel(
            context: Context,
            @Suppress("UNUSED_PARAMETER") mode: OperatingMode,
            isPaused: Boolean = false
        ) {
            val wm = WorkManager.getInstance(context)
            if (isPaused) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                wm.cancelUniqueWork(IMMEDIATE_WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = OneTimeWorkRequestBuilder<LocalIndexWorker>()
                .setConstraints(constraints)
                .build()
            wm.enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, req)
        }
    }
}
