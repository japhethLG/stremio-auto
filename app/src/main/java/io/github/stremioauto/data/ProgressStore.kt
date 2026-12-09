package io.github.stremioauto.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.encodeToString
import java.time.Instant

interface ProgressStorage {
    fun read(): String?
    fun write(json: String)
}

interface WatchedStorage {
    fun readIds(): Set<String>
    fun writeIds(ids: Set<String>)
}

class PrefsProgressStorage(private val prefs: SharedPreferences) : ProgressStorage {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE))

    override fun read(): String? = prefs.getString(KEY_PROGRESS, null)
    override fun write(json: String) {
        prefs.edit().putString(KEY_PROGRESS, json).apply()
    }

    companion object {
        private const val KEY_PROGRESS = "progress_entries_json"
    }
}

class PrefsWatchedStorage(private val prefs: SharedPreferences) : WatchedStorage {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE))

    override fun readIds(): Set<String> = prefs.getStringSet(KEY_WATCHED_IDS, emptySet()).orEmpty().toSet()

    override fun writeIds(ids: Set<String>) {
        prefs.edit().putStringSet(KEY_WATCHED_IDS, ids.toSet()).apply()
    }

    companion object {
        private const val KEY_WATCHED_IDS = "watched_video_ids"
    }
}

class InMemoryProgressStorage : ProgressStorage {
    private var data: String? = null
    override fun read(): String? = data
    override fun write(json: String) { data = json }
}

class InMemoryWatchedStorage : WatchedStorage {
    private var ids: Set<String> = emptySet()
    override fun readIds(): Set<String> = ids
    override fun writeIds(ids: Set<String>) { this.ids = ids.toSet() }
}

class ProgressStore(
    private val storage: ProgressStorage,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val resumeMinMs: Long = DEFAULT_RESUME_MIN_MS,
    private val watchedStorage: WatchedStorage = InMemoryWatchedStorage(),
) {
    constructor(context: Context) : this(
        storage = PrefsProgressStorage(context),
        watchedStorage = PrefsWatchedStorage(context),
    )

    @Synchronized
    private fun loadMap(): MutableMap<String, ContinueWatchingEntry> {
        val raw = storage.read() ?: return linkedMapOf()
        return runCatching {
            stremioJson.decodeFromString<Map<String, ContinueWatchingEntry>>(raw).toMutableMap()
        }.getOrDefault(linkedMapOf())
    }

    @Synchronized
    private fun saveMap(map: Map<String, ContinueWatchingEntry>) {
        storage.write(stremioJson.encodeToString(map))
    }

    @Synchronized
    fun record(
        request: PlayRequest,
        positionMs: Long,
        durationMs: Long,
    ) {
        val map = loadMap()
        val safePos = positionMs.coerceAtLeast(0L)
        if (isWatched(safePos, durationMs)) {
            map.remove(request.videoId)
            saveMap(map)
            val watched = watchedStorage.readIds().toMutableSet()
            if (watched.add(request.videoId)) watchedStorage.writeIds(watched)
            return
        }
        if (safePos > 0L) {
            val watched = watchedStorage.readIds().toMutableSet()
            if (watched.remove(request.videoId)) watchedStorage.writeIds(watched)
        }
        map[request.videoId] = ContinueWatchingEntry(
            videoId = request.videoId,
            metaId = request.metaId,
            type = request.type,
            name = request.name,
            poster = request.poster,
            episodeLabel = request.episodeLabel,
            positionMs = safePos,
            durationMs = durationMs.coerceAtLeast(0L),
            updatedAt = clockMs(),
            streamJson = request.streamJson,
            addonName = request.addonName,
            fromAccount = false,
        )
        saveMap(map)
    }

    @Synchronized
    fun markWatched(videoId: String) {
        val map = loadMap()
        if (map.remove(videoId) != null) saveMap(map)
        val watched = watchedStorage.readIds().toMutableSet()
        if (watched.add(videoId)) watchedStorage.writeIds(watched)
    }

    @Synchronized
    fun markUnwatched(videoId: String) {
        val watched = watchedStorage.readIds().toMutableSet()
        if (watched.remove(videoId)) watchedStorage.writeIds(watched)
    }

    @Synchronized
    fun isVideoWatched(videoId: String): Boolean = videoId in watchedStorage.readIds()

    @Synchronized
    fun watchedIds(): Set<String> = watchedStorage.readIds()

    @Synchronized
    fun dismissContinueWatching(videoId: String) {
        val map = loadMap()
        if (map.remove(videoId) != null) saveMap(map)
    }

    @Synchronized
    fun get(videoId: String): ContinueWatchingEntry? = loadMap()[videoId]

    @Synchronized
    fun latestForMeta(metaId: String): ContinueWatchingEntry? =
        localEntries().firstOrNull { it.metaId == metaId }

    @Synchronized
    fun localEntries(): List<ContinueWatchingEntry> =
        loadMap().values
            .filter { !isWatched(it.positionMs, it.durationMs) }
            .sortedByDescending { it.updatedAt }

    fun resumePositionMs(videoId: String, streamJson: String? = null): Long {
        val entry = get(videoId) ?: return 0L
        if (isWatched(entry.positionMs, entry.durationMs)) return 0L
        if (streamJson != null && entry.streamJson != null && entry.streamJson != streamJson) return 0L
        return if (entry.positionMs >= resumeMinMs) entry.positionMs else 0L
    }

    fun mergeWithLibrary(library: List<LibraryItem>): List<ContinueWatchingEntry> {
        val local = localEntries()
        val localMetaIds = local.map { it.metaId }.toSet()
        val localVideoIds = local.map { it.videoId }.toSet()

        val remote = library.mapNotNull { item ->
            if (item.removed) return@mapNotNull null
            val state = item.state ?: return@mapNotNull null
            if (state.timeOffset <= 0L) return@mapNotNull null
            if (isWatched(state.timeOffset, state.duration)) return@mapNotNull null
            val vid = state.videoId?.takeIf { it.isNotBlank() } ?: item.id
            if (vid in localVideoIds || item.id in localMetaIds) return@mapNotNull null
            ContinueWatchingEntry(
                videoId = vid,
                metaId = item.id,
                type = item.type,
                name = item.name.ifBlank { item.id },
                poster = item.poster,
                episodeLabel = parseEpisodeLabelFromVideoId(vid),
                positionMs = state.timeOffset,
                durationMs = state.duration,
                updatedAt = parseIsoTimestamp(state.lastWatched ?: item.mtime),
                streamJson = null,
                addonName = null,
                fromAccount = true,
            )
        }
        return (local + remote).sortedByDescending { it.updatedAt }
    }

    companion object {
        const val WATCHED_RATIO = 0.92
        const val DEFAULT_RESUME_MIN_MS = 3_000L

        fun isWatched(positionMs: Long, durationMs: Long): Boolean =
            durationMs > 0L && positionMs.toDouble() / durationMs.toDouble() >= WATCHED_RATIO

        fun parseEpisodeLabelFromVideoId(videoId: String): String? {
            val parts = videoId.split(':')
            if (parts.size == 3) {
                val s = parts[1].toIntOrNull()
                val e = parts[2].toIntOrNull()
                if (s != null && e != null) return "S${s}E${e}"
            }
            return null
        }

        fun parseIsoTimestamp(iso: String?): Long {
            if (iso.isNullOrBlank()) return 0L
            return runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)
        }
    }
}
