package com.example.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.GalleryRepository
import com.example.data.db.GalleryDatabase
import com.example.data.prefs.OperatingMode
import com.example.data.prefs.PreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * Charging + unmetered local Wi-Fi WorkManager job that honors the user's explicit
 * "Auto-sync while charging" consent for paired Home PCs (never runs in Phone Only mode
 * or when a PC's TLS certificate mismatch block is active).
 */
class PcAutoSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefsRepo = PreferencesRepository(applicationContext)
        val prefs = prefsRepo.preferences.first()
        if (prefs.operatingMode == OperatingMode.PHONE_ONLY) {
            return Result.success()
        }

        val db = GalleryDatabase.create(applicationContext)
        val repo = GalleryRepository(db)
        val pcs = repo.dao.getAllPairedPcs().filter {
            it.autoSyncWhileCharging && !it.certMismatchBlocked && !it.sessionToken.startsWith("pin_")
        }
        if (pcs.isEmpty()) return Result.success()

        val client = PcSyncClient(applicationContext, repo)
        val deviceId = prefsRepo.ensureDeviceId()
        var anyTransientFailure = false

        for (pc in pcs) {
            try {
                when (client.syncWithPairedPc(deviceId = deviceId, pc = pc)) {
                    is SyncRunOutcome.Success -> Unit
                    is SyncRunOutcome.CertificateMismatch -> Unit // blocked in DB automatically
                    is SyncRunOutcome.IncompatibleVersion -> Unit
                    is SyncRunOutcome.Error -> anyTransientFailure = true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                anyTransientFailure = true
            }
        }

        return if (anyTransientFailure && runAttemptCount < 2) Result.retry() else Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "ai_gallery_pc_auto_sync_charging"

        fun scheduleOrCancel(context: Context, mode: OperatingMode, hasAutoSyncPc: Boolean) {
            val wm = WorkManager.getInstance(context)
            if (mode == OperatingMode.PHONE_ONLY || !hasAutoSyncPc) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<PcAutoSyncWorker>(2, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()

            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }
    }
}
