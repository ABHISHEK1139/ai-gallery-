package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import java.util.UUID

private val Context.galleryDataStore: DataStore<Preferences> by preferencesDataStore(name = "ai_gallery_pc_prefs")

enum class AppThemeMode(val key: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark");

    companion object {
        fun fromKey(key: String?): AppThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

data class UserPreferences(
    val deviceId: String = "android-local",
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val gridColumns: Int = 3, // 2 (Large), 3 (Comfortable), 4 (Dense)
    val largeThumbnailsEnabled: Boolean = false,
    val reducedMotionEnabled: Boolean = false,
    val showTechnicalSearchDetails: Boolean = false,
    val hideScreenshotsDefault: Boolean = true,
    val captionsEnabledDefault: Boolean = true,
    val dismissedPendingBannerCount: Int = 0,
    val connectedFolderUris: Set<String> = emptySet(),
    val recentSearches: List<String> = emptyList()
) {
    val effectiveGridColumns: Int
        get() = if (largeThumbnailsEnabled) 2 else gridColumns.coerceIn(2, 4)
}

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val DEVICE_ID = stringPreferencesKey("device_id")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val GRID_COLUMNS = intPreferencesKey("grid_columns")
        val LARGE_THUMBNAILS = booleanPreferencesKey("large_thumbnails_enabled")
        val REDUCED_MOTION = booleanPreferencesKey("reduced_motion_enabled")
        val TECHNICAL_SEARCH_DETAILS = booleanPreferencesKey("show_technical_search_details")
        val HIDE_SCREENSHOTS = booleanPreferencesKey("hide_screenshots_default")
        val CAPTIONS_DEFAULT = booleanPreferencesKey("captions_enabled_default")
        val DISMISSED_PENDING_BANNER_COUNT = intPreferencesKey("dismissed_pending_banner_count")
        val CONNECTED_FOLDER_URIS = stringSetPreferencesKey("connected_folder_uris")
        val RECENT_SEARCHES_JSON = stringPreferencesKey("recent_searches_json")
        val PENDING_DELETED_HASHES = stringSetPreferencesKey("pending_deleted_file_hashes")
        val MEDIA_AUTO_RETRY_JSON = stringPreferencesKey("media_auto_retry_json")
    }

    val preferences: Flow<UserPreferences> = context.galleryDataStore.data.map { prefs ->
        UserPreferences(
            deviceId = prefs[Keys.DEVICE_ID] ?: "android-local",
            themeMode = AppThemeMode.fromKey(prefs[Keys.THEME_MODE]),
            gridColumns = (prefs[Keys.GRID_COLUMNS] ?: 3).coerceIn(2, 4),
            largeThumbnailsEnabled = prefs[Keys.LARGE_THUMBNAILS] ?: false,
            reducedMotionEnabled = prefs[Keys.REDUCED_MOTION] ?: false,
            showTechnicalSearchDetails = prefs[Keys.TECHNICAL_SEARCH_DETAILS] ?: false,
            hideScreenshotsDefault = prefs[Keys.HIDE_SCREENSHOTS] ?: true,
            captionsEnabledDefault = prefs[Keys.CAPTIONS_DEFAULT] ?: true,
            dismissedPendingBannerCount = prefs[Keys.DISMISSED_PENDING_BANNER_COUNT] ?: 0,
            connectedFolderUris = prefs[Keys.CONNECTED_FOLDER_URIS] ?: emptySet(),
            recentSearches = parseRecentSearches(prefs[Keys.RECENT_SEARCHES_JSON])
        )
    }

    suspend fun ensureDeviceId(): String {
        var resolved = "android-local"
        context.galleryDataStore.edit { prefs ->
            val existing = prefs[Keys.DEVICE_ID]
            if (existing.isNullOrBlank()) {
                val created = "and-${UUID.randomUUID().toString().take(8)}"
                prefs[Keys.DEVICE_ID] = created
                resolved = created
            } else {
                resolved = existing
            }
        }
        return resolved
    }

    suspend fun setThemeMode(mode: AppThemeMode) {
        context.galleryDataStore.edit { it[Keys.THEME_MODE] = mode.key }
    }

    suspend fun setGridColumns(columns: Int) {
        val clamped = columns.coerceIn(2, 4)
        context.galleryDataStore.edit { prefs ->
            prefs[Keys.GRID_COLUMNS] = clamped
            if (clamped != 2) {
                prefs[Keys.LARGE_THUMBNAILS] = false
            }
        }
    }

    suspend fun setLargeThumbnailsEnabled(enabled: Boolean) {
        context.galleryDataStore.edit { prefs ->
            prefs[Keys.LARGE_THUMBNAILS] = enabled
            if (enabled) prefs[Keys.GRID_COLUMNS] = 2
        }
    }

    suspend fun setReducedMotionEnabled(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.REDUCED_MOTION] = enabled }
    }

    suspend fun setShowTechnicalSearchDetails(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.TECHNICAL_SEARCH_DETAILS] = enabled }
    }

    suspend fun setHideScreenshotsDefault(hide: Boolean) {
        context.galleryDataStore.edit { it[Keys.HIDE_SCREENSHOTS] = hide }
    }

    suspend fun setCaptionsEnabledDefault(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.CAPTIONS_DEFAULT] = enabled }
    }

    suspend fun dismissPendingBanner(currentPendingCount: Int) {
        context.galleryDataStore.edit { it[Keys.DISMISSED_PENDING_BANNER_COUNT] = currentPendingCount }
    }

    suspend fun resetDismissedPendingBanner() {
        context.galleryDataStore.edit { it[Keys.DISMISSED_PENDING_BANNER_COUNT] = 0 }
    }

    suspend fun addConnectedFolderUri(uriString: String) {
        context.galleryDataStore.edit { prefs ->
            val current = prefs[Keys.CONNECTED_FOLDER_URIS] ?: emptySet()
            prefs[Keys.CONNECTED_FOLDER_URIS] = current + uriString
        }
    }

    suspend fun removeConnectedFolderUri(uriString: String) {
        context.galleryDataStore.edit { prefs ->
            val current = prefs[Keys.CONNECTED_FOLDER_URIS] ?: emptySet()
            prefs[Keys.CONNECTED_FOLDER_URIS] = current - uriString
        }
    }

    suspend fun addRecentSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return
        context.galleryDataStore.edit { prefs ->
            val existing = parseRecentSearches(prefs[Keys.RECENT_SEARCHES_JSON])
            val updated = buildList {
                add(trimmed)
                existing.forEach { prev ->
                    if (!prev.equals(trimmed, ignoreCase = true) && size < 8) {
                        add(prev)
                    }
                }
            }
            prefs[Keys.RECENT_SEARCHES_JSON] = JSONArray(updated).toString()
        }
    }

    suspend fun removeRecentSearch(query: String) {
        context.galleryDataStore.edit { prefs ->
            val existing = parseRecentSearches(prefs[Keys.RECENT_SEARCHES_JSON])
            val updated = existing.filterNot { it.equals(query, ignoreCase = true) }
            prefs[Keys.RECENT_SEARCHES_JSON] = JSONArray(updated).toString()
        }
    }

    suspend fun clearRecentSearches() {
        context.galleryDataStore.edit { it.remove(Keys.RECENT_SEARCHES_JSON) }
    }

    suspend fun addPendingDeletedHashes(hashes: Collection<String>) {
        val clean = hashes.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        if (clean.isEmpty()) return
        context.galleryDataStore.edit { prefs ->
            val current = prefs[Keys.PENDING_DELETED_HASHES] ?: emptySet()
            prefs[Keys.PENDING_DELETED_HASHES] = current + clean
        }
    }

    suspend fun removePendingDeletedHashes(hashes: Collection<String>) {
        val clean = hashes.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        if (clean.isEmpty()) return
        context.galleryDataStore.edit { prefs ->
            val current = prefs[Keys.PENDING_DELETED_HASHES] ?: emptySet()
            val remaining = current - clean
            if (remaining.isEmpty()) prefs.remove(Keys.PENDING_DELETED_HASHES)
            else prefs[Keys.PENDING_DELETED_HASHES] = remaining
        }
    }

    suspend fun getPendingDeletedHashes(): Set<String> {
        return context.galleryDataStore.data.first()[Keys.PENDING_DELETED_HASHES] ?: emptySet()
    }

    /**
     * Reads per-file bounded auto-retry states (`fileHash -> (attempts, lastRetryMs)`) used by
     * background self-healing to retry transient failed items with safe exponential backoff
     * while quarantining persistently unreadable files after [MAX_AUTO_RETRIES].
     */
    suspend fun getMediaAutoRetryStates(): Map<String, Pair<Int, Long>> {
        val raw = context.galleryDataStore.data.first()[Keys.MEDIA_AUTO_RETRY_JSON] ?: return emptyMap()
        return parseAutoRetryMap(raw)
    }

    suspend fun recordMediaAutoRetryAttempt(hashes: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        val clean = hashes.map { it.trim().lowercase() }.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        context.galleryDataStore.edit { prefs ->
            val map = parseAutoRetryMap(prefs[Keys.MEDIA_AUTO_RETRY_JSON]).toMutableMap()
            for (h in clean) {
                val prev = map[h]?.first ?: 0
                map[h] = (prev + 1) to nowMs
            }
            prefs[Keys.MEDIA_AUTO_RETRY_JSON] = encodeAutoRetryMap(map)
        }
    }

    suspend fun clearMediaAutoRetryStates(hashes: Collection<String>? = null) {
        context.galleryDataStore.edit { prefs ->
            if (hashes == null) {
                prefs.remove(Keys.MEDIA_AUTO_RETRY_JSON)
            } else {
                val removeSet = hashes.map { it.trim().lowercase() }.toSet()
                val map = parseAutoRetryMap(prefs[Keys.MEDIA_AUTO_RETRY_JSON]).toMutableMap()
                removeSet.forEach { map.remove(it) }
                if (map.isEmpty()) prefs.remove(Keys.MEDIA_AUTO_RETRY_JSON)
                else prefs[Keys.MEDIA_AUTO_RETRY_JSON] = encodeAutoRetryMap(map)
            }
        }
    }

    private fun parseAutoRetryMap(raw: String?): Map<String, Pair<Int, Long>> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val obj = org.json.JSONObject(raw)
            val out = LinkedHashMap<String, Pair<Int, Long>>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val entry = obj.optJSONObject(k) ?: continue
                val attempts = entry.optInt("a", 0).coerceAtLeast(0)
                val lastMs = entry.optLong("t", 0L).coerceAtLeast(0L)
                if (attempts > 0) out[k] = attempts to lastMs
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun encodeAutoRetryMap(map: Map<String, Pair<Int, Long>>): String {
        val obj = org.json.JSONObject()
        // Keep map bounded to the 500 most recent entries so preferences stay compact.
        map.entries.sortedByDescending { it.value.second }.take(500).forEach { (k, v) ->
            obj.put(k, org.json.JSONObject().apply {
                put("a", v.first)
                put("t", v.second)
            })
        }
        return obj.toString()
    }

    private fun parseRecentSearches(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotBlank()) add(v)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
