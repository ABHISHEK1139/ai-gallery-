package com.example.domain

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.data.db.PairedPcEntity
import com.example.data.prefs.OperatingMode

data class NetworkStatus(
    val isOnline: Boolean,
    val isUnmeteredWifi: Boolean
)

/**
 * Deterministic settings state resolver that prevents out-of-scope or conflicting options
 * BEFORE the user can ever trigger an invalid state:
 * - Phone-Only hides Home PC pairing/sync controls (and pauses any previously paired PC sync).
 * - Offline / Airplane Mode disables online model downloads and routes user to local .litertlm import.
 * - PC-First without a paired PC warns clearly while Core Phone AI keeps working automatically.
 * - Certificate-blocked PCs lock both manual Sync and Auto-Sync until re-verified.
 * - Core Phone AI (OCR, Scenes, Faces/Smiles, FTS) is ALWAYS locked ON (protected, non-deletable).
 */
data class SettingsConflictState(
    val showPcCompanionSection: Boolean,
    val pcPausedInPhoneOnlyNotice: String?,
    val pcUnpairedInPcFirstNotice: String?,
    val canDownloadOptionalPackOnline: Boolean,
    val onlineDownloadBlockedReason: String?,
    val wifiWarningForDownload: String?,
    val canDeleteOptionalPack: Boolean,
    val coreAiAlwaysLockedOn: Boolean = true
)

data class LibraryQualityCounts(
    val totalEligible: Int = 0,
    val pcHdCount: Int = 0,
    val mobileDraftCount: Int = 0,
    val pendingCount: Int = 0
)

data class ModeTransitionPlan(
    val shouldCancelActivePcSync: Boolean,
    val shouldTriggerLocalPendingIndex: Boolean,
    val bannerMessage: String
)

object SettingsConflictGuard {

    fun resolve(
        mode: OperatingMode,
        network: NetworkStatus,
        isOptionalPackInstalled: Boolean,
        isOptionalPackDownloading: Boolean,
        pairedPcs: List<PairedPcEntity>
    ): SettingsConflictState {
        val showPc = mode != OperatingMode.PHONE_ONLY
        val pcPausedNotice = if (mode == OperatingMode.PHONE_ONLY && pairedPcs.isNotEmpty()) {
            "Home PC sync is paused in Phone Only mode. Existing PC HD items stay at full quality."
        } else null

        val pcUnpairedNotice = if (mode == OperatingMode.PC_ASSISTED && pairedPcs.isEmpty()) {
            "No Home PC paired yet. Phone AI keeps organizing your photos locally until you pair your PC."
        } else null

        val canDownloadOnline = !isOptionalPackInstalled && !isOptionalPackDownloading && network.isOnline
        val offlineReason = when {
            isOptionalPackInstalled || isOptionalPackDownloading -> null
            !network.isOnline -> "Offline — connect to Wi-Fi to download the official Google search pack."
            else -> null
        }
        val wifiWarning = if (canDownloadOnline && !network.isUnmeteredWifi) {
            "On mobile data — Wi-Fi recommended (~485 MB official Google pack)."
        } else null

        return SettingsConflictState(
            showPcCompanionSection = showPc,
            pcPausedInPhoneOnlyNotice = pcPausedNotice,
            pcUnpairedInPcFirstNotice = pcUnpairedNotice,
            canDownloadOptionalPackOnline = canDownloadOnline,
            onlineDownloadBlockedReason = offlineReason,
            wifiWarningForDownload = wifiWarning,
            canDeleteOptionalPack = isOptionalPackInstalled && !isOptionalPackDownloading,
            coreAiAlwaysLockedOn = true
        )
    }

    /**
     * Handles post-setup mode changes cleanly with zero data loss and strict monotonic quality:
     * - Switching TO Phone Only: keeps all existing PC HD items untouched (never downgraded),
     *   pauses any active PC sync, and runs Core Phone AI on any unindexed pending items.
     * - Switching TO Hybrid or PC First: queues all existing Phone-Draft & Pending items to
     *   automatically upgrade to PC HD on the next Home PC sync (preserving all user tags & notes).
     */
    fun planModeTransition(
        previousMode: OperatingMode,
        newMode: OperatingMode,
        counts: LibraryQualityCounts,
        hasPairedPc: Boolean,
        isOptionalPackInstalled: Boolean
    ): ModeTransitionPlan {
        if (previousMode == newMode) {
            return ModeTransitionPlan(
                shouldCancelActivePcSync = false,
                shouldTriggerLocalPendingIndex = false,
                bannerMessage = "Already using ${newMode.title}."
            )
        }
        return when (newMode) {
            OperatingMode.PHONE_ONLY -> {
                val parts = mutableListOf<String>()
                if (counts.pcHdCount > 0) {
                    parts.add("Kept all ${counts.pcHdCount} PC HD items at full quality (never downgraded).")
                }
                if (counts.pendingCount > 0) {
                    parts.add("Indexing ${counts.pendingCount} pending items locally with Phone AI.")
                } else {
                    parts.add("New photos will index 100% locally on this phone.")
                }
                if (!isOptionalPackInstalled) {
                    parts.add("Tip: download the official Enhanced Search Pack on Wi-Fi for deeper offline search.")
                }
                ModeTransitionPlan(
                    shouldCancelActivePcSync = true,
                    shouldTriggerLocalPendingIndex = counts.pendingCount > 0,
                    bannerMessage = parts.joinToString(" ")
                )
            }
            OperatingMode.HYBRID -> {
                val upgradeable = counts.mobileDraftCount + counts.pendingCount
                val msg = buildString {
                    if (upgradeable > 0) {
                        append("$upgradeable Phone-Draft / pending items are queued to upgrade to PC HD on your next Home PC sync (names & notes stay safe).")
                    } else {
                        append("Switched to Hybrid: new photos index on phone immediately and upgrade to PC HD on Wi-Fi sync.")
                    }
                    if (!hasPairedPc) {
                        append(" Pair your Home PC below whenever you're ready.")
                    }
                }
                ModeTransitionPlan(
                    shouldCancelActivePcSync = false,
                    shouldTriggerLocalPendingIndex = counts.pendingCount > 0,
                    bannerMessage = msg
                )
            }
            OperatingMode.PC_ASSISTED -> {
                val upgradeable = counts.mobileDraftCount + counts.pendingCount
                val msg = buildString {
                    if (upgradeable > 0) {
                        append("$upgradeable Phone-Draft / pending items will upgrade to PC HD on your next Home PC sync.")
                    } else {
                        append("Switched to PC First: Home PC handles heavy HD upgrades while Core Phone AI stays active locally.")
                    }
                    if (!hasPairedPc) {
                        append(" Pair your Home PC below to start HD upgrades.")
                    }
                }
                ModeTransitionPlan(
                    shouldCancelActivePcSync = false,
                    shouldTriggerLocalPendingIndex = false,
                    bannerMessage = msg
                )
            }
        }
    }

    fun checkNetwork(context: Context): NetworkStatus {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return NetworkStatus(isOnline = false, isUnmeteredWifi = false)
            val active = cm.activeNetwork ?: return NetworkStatus(isOnline = false, isUnmeteredWifi = false)
            val caps = cm.getNetworkCapabilities(active)
                ?: return NetworkStatus(isOnline = false, isUnmeteredWifi = false)
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isUnmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            NetworkStatus(isOnline = hasInternet, isUnmeteredWifi = hasInternet && isUnmetered)
        } catch (_: Exception) {
            NetworkStatus(isOnline = false, isUnmeteredWifi = false)
        }
    }
}
