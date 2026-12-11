package io.github.stremioauto.data

import android.content.Context
import android.content.SharedPreferences
import io.github.stremioauto.BuildConfig
import io.github.stremioauto.server.BuiltInServerController
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.util.Locale

enum class VideoAspect(val key: String, val label: String) {
    FIT("fit", "Fit"),
    ZOOM("zoom", "Fill (Crop)"),
    STRETCH("stretch", "Stretch");

    companion object {
        fun fromKey(key: String?): VideoAspect = entries.firstOrNull { it.key == key } ?: FIT
    }
}

enum class SubtitleSize(val key: String, val label: String, val fraction: Float) {
    SMALL("small", "Small", 0.045f),
    NORMAL("normal", "Normal", 0.06f),
    LARGE("large", "Large", 0.08f);

    companion object {
        fun fromKey(key: String?): SubtitleSize = entries.firstOrNull { it.key == key } ?: NORMAL
    }
}

class Settings(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    var apiBase: String
        get() {
            if (!BuildConfig.DEBUG) return DEFAULT_API_BASE
            return prefs.getString(KEY_API_BASE, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_API_BASE
        }
        set(value) {
            if (BuildConfig.DEBUG) {
                prefs.edit().putString(KEY_API_BASE, value.trim().ifBlank { null }).apply()
            }
        }

    var testServerUrlOverride: String?
        get() {
            if (!BuildConfig.DEBUG) return null
            return prefs.getString(KEY_TEST_SERVER_OVERRIDE, null)?.takeIf { it.isNotBlank() }
        }
        set(value) {
            if (BuildConfig.DEBUG) {
                val cleaned = value?.trim()?.ifBlank { null }
                if (cleaned == null) prefs.edit().remove(KEY_TEST_SERVER_OVERRIDE).apply()
                else prefs.edit().putString(KEY_TEST_SERVER_OVERRIDE, cleaned).apply()
            }
        }

    fun effectiveServerUrl(context: Context): String =
        testServerUrlOverride ?: BuiltInServerController.ensureStarted(context)

    var downloadWifiOnly: Boolean
        get() = prefs.getBoolean(KEY_DOWNLOAD_WIFI_ONLY, true)
        set(value) { prefs.edit().putBoolean(KEY_DOWNLOAD_WIFI_ONLY, value).apply() }

    var pauseDownloadsWhileStreaming: Boolean
        get() = prefs.getBoolean(KEY_DOWNLOAD_PAUSE_STREAMING, true)
        set(value) { prefs.edit().putBoolean(KEY_DOWNLOAD_PAUSE_STREAMING, value).apply() }

    var downloadThermalProtection: Boolean
        get() = prefs.getBoolean(KEY_DOWNLOAD_THERMAL_PROTECTION, true)
        set(value) { prefs.edit().putBoolean(KEY_DOWNLOAD_THERMAL_PROTECTION, value).apply() }

    var autoDeleteWatchedDownloads: Boolean
        get() = prefs.getBoolean(KEY_DOWNLOAD_AUTO_DELETE_WATCHED, false)
        set(value) { prefs.edit().putBoolean(KEY_DOWNLOAD_AUTO_DELETE_WATCHED, value).apply() }

    /** 0L means unlimited. */
    var downloadStorageLimitBytes: Long
        get() = prefs.getLong(KEY_DOWNLOAD_STORAGE_LIMIT, 0L)
        set(value) { prefs.edit().putLong(KEY_DOWNLOAD_STORAGE_LIMIT, value.coerceAtLeast(0L)).apply() }

    var aspect: VideoAspect
        get() = VideoAspect.fromKey(prefs.getString(KEY_ASPECT, VideoAspect.FIT.key))
        set(value) { prefs.edit().putString(KEY_ASPECT, value.key).apply() }

    var subtitleSize: SubtitleSize
        get() = SubtitleSize.fromKey(prefs.getString(KEY_SUBTITLE_SIZE, SubtitleSize.NORMAL.key))
        set(value) { prefs.edit().putString(KEY_SUBTITLE_SIZE, value.key).apply() }

    var preferredAudioLang: String
        get() = prefs.getString(KEY_AUDIO_LANG, null) ?: Locale.getDefault().language.ifBlank { "en" }
        set(value) { prefs.edit().putString(KEY_AUDIO_LANG, value.trim().lowercase()).apply() }

    var preferredSubtitleLang: String
        get() = prefs.getString(KEY_SUBTITLE_LANG, "off") ?: "off"
        set(value) { prefs.edit().putString(KEY_SUBTITLE_LANG, value.trim().lowercase().ifBlank { "off" }).apply() }

    var autoplayNext: Boolean
        get() = prefs.getBoolean(KEY_AUTOPLAY_NEXT, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTOPLAY_NEXT, value).apply() }

    var resumeOnReconnect: Boolean
        get() = prefs.getBoolean(KEY_RESUME_RECONNECT, true)
        set(value) { prefs.edit().putBoolean(KEY_RESUME_RECONNECT, value).apply() }

    var keepPlayingInBackground: Boolean
        get() = prefs.getBoolean(KEY_KEEP_BACKGROUND, false)
        set(value) { prefs.edit().putBoolean(KEY_KEEP_BACKGROUND, value).apply() }

    var torrentWindowedStreaming: Boolean
        get() = prefs.getBoolean(KEY_TORRENT_WINDOWED, false)
        set(value) { prefs.edit().putBoolean(KEY_TORRENT_WINDOWED, value).apply() }

    var limitCarVideo720p: Boolean
        get() = prefs.getBoolean(KEY_LIMIT_CAR_720P, false)
        set(value) { prefs.edit().putBoolean(KEY_LIMIT_CAR_720P, value).apply() }

    var installIgnoredAt: Long
        get() = prefs.getLong(KEY_INSTALL_IGNORED_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_INSTALL_IGNORED_AT, value).apply() }

    /** When the app last asked GitHub for a newer release (ms since epoch): see Updates. */
    var updateCheckedAt: Long
        get() = prefs.getLong(KEY_UPDATE_CHECKED_AT, 0L)
        set(value) { prefs.edit().putLong(KEY_UPDATE_CHECKED_AT, value).apply() }

    /** The release found by the last check, as its version.json, until it is installed or skipped. */
    var updateFound: String?
        get() = prefs.getString(KEY_UPDATE_FOUND, null)
        set(value) { prefs.edit().putString(KEY_UPDATE_FOUND, value).apply() }

    /** The versionCode the user said not to offer again (the banner's X). */
    var updateSkippedCode: Int
        get() = prefs.getInt(KEY_UPDATE_SKIPPED, 0)
        set(value) { prefs.edit().putInt(KEY_UPDATE_SKIPPED, value).apply() }

    /** The versionCode a notification was last posted for: each release is announced once. */
    var updateNotifiedCode: Int
        get() = prefs.getInt(KEY_UPDATE_NOTIFIED, 0)
        set(value) { prefs.edit().putInt(KEY_UPDATE_NOTIFIED, value).apply() }

    /** Whether the app has asked for the notification permission (asked once, at first launch). */
    var notificationsAsked: Boolean
        get() = prefs.getBoolean(KEY_NOTIFICATIONS_ASKED, false)
        set(value) { prefs.edit().putBoolean(KEY_NOTIFICATIONS_ASKED, value).apply() }

    fun customAddons(): List<AddonDescriptor> {
        val raw = prefs.getString(KEY_CUSTOM_ADDONS, null) ?: return emptyList()
        return parseAddonList(raw)
    }

    fun cachedAccountAddons(authKey: String?): List<AddonDescriptor>? {
        val savedAuth = prefs.getString(KEY_CACHED_ACCOUNT_AUTH, "") ?: ""
        val expectedAuth = authKey.orEmpty()
        if (savedAuth != expectedAuth) return null
        val raw = prefs.getString(KEY_CACHED_ACCOUNT_ADDONS, null) ?: return null
        return parseAddonList(raw).takeIf { it.isNotEmpty() }
    }

    fun saveCachedAccountAddons(addons: List<AddonDescriptor>, authKey: String?) {
        prefs.edit()
            .putString(KEY_CACHED_ACCOUNT_AUTH, authKey.orEmpty())
            .putString(KEY_CACHED_ACCOUNT_ADDONS, stremioJson.encodeToString(addons))
            .apply()
    }

    private fun parseAddonList(raw: String): List<AddonDescriptor> = runCatching {
        val arr = stremioJson.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
        arr.mapNotNull { (it as? JsonObject)?.let(AddonDescriptor::fromJsonObject) }
    }.getOrDefault(emptyList())

    fun addCustomAddon(
        addon: AddonDescriptor,
        replaceSameId: Boolean = true,
        previousUrlsToHide: Set<String> = emptySet(),
    ) {
        val updated = customAddons().filterNot {
            it.transportUrl == addon.transportUrl || (replaceSameId && it.manifest.id == addon.manifest.id)
        } + addon
        val removed = removedAddonUrls().toMutableSet().apply {
            previousUrlsToHide.forEach { oldUrl ->
                if (oldUrl != addon.transportUrl) add(oldUrl)
            }
            remove(addon.transportUrl)
        }
        prefs.edit()
            .putString(KEY_CUSTOM_ADDONS, stremioJson.encodeToString(updated))
            .putStringSet(KEY_REMOVED_ADDONS, removed)
            .apply()
    }

    fun removeAddon(transportUrl: String) {
        val custom = customAddons()
        val wasCustom = custom.any { it.transportUrl == transportUrl }
        val updatedCustom = custom.filterNot { it.transportUrl == transportUrl }
        val removed = removedAddonUrls().toMutableSet()
        if (!wasCustom) removed.add(transportUrl)
        prefs.edit()
            .putString(KEY_CUSTOM_ADDONS, stremioJson.encodeToString(updatedCustom))
            .putStringSet(KEY_REMOVED_ADDONS, removed)
            .apply()
    }

    fun removedAddonUrls(): Set<String> = prefs.getStringSet(KEY_REMOVED_ADDONS, emptySet()).orEmpty()

    fun resetAddons() {
        prefs.edit()
            .remove(KEY_CUSTOM_ADDONS)
            .remove(KEY_REMOVED_ADDONS)
            .remove(KEY_CACHED_ACCOUNT_ADDONS)
            .remove(KEY_CACHED_ACCOUNT_AUTH)
            .apply()
    }

    fun localLibrary(): List<LibraryItem> {
        val raw = prefs.getString(KEY_LOCAL_LIBRARY, null) ?: return emptyList()
        return runCatching { stremioJson.decodeFromString<List<LibraryItem>>(raw) }.getOrDefault(emptyList())
    }

    fun addLocalLibraryItem(item: LibraryItem) {
        val updated = listOf(item) + localLibrary().filterNot { it.id == item.id }
        val removed = removedLibraryIds().toMutableSet().apply { remove(item.id) }
        prefs.edit()
            .putString(KEY_LOCAL_LIBRARY, stremioJson.encodeToString(updated))
            .putStringSet(KEY_REMOVED_LIBRARY, removed)
            .apply()
    }

    fun removeLocalLibraryItem(id: String) {
        val updated = localLibrary().filterNot { it.id == id }
        val removed = removedLibraryIds().toMutableSet().apply { add(id) }
        prefs.edit()
            .putString(KEY_LOCAL_LIBRARY, stremioJson.encodeToString(updated))
            .putStringSet(KEY_REMOVED_LIBRARY, removed)
            .apply()
    }

    fun removedLibraryIds(): Set<String> = prefs.getStringSet(KEY_REMOVED_LIBRARY, emptySet()).orEmpty()

    var lastPlayRequestJson: String?
        get() = prefs.getString(KEY_LAST_PLAY_REQUEST, null)
        set(value) {
            if (value == null) prefs.edit().remove(KEY_LAST_PLAY_REQUEST).apply()
            else prefs.edit().putString(KEY_LAST_PLAY_REQUEST, value).apply()
        }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        const val PREFS_NAME = "stremio_auto_prefs"
        const val DEFAULT_API_BASE = "https://api.strem.io"

        const val KEY_API_BASE = "api_base"
        const val KEY_TEST_SERVER_OVERRIDE = "test_server_url_override"
        const val KEY_DOWNLOAD_WIFI_ONLY = "download_wifi_only"
        const val KEY_DOWNLOAD_PAUSE_STREAMING = "download_pause_while_streaming"
        const val KEY_DOWNLOAD_THERMAL_PROTECTION = "download_thermal_protection"
        const val KEY_DOWNLOAD_AUTO_DELETE_WATCHED = "download_auto_delete_watched"
        const val KEY_DOWNLOAD_STORAGE_LIMIT = "download_storage_limit_bytes"
        const val KEY_ASPECT = "aspect"
        const val KEY_SUBTITLE_SIZE = "subtitle_size"
        const val KEY_AUDIO_LANG = "preferred_audio_lang"
        const val KEY_SUBTITLE_LANG = "preferred_subtitle_lang"
        const val KEY_AUTOPLAY_NEXT = "autoplay_next"
        const val KEY_RESUME_RECONNECT = "resume_on_reconnect"
        const val KEY_KEEP_BACKGROUND = "keep_playing_in_background"
        const val KEY_TORRENT_WINDOWED = "torrent_windowed_streaming"
        const val KEY_LIMIT_CAR_720P = "limit_car_video_720p"
        const val KEY_INSTALL_IGNORED_AT = "install_ignored_at"
        const val KEY_UPDATE_CHECKED_AT = "update_checked_at"
        const val KEY_UPDATE_FOUND = "update_found"
        const val KEY_UPDATE_SKIPPED = "update_skipped_code"
        const val KEY_UPDATE_NOTIFIED = "update_notified_code"
        const val KEY_NOTIFICATIONS_ASKED = "notifications_asked"
        const val KEY_CUSTOM_ADDONS = "custom_addons"
        const val KEY_REMOVED_ADDONS = "removed_addons"
        const val KEY_CACHED_ACCOUNT_ADDONS = "cached_account_addons"
        const val KEY_CACHED_ACCOUNT_AUTH = "cached_account_addons_auth"
        const val KEY_LOCAL_LIBRARY = "local_library_json"
        const val KEY_REMOVED_LIBRARY = "removed_library_ids"
        const val KEY_LAST_PLAY_REQUEST = "last_play_request"
    }
}
