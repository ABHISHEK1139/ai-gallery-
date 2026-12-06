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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Charging + unmetered local Wi-Fi WorkManager job that honors the user's explicit
 * "Auto-sync while charging" consent for paired Home PCs (never runs in Phone Only mode
 * or when a PC's TLS certificate mismatch block is active).
 * Resolves fresh DHCP hosts over mDNS by stable pc_id/tls_sha256 (R25) and bounds each PC's
 * runtime so one slow PC never stalls subsequent paired PCs (SYNC-NEW-M6).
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

        // GalleryDatabase.create returns the process-wide shared singleton instance (never leaks a second DB)
        val db = GalleryDatabase.create(applicationContext)
        val repo = GalleryRepository(db)
        val pcs = repo.dao.getAllPairedPcs().filter {
            it.autoSyncWhileCharging && !it.certMismatchBlocked && !it.sessionToken.startsWith("pin_")
        }
        if (pcs.isEmpty()) return Result.success()

        val client = PcSyncClient(applicationContext, repo)
        val deviceId = prefsRepo.ensureDeviceId()

        // Quick identity-verified mDNS rediscovery so DHCP IP changes work automatically in background (R25)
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
                // Bound each PC to 10 minutes so a stalled PC cannot block other paired PCs (SYNC-NEW-M6)
                val outcome = withTimeoutOrNull(10L * 60_000L) {
                    client.syncWithPairedPc(
                        deviceId = deviceId,
                        pc = pc,
                        resolvedHostOverride = matchedHost
                    )
                }
                when (outcome) {
                    is SyncRunOutcome.Success -> Unit
                    is SyncRunOutcome.CertificateMismatch -> Unit // blocked in DB automatically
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
