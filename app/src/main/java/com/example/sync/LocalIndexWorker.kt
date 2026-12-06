package com.example.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.ai.OnDeviceAnalyzer
import com.example.data.GalleryRepository
import com.example.data.db.GalleryDatabase
import com.example.data.prefs.OperatingMode
import com.example.data.prefs.PreferencesRepository
import kotlinx.coroutines.flow.first

/**
 * Charging-constrained WorkManager job that ensures Core Phone AI (OCR, scenes, faces & smiles)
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
        val db = GalleryDatabase.create(applicationContext)
        val embeddingEngine = com.example.ai.EmbeddingGemmaEngine(applicationContext)
        return try {
            val repo = GalleryRepository(db)
            val analyzer = OnDeviceAnalyzer(applicationContext, repo, embeddingEngine)
            analyzer.analyzePendingOnDevice(
                enableVisual = prefs.onDeviceVisualEnabled,
                enableFaces = prefs.onDeviceFacesEnabled
            )
            if (embeddingEngine.isModelReady()) {
                analyzer.backfillMissingEmbeddingsOnDevice()
            }
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        } finally {
            embeddingEngine.closeEngine()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "ai_gallery_local_index_charging"

        fun scheduleOrCancel(context: Context, @Suppress("UNUSED_PARAMETER") mode: OperatingMode) {
            val wm = WorkManager.getInstance(context)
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
