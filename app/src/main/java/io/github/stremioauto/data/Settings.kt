package io.github.stremioauto.data

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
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

enum class SubtitleColor(val key: String, val label: String, val argb: Int) {
    WHITE("white", "White", Color.WHITE),
    YELLOW("yellow", "Yellow", 0xFFFFE066.toInt()),
    CYAN("cyan", "Cyan", 0xFF80F0FF.toInt());

    companion object {
        fun fromKey(key: String?): SubtitleColor = entries.firstOrNull { it.key == key } ?: WHITE
    }
}

enum class SubtitleBgOpacity(val key: String, val label: String, val argb: Int) {
    NONE("none", "None", Color.TRANSPARENT),
    SEMI("semi", "Semi-transparent", 0x99000000.toInt()),
    SOLID("solid", "Solid", 0xE6000000.toInt());

    companion object {
        fun fromKey(key: String?): SubtitleBgOpacity = entries.firstOrNull { it.key == key } ?: SEMI
    }
}

enum class SubtitleEdge(val key: String, val label: String, val captionEdgeType: Int) {
    OUTLINE("outline", "Outline", 1),
    SHADOW("shadow", "Drop shadow", 2),
    NONE("none", "None", 0);

    companion object {
        fun fromKey(key: String?): SubtitleEdge = entries.firstOrNull { it.key == key } ?: OUTLINE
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

    var subtitleColor: SubtitleColor
        get() = SubtitleColor.fromKey(prefs.getString(KEY_SUBTITLE_COLOR, SubtitleColor.WHITE.key))
        set(value) { prefs.edit().putString(KEY_SUBTITLE_COLOR, value.key).apply() }

    var subtitleBgOpacity: SubtitleBgOpacity
        get() = SubtitleBgOpacity.fromKey(prefs.getString(KEY_SUBTITLE_BG, SubtitleBgOpacity.SEMI.key))
        set(value) { prefs.edit().putString(KEY_SUBTITLE_BG, value.key).apply() }

    var subtitleEdge: SubtitleEdge
        get() = SubtitleEdge.fromKey(prefs.getString(KEY_SUBTITLE_EDGE, SubtitleEdge.OUTLINE.key))
        set(value) { prefs.edit().putString(KEY_SUBTITLE_EDGE, value.key).apply() }

    var autoPickStreamEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PICK_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_PICK_ENABLED, value).apply() }

    /** 0 = Any (4K), 1080 = 1080p, 720 = 720p. */
    var autoPickMaxResolution: Int
        get() = prefs.getInt(KEY_AUTO_PICK_MAX_RES, 1080)
        set(value) { prefs.edit().putInt(KEY_AUTO_PICK_MAX_RES, value).apply() }

    /** 0 = Any size. */
    var autoPickMaxSizeGb: Int
        get() = prefs.getInt(KEY_AUTO_PICK_MAX_SIZE_GB, 0)
        set(value) { prefs.edit().putInt(KEY_AUTO_PICK_MAX_SIZE_GB, value.coerceAtLeast(0)).apply() }

    var autoPickPreferDebrid: Boolean
        get() = prefs.getBoolean(KEY_AUTO_PICK_PREFER_DEBRID, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_PICK_PREFER_DEBRID, value).apply() }

    var autoPickMinSeeders: Int
        get() = prefs.getInt(KEY_AUTO_PICK_MIN_SEEDERS, 5)
        set(value) { prefs.edit().putInt(KEY_AUTO_PICK_MIN_SEEDERS, value.coerceAtLeast(0)).apply() }

    fun autoPickPrefs(): AutoPickPrefs = AutoPickPrefs(
        maxResolution = autoPickMaxResolution,
        maxSizeGb = autoPickMaxSizeGb,
        preferDebrid = autoPickPreferDebrid,
        minSeeders = autoPickMinSeeders,
    )

    var autoFailoverEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_FAILOVER, true)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_FAILOVER, value).apply() }

    var audioOnlyDriveModeInCar: Boolean
        get() = prefs.getBoolean(KEY_AUDIO_ONLY_DRIVE_MODE, false)
        set(value) { prefs.edit().putBoolean(KEY_AUDIO_ONLY_DRIVE_MODE, value).apply() }

    var skipIntroEnabled: Boolean
        get() = prefs.getBoolean(KEY_SKIP_INTRO_ENABLED, true)
        set(value) { prefs.edit().putBoolean(KEY_SKIP_INTRO_ENABLED, value).apply() }

    var autoSkipIntro: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SKIP_INTRO, false)
        set(value) { prefs.edit().putBoolean(KEY_AUTO_SKIP_INTRO, value).apply() }

    fun searchHistory(): List<String> {
        val raw = prefs.getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        return runCatching { stremioJson.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
    }

    fun addSearchHistory(query: String) {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return
        val lower = cleaned.lowercase()
        if (lower.contains("://") || lower.contains("manifest.json")) return
        val updated = listOf(cleaned) + searchHistory().filterNot { it.equals(cleaned, ignoreCase = true) }
        prefs.edit().putString(KEY_SEARCH_HISTORY, stremioJson.encodeToString(updated.take(MAX_SEARCH_HISTORY))).apply()
    }

    fun removeSearchHistory(query: String) {
        val updated = searchHistory().filterNot { it.equals(query.trim(), ignoreCase = true) }
        prefs.edit().putString(KEY_SEARCH_HISTORY, stremioJson.encodeToString(updated)).apply()
    }

    fun clearSearchHistory() {
        prefs.edit().remove(KEY_SEARCH_HISTORY).apply()
    }

    var homeRowOrder: List<String>
        get() {
            val raw = prefs.getString(KEY_HOME_ROW_ORDER, null) ?: return emptyList()
            return runCatching { stremioJson.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
        }
        set(value) {
            prefs.edit().putString(KEY_HOME_ROW_ORDER, stremioJson.encodeToString(value)).apply()
        }

    var hiddenHomeRows: Set<String>
        get() = prefs.getStringSet(KEY_HIDDEN_HOME_ROWS, emptySet()).orEmpty().toSet()
        set(value) {
            prefs.edit().putStringSet(KEY_HIDDEN_HOME_ROWS, value.toSet()).apply()
        }

    fun applyHomeRowPreferences(refs: List<CatalogRef>): List<CatalogRef> {
        val hidden = hiddenHomeRows
        val visible = refs.filterNot { it.key in hidden }
        val order = homeRowOrder
        if (order.isEmpty()) return visible
        val rank = order.withIndex().associate { (i, key) -> key to i }
        return visible.withIndex()
            .sortedWith(compareBy<IndexedValue<CatalogRef>>({ rank[it.value.key] ?: Int.MAX_VALUE }, { it.index }))
            .map { it.value }
    }

    fun resetHomeRowPreferences() {
        prefs.edit()
            .remove(KEY_HOME_ROW_ORDER)
            .remove(KEY_HIDDEN_HOME_ROWS)
            .apply()
    }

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
        const val KEY_SUBTITLE_COLOR = "subtitle_color"
        const val KEY_SUBTITLE_BG = "subtitle_bg_opacity"
        const val KEY_SUBTITLE_EDGE = "subtitle_edge"
        const val KEY_AUTO_PICK_ENABLED = "auto_pick_stream_enabled"
        const val KEY_AUTO_PICK_MAX_RES = "auto_pick_max_res"
        const val KEY_AUTO_PICK_MAX_SIZE_GB = "auto_pick_max_size_gb"
        const val KEY_AUTO_PICK_PREFER_DEBRID = "auto_pick_prefer_debrid"
        const val KEY_AUTO_PICK_MIN_SEEDERS = "auto_pick_min_seeders"
        const val KEY_AUTO_FAILOVER = "auto_failover_enabled"
        const val KEY_AUDIO_ONLY_DRIVE_MODE = "audio_only_drive_mode_car"
        const val KEY_SKIP_INTRO_ENABLED = "skip_intro_enabled"
        const val KEY_AUTO_SKIP_INTRO = "auto_skip_intro"
        const val KEY_SEARCH_HISTORY = "search_history_json"
        const val MAX_SEARCH_HISTORY = 12
        const val KEY_HOME_ROW_ORDER = "home_row_order_json"
        const val KEY_HIDDEN_HOME_ROWS = "hidden_home_rows"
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
