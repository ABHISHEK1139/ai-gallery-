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
import com.example.data.prefs.PreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Charging + unmetered local Wi-Fi WorkManager job that honors the user's explicit
 * "Auto-sync while charging" consent for paired Home PCs (never runs when a PC's TLS
 * certificate mismatch block is active).
 */
class PcAutoSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefsRepo = PreferencesRepository(applicationContext)
        val db = GalleryDatabase.create(applicationContext)
        val repo = GalleryRepository(db)
        val selfHealEngine = com.example.ai.EmbeddingGemmaEngine(applicationContext)
        try {
            runCatching {
                repo.runSelfHealingPass(
                    isSyncActive = false,
                    prefsRepo = prefsRepo,
                    embeddingEngine = selfHealEngine
                )
            }
        } finally {
            runCatching { selfHealEngine.closeEngine() }
        }
        val pcs = repo.dao.getAllPairedPcs().filter {
            it.autoSyncWhileCharging &&
                !it.certMismatchBlocked &&
                com.example.security.SecureTokenCipher.hasUsableSessionToken(it.sessionToken)
        }
        if (pcs.isEmpty()) return Result.success()

        val client = PcSyncClient(applicationContext, repo)
        val deviceId = prefsRepo.ensureDeviceId()

        val discoveredHosts: List<DiscoveredPcHost> = try {
            val latest = mutableListOf<DiscoveredPcHost>()
            withTimeoutOrNull(3_000L) {
                client.discoverLocalHelpers().collect { hosts ->
                    if (hosts.isNotEmpty()) {
                        latest.clear()
                        latest.addAll(hosts)
                    }
                }
            }
            latest
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            emptyList()
        }

        var anyTransientFailure = false

        for (pc in pcs) {
            val basePcName = pc.pcName.substringBefore(" (").trim()
            val matchedHost = discoveredHosts.firstOrNull { d ->
                (!d.pcId.isNullOrBlank() && d.pcId == pc.pcId) ||
                    (!d.tlsSha256.isNullOrBlank() && d.tlsSha256.equals(pc.tlsSha256, ignoreCase = true)) ||
                    d.serviceName.equals(basePcName, ignoreCase = true)
            }?.host

            try {
                val outcome = withTimeoutOrNull(10L * 60_000L) {
                    client.syncWithPairedPc(
                        deviceId = deviceId,
                        pc = pc,
                        resolvedHostOverride = matchedHost
                    )
                }
                when (outcome) {
                    is SyncRunOutcome.Success -> Unit
                    is SyncRunOutcome.CertificateMismatch -> Unit
                    is SyncRunOutcome.IncompatibleVersion -> Unit
                    is SyncRunOutcome.Error, null -> anyTransientFailure = true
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

        fun scheduleOrCancel(context: Context, hasAutoSyncPc: Boolean) {
            val wm = try {
                WorkManager.getInstance(context)
            } catch (_: IllegalStateException) {
                return
            }
            if (!hasAutoSyncPc) {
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
