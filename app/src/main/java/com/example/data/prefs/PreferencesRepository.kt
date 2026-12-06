package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.galleryDataStore: DataStore<Preferences> by preferencesDataStore(name = "ai_gallery_prefs")

enum class OperatingMode(
    val key: String,
    val title: String,
    val subtitle: String,
    val downloadEstimateLabel: String
) {
    PC_ASSISTED(
        key = "pc_assisted",
        title = "PC First",
        subtitle = "Best quality via Home PC over Wi-Fi. Basic search still works on phone.",
        downloadEstimateLabel = "Optional 485 MB pack"
    ),
    HYBRID(
        key = "hybrid",
        title = "Hybrid",
        subtitle = "Instant search on phone, upgraded to HD whenever your Home PC syncs.",
        downloadEstimateLabel = "Best balance"
    ),
    PHONE_ONLY(
        key = "phone_only",
        title = "Phone Only",
        subtitle = "Everything stays 100% on this phone. No PC or internet needed.",
        downloadEstimateLabel = "No PC needed"
    );

    companion object {
        fun fromKey(key: String?): OperatingMode = entries.firstOrNull { it.key == key } ?: PHONE_ONLY
    }
}

data class UserPreferences(
    val deviceId: String = "android-local",
    val operatingMode: OperatingMode = OperatingMode.PHONE_ONLY,
    val easyViewEnabled: Boolean = false,
    val hideScreenshotsDefault: Boolean = true,
    val captionsEnabledDefault: Boolean = true,
    val onDeviceVisualEnabled: Boolean = true,
    val onDeviceFacesEnabled: Boolean = true,
    val onDeviceVoicePackPreferred: Boolean = true,
    val dismissedTryAlbumCard: Boolean = false,
    val connectedFolderUris: Set<String> = emptySet(),
    val localIndexingPaused: Boolean = false
)

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val DEVICE_ID = stringPreferencesKey("device_id")
        val OPERATING_MODE = stringPreferencesKey("operating_mode")
        val EASY_VIEW = booleanPreferencesKey("easy_view_enabled")
        val HIDE_SCREENSHOTS = booleanPreferencesKey("hide_screenshots_default")
        val CAPTIONS_DEFAULT = booleanPreferencesKey("captions_enabled_default")
        val VISUAL_PACK = booleanPreferencesKey("on_device_visual_enabled")
        val FACES_PACK = booleanPreferencesKey("on_device_faces_enabled")
        val VOICE_PACK = booleanPreferencesKey("on_device_voice_preferred")
        val DISMISSED_TRY_CARD = booleanPreferencesKey("dismissed_try_album_card")
        val CONNECTED_FOLDER_URIS = stringSetPreferencesKey("connected_folder_uris")
        val LOCAL_INDEXING_PAUSED = booleanPreferencesKey("local_indexing_paused")
    }

    val preferences: Flow<UserPreferences> = context.galleryDataStore.data.map { prefs ->
        UserPreferences(
            deviceId = prefs[Keys.DEVICE_ID] ?: "android-local",
            operatingMode = OperatingMode.fromKey(prefs[Keys.OPERATING_MODE]),
            easyViewEnabled = prefs[Keys.EASY_VIEW] ?: false,
            hideScreenshotsDefault = prefs[Keys.HIDE_SCREENSHOTS] ?: true,
            captionsEnabledDefault = prefs[Keys.CAPTIONS_DEFAULT] ?: true,
            onDeviceVisualEnabled = prefs[Keys.VISUAL_PACK] ?: true,
            onDeviceFacesEnabled = prefs[Keys.FACES_PACK] ?: true,
            onDeviceVoicePackPreferred = prefs[Keys.VOICE_PACK] ?: true,
            dismissedTryAlbumCard = prefs[Keys.DISMISSED_TRY_CARD] ?: false,
            connectedFolderUris = prefs[Keys.CONNECTED_FOLDER_URIS] ?: emptySet(),
            localIndexingPaused = prefs[Keys.LOCAL_INDEXING_PAUSED] ?: false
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

    suspend fun setOperatingMode(mode: OperatingMode) {
        context.galleryDataStore.edit { prefs ->
            prefs[Keys.OPERATING_MODE] = mode.key
            // Core on-device AI (OCR, Scenes, Faces & Smiles) always stays active irrespective of mode;
            // only optional downloadable packs (like EmbeddingGemma 2 740M) can be added or deleted.
            prefs[Keys.VISUAL_PACK] = true
            prefs[Keys.FACES_PACK] = true
        }
    }

    suspend fun setEasyViewEnabled(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.EASY_VIEW] = enabled }
    }

    suspend fun setHideScreenshotsDefault(hide: Boolean) {
        context.galleryDataStore.edit { it[Keys.HIDE_SCREENSHOTS] = hide }
    }

    suspend fun setCaptionsEnabledDefault(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.CAPTIONS_DEFAULT] = enabled }
    }

    suspend fun setOnDeviceVisualEnabled(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.VISUAL_PACK] = enabled }
    }

    suspend fun setOnDeviceFacesEnabled(enabled: Boolean) {
        context.galleryDataStore.edit { it[Keys.FACES_PACK] = enabled }
    }

    suspend fun dismissTryAlbumCard() {
        context.galleryDataStore.edit { it[Keys.DISMISSED_TRY_CARD] = true }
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

    suspend fun setLocalIndexingPaused(paused: Boolean) {
        context.galleryDataStore.edit { it[Keys.LOCAL_INDEXING_PAUSED] = paused }
    }
}
