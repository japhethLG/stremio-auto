package io.github.stremioauto.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class SearchGroup(
    val catalog: CatalogRef,
    val metas: List<MetaPreview>,
)

class Repository(
    private val http: OkHttpClient,
    private val api: StremioApi,
    private val settings: Settings,
    private val account: Account,
    val progress: ProgressStore,
    streamTimeoutSec: Long = 10L,
    private val serverUrlProvider: () -> String = { settings.serverUrl },
) {
    private val streamHttp: OkHttpClient = http.newBuilder()
        .callTimeout(streamTimeoutSec, TimeUnit.SECONDS)
        .connectTimeout(minOf(6L, streamTimeoutSec), TimeUnit.SECONDS)
        .readTimeout(streamTimeoutSec, TimeUnit.SECONDS)
        .build()

    @Volatile private var cachedAddons: List<AddonDescriptor>? = null
    @Volatile private var cachedAddonsAuthKey: String? = null
    @Volatile private var cachedLibrary: List<LibraryItem>? = null
    private val catalogCache = ConcurrentHashMap<String, List<MetaPreview>>()
    private val metaCache = ConcurrentHashMap<String, MetaDetail>()

    fun invalidateAll() {
        cachedAddons = null
        cachedAddonsAuthKey = null
        cachedLibrary = null
        catalogCache.clear()
        metaCache.clear()
    }

    fun invalidateAddons() {
        cachedAddons = null
        catalogCache.clear()
    }

    suspend fun addons(forceRefresh: Boolean = false): List<AddonDescriptor> {
        val key = account.authKey
        if (!forceRefresh && cachedAddons != null && cachedAddonsAuthKey == key) {
            return applyLocalAddons(cachedAddons!!)
        }
        val base = api.addonCollectionGet(key)
        cachedAddons = base
        cachedAddonsAuthKey = key
        return applyLocalAddons(base)
    }

    private fun applyLocalAddons(base: List<AddonDescriptor>): List<AddonDescriptor> {
        val removed = settings.removedAddonUrls()
        val filtered = base.filterNot { it.transportUrl in removed }
        val custom = settings.customAddons().filterNot { c -> filtered.any { it.transportUrl == c.transportUrl } }
        return filtered + custom
    }

    suspend fun login(email: String, password: String): LoginResult {
        val res = api.login(email, password)
        account.save(res.authKey, res.email)
        invalidateAll()
        return res
    }

    suspend fun logout() {
        val key = account.authKey
        account.clear()
        invalidateAll()
        if (key != null) api.logout(key)
    }

    suspend fun addAddonByUrl(rawUrl: String): AddonDescriptor {
        val descriptor = api.fetchManifest(rawUrl)
        settings.addCustomAddon(descriptor)
        catalogCache.clear()
        return descriptor
    }

    fun removeAddon(transportUrl: String) {
        settings.removeAddon(transportUrl)
        catalogCache.clear()
    }

    fun resetAddons() {
        settings.resetAddons()
        invalidateAddons()
    }

    suspend fun catalogPage(catalog: CatalogRef, skip: Int = 0, genre: String? = null): List<MetaPreview> {
        val cleanGenre = genre?.trim()?.takeIf { it.isNotEmpty() && !it.equals("All", ignoreCase = true) }
        val cacheKey = "${catalog.key}:${cleanGenre.orEmpty()}:$skip"
        catalogCache[cacheKey]?.let { return it }
        val extras = buildList {
            if (cleanGenre != null) add("genre" to cleanGenre)
            if (skip > 0) add("skip" to skip.toString())
        }
        val url = AddonClient.catalogUrl(catalog.addon, catalog.catalog.type, catalog.catalog.id, extras)
        val body = getText(http, url)
        val metas = stremioJson.decodeFromString<CatalogResponse>(body).parsedMetas()
        catalogCache[cacheKey] = metas
        return metas
    }

    suspend fun search(query: String): List<SearchGroup> = coroutineScope {
        val q = query.trim()
        if (q.isEmpty()) return@coroutineScope emptyList()
        val catalogs = AddonClient.searchCatalogs(addons())
        catalogs.map { cat ->
            async(Dispatchers.IO) {
                val metas = runCatching {
                    val url = AddonClient.catalogUrl(cat.addon, cat.catalog.type, cat.catalog.id, listOf("search" to q))
                    stremioJson.decodeFromString<CatalogResponse>(getText(streamHttp, url)).parsedMetas()
                }.getOrDefault(emptyList())
                if (metas.isEmpty()) null else SearchGroup(cat, metas)
            }
        }.awaitAll().filterNotNull()
    }

    suspend fun meta(type: String, id: String): MetaDetail {
        val cacheKey = "$type:$id"
        metaCache[cacheKey]?.let { return it }
        val capable = addons().filter { AddonClient.supports(it, "meta", type, id) }
        var lastError: Throwable? = null
        for (addon in capable) {
            try {
                val url = AddonClient.metaUrl(addon, type, id)
                val body = getText(http, url)
                val detail = stremioJson.decodeFromString<MetaResponse>(body).meta
                if (detail != null) {
                    metaCache[cacheKey] = detail
                    return detail
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IOException("No addon could load metadata for $type/$id")
    }

    suspend fun streams(type: String, videoId: String): List<AddonStreams> = coroutineScope {
        val capable = addons().filter { AddonClient.supports(it, "stream", type, videoId) }
        capable.map { addon ->
            async(Dispatchers.IO) {
                val items = runCatching {
                    val url = AddonClient.streamUrl(addon, type, videoId)
                    val body = getText(streamHttp, url)
                    stremioJson.decodeFromString<StreamResponseRaw>(body).parsedObjects()
                        .map(StreamItem::fromJsonObject)
                        .filter { !it.isUnsupportedExternal && (!it.url.isNullOrBlank() || !it.infoHash.isNullOrBlank()) }
                }.getOrDefault(emptyList())
                if (items.isEmpty()) null else AddonStreams(addon, items)
            }
        }.awaitAll().filterNotNull()
    }

    suspend fun subtitles(type: String, videoId: String): List<SubtitleItem> = coroutineScope {
        val capable = addons().filter { AddonClient.supports(it, "subtitles", type, videoId) }
        capable.map { addon ->
            async(Dispatchers.IO) {
                runCatching {
                    val url = AddonClient.subtitlesUrl(addon, type, videoId)
                    val body = getText(streamHttp, url)
                    stremioJson.decodeFromString<SubtitlesResponse>(body).parsedSubtitles()
                        .filter { it.url.isNotBlank() }
                        .map { it.copy(addonName = addon.manifest.name) }
                }.getOrDefault(emptyList())
            }
        }.awaitAll().flatten()
    }

    suspend fun library(forceRefresh: Boolean = false): List<LibraryItem> {
        val key = account.authKey
        val remote = if (key != null) {
            if (!forceRefresh && cachedLibrary != null) {
                cachedLibrary!!
            } else {
                val items = runCatching { api.datastoreGetLibrary(key) }.getOrDefault(emptyList())
                    .filter { !it.removed }
                cachedLibrary = items
                items
            }
        } else {
            emptyList()
        }
        val removed = settings.removedLibraryIds()
        val local = settings.localLibrary().filterNot { it.removed || it.id in removed }
        val localIds = local.map { it.id }.toSet()
        val mergedRemote = remote.filterNot { it.id in removed || it.id in localIds }
        return local + mergedRemote
    }

    fun hasLibraryItems(): Boolean = account.isSignedIn || settings.localLibrary().isNotEmpty()

    fun isInLibrary(metaId: String): Boolean {
        if (metaId in settings.removedLibraryIds()) return false
        if (settings.localLibrary().any { it.id == metaId && !it.removed }) return true
        return cachedLibrary?.any { it.id == metaId && !it.removed } == true
    }

    suspend fun toggleLibrary(meta: MetaDetail): Boolean {
        val currentlyIn = isInLibrary(meta.id)
        val nowIso = java.time.Instant.now().toString()
        val item = LibraryItem(
            id = meta.id,
            name = meta.name.ifBlank { meta.id },
            type = meta.type,
            poster = meta.poster,
            removed = currentlyIn,
            temp = false,
            mtime = nowIso,
        )
        if (currentlyIn) {
            settings.removeLocalLibraryItem(meta.id)
        } else {
            settings.addLocalLibraryItem(item)
        }
        cachedLibrary = null
        account.authKey?.let { key ->
            runCatching { api.datastorePutLibraryItem(key, item) }
        }
        return !currentlyIn
    }

    suspend fun continueWatching(): List<ContinueWatchingEntry> {
        val lib = if (account.isSignedIn) runCatching { library() }.getOrDefault(emptyList()) else emptyList()
        return progress.mergeWithLibrary(lib)
    }

    suspend fun isStreamingServerReachable(): Boolean {
        val url = withContext(Dispatchers.IO) { serverUrlProvider() }
        return api.checkStreamingServer(url)
    }

    private suspend fun getText(client: OkHttpClient, url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} for $url")
            resp.body?.string() ?: throw IOException("Empty body for $url")
        }
    }
}
