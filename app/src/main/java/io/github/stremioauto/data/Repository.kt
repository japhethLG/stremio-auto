package io.github.stremioauto.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class SearchGroup(
    val catalog: CatalogRef,
    val metas: List<MetaPreview>,
)

data class CatalogPageResult(
    val items: List<MetaPreview>,
    val nextRawSkip: Int,
    val hasMore: Boolean,
)

data class StreamsFetchResult(
    val groups: List<AddonStreams>,
    val errors: List<Pair<String, String>> = emptyList(),
    val queriedAddonCount: Int = 0,
    val pendingAddonCount: Int = 0,
)

class Repository(
    private val http: OkHttpClient,
    private val api: StremioApi,
    private val settings: Settings,
    private val account: Account,
    val progress: ProgressStore,
    streamTimeoutSec: Long = 25L,
    private val serverUrlProvider: () -> String = { settings.testServerUrlOverride.orEmpty() },
) {
    private val streamHttp: OkHttpClient = http.newBuilder()
        .callTimeout(streamTimeoutSec, TimeUnit.SECONDS)
        .connectTimeout(minOf(10L, streamTimeoutSec), TimeUnit.SECONDS)
        .readTimeout(streamTimeoutSec, TimeUnit.SECONDS)
        .build()

    private val metaTimeoutSec: Long = minOf(15L, maxOf(streamTimeoutSec, 12L))
    private val metaHttp: OkHttpClient = http.newBuilder()
        .callTimeout(metaTimeoutSec, TimeUnit.SECONDS)
        .connectTimeout(minOf(8L, metaTimeoutSec), TimeUnit.SECONDS)
        .readTimeout(minOf(12L, metaTimeoutSec), TimeUnit.SECONDS)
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
        metaCache.clear()
    }

    suspend fun addons(forceRefresh: Boolean = false): List<AddonDescriptor> {
        val key = account.authKey
        if (!forceRefresh && cachedAddons != null && cachedAddonsAuthKey == key) {
            return applyLocalAddons(cachedAddons!!)
        }
        return try {
            val base = refreshManifests(api.addonCollectionGet(key))
            cachedAddons = base
            cachedAddonsAuthKey = key
            if (base.isNotEmpty()) {
                settings.saveCachedAccountAddons(base, key)
            }
            applyLocalAddons(base)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logWarn("addonCollectionGet failed: ${t.message}")
            val fallbackBase = when {
                cachedAddons != null && cachedAddonsAuthKey == key -> cachedAddons!!
                else -> settings.cachedAccountAddons(key)
            }
            if (fallbackBase != null) {
                cachedAddons = fallbackBase
                cachedAddonsAuthKey = key
                applyLocalAddons(fallbackBase)
            } else if (settings.customAddons().isNotEmpty()) {
                applyLocalAddons(emptyList())
            } else {
                throw t
            }
        }
    }

    /** Live manifests by transport URL with the time they were fetched; the Addons page reloads on every visit. */
    private val liveManifests = ConcurrentHashMap<String, Pair<Long, Manifest>>()

    /**
     * The API returns each addon's manifest as it was when installed (Cinemeta's year list stops at
     * the year it was saved), so fetch the live manifest from every transport URL, as the official app
     * does. Keeps the stored copy when an addon is slow, down or answers with a different id.
     */
    private suspend fun refreshManifests(addons: List<AddonDescriptor>): List<AddonDescriptor> = coroutineScope {
        addons.map { addon ->
            async {
                try {
                    val now = System.currentTimeMillis()
                    val live = liveManifests[addon.transportUrl]?.takeIf { now - it.first < MANIFEST_REFRESH_TTL_MS }?.second
                        ?: api.fetchManifest(addon.transportUrl, callTimeoutMs = MANIFEST_REFRESH_TIMEOUT_MS).manifest
                            .also { liveManifests[addon.transportUrl] = now to it }
                    if (live.id == addon.manifest.id) addon.copy(manifest = live) else addon
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    addon
                }
            }
        }.awaitAll()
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

    suspend fun fetchAddonDescriptor(rawUrl: String): AddonDescriptor = api.fetchManifest(rawUrl)

    suspend fun installAddon(descriptor: AddonDescriptor, replaceSameId: Boolean = true): AddonDescriptor {
        val previousUrls = if (replaceSameId) {
            val active = runCatching { addons(forceRefresh = false) }.getOrDefault(settings.customAddons())
            active.filter { it.manifest.id == descriptor.manifest.id && it.transportUrl != descriptor.transportUrl }
                .map { it.transportUrl }
                .toSet()
        } else {
            emptySet()
        }
        settings.addCustomAddon(descriptor, replaceSameId = replaceSameId, previousUrlsToHide = previousUrls)
        catalogCache.clear()
        metaCache.clear()
        return descriptor
    }

    suspend fun addAddonByUrl(rawUrl: String): AddonDescriptor {
        val descriptor = api.fetchManifest(rawUrl)
        return installAddon(descriptor, replaceSameId = true)
    }

    fun removeAddon(transportUrl: String) {
        settings.removeAddon(transportUrl)
        catalogCache.clear()
        metaCache.clear()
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

    /**
     * Loads a catalog page supporting Year, Genre, Rating, Year + Genre + Rating, and per-year
     * ("New") catalogs, auto-advancing raw server pages when client-side filtering narrows results.
     */
    suspend fun filteredCatalogPage(
        catalog: CatalogRef,
        genre: String? = null,
        year: String? = null,
        minRating: Double? = null,
        rawSkip: Int = 0,
        targetCount: Int = 18,
        maxFetches: Int = 5,
    ): CatalogPageResult {
        val cleanGenre = genre?.trim()?.takeIf { it.isNotEmpty() && !it.equals("All", ignoreCase = true) }
        val cleanYear = year?.trim()?.takeIf { it.isNotEmpty() && !it.equals("All", ignoreCase = true) }
        val yearInt = cleanYear?.toIntOrNull()
        val cleanMinRating = minRating?.takeIf { it > 0.0 }
        fun MetaPreview.matchesRating(): Boolean = cleanMinRating == null || matchesMinRating(cleanMinRating)

        suspend fun collectFiltered(
            source: CatalogRef,
            serverGenre: String?,
            predicate: (MetaPreview) -> Boolean,
        ): CatalogPageResult {
            val collected = ArrayList<MetaPreview>()
            val seenIds = HashSet<String>()
            var cursor = rawSkip
            var exhausted = false
            var fetches = 0
            while (fetches < maxFetches && collected.size < targetCount) {
                val raw = catalogPage(source, skip = cursor, genre = serverGenre)
                fetches++
                if (raw.isEmpty()) {
                    exhausted = true
                    break
                }
                cursor += raw.size
                for (m in raw) {
                    if (seenIds.add(m.id) && predicate(m)) {
                        collected.add(m)
                    }
                }
            }
            return CatalogPageResult(
                items = collected,
                nextRawSkip = cursor,
                hasMore = !exhausted,
            )
        }

        // Case 1: Dedicated per-year catalog (e.g., Cinemeta "New by Year")
        if (catalog.catalog.isYearCatalog()) {
            val effectiveYear = cleanYear ?: catalog.catalog.yearOptions().firstOrNull()
            if (cleanGenre == null && cleanMinRating == null) {
                val raw = catalogPage(catalog, skip = rawSkip, genre = effectiveYear)
                return CatalogPageResult(
                    items = raw,
                    nextRawSkip = rawSkip + raw.size,
                    hasMore = raw.isNotEmpty(),
                )
            }
            return collectFiltered(catalog, serverGenre = effectiveYear) {
                (cleanGenre == null || it.matchesGenre(cleanGenre)) && it.matchesRating()
            }
        }

        // Case 2a: Standard catalog with no Year filter
        if (cleanYear == null) {
            if (cleanMinRating == null) {
                val raw = catalogPage(catalog, skip = rawSkip, genre = cleanGenre)
                return CatalogPageResult(
                    items = raw,
                    nextRawSkip = rawSkip + raw.size,
                    hasMore = raw.isNotEmpty(),
                )
            }
            return collectFiltered(catalog, serverGenre = cleanGenre) { it.matchesRating() }
        }

        // Case 2b: Standard catalog with Year (and optional Genre / Rating) filter
        val siblingYear = runCatching {
            AddonClient.sameAddonYearCatalog(addons(), catalog.addon.manifest.id, catalog.catalog.type)
        }.getOrNull()
        val sortByRating = catalog.catalog.id.equals("imdbRating", ignoreCase = true)
        if (siblingYear != null && (siblingYear.catalog.yearOptions().isEmpty() || cleanYear in siblingYear.catalog.yearOptions())) {
            val result = if (cleanGenre == null && cleanMinRating == null) {
                val raw = catalogPage(siblingYear, skip = rawSkip, genre = cleanYear)
                CatalogPageResult(
                    items = raw,
                    nextRawSkip = rawSkip + raw.size,
                    hasMore = raw.isNotEmpty(),
                )
            } else {
                collectFiltered(siblingYear, serverGenre = cleanYear) {
                    (cleanGenre == null || it.matchesGenre(cleanGenre)) && it.matchesRating()
                }
            }
            return if (sortByRating) {
                result.copy(items = result.items.sortedByDescending { it.parsedRating() ?: -1.0 })
            } else {
                result
            }
        }

        // Fallback for custom addons without a dedicated per-year catalog: filter client-side by release year and rating
        return collectFiltered(catalog, serverGenre = cleanGenre) { m ->
            (yearInt == null || m.matchesYear(yearInt)) && m.matchesRating()
        }
    }

    fun cachedRating(metaId: String): String? =
        metaCache.values.firstOrNull { it.id == metaId }?.formattedRating()
            ?: catalogCache.values.asSequence().flatten().firstOrNull { it.id == metaId }?.formattedRating()

    suspend fun search(query: String): List<SearchGroup> = coroutineScope {
        val q = query.trim()
        if (q.isEmpty()) return@coroutineScope emptyList()
        val catalogs = AddonClient.searchCatalogs(addons()).filter { AddonClient.isHttpRestAddon(it.addon) }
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
        val capable = addons().filter { AddonClient.isHttpRestAddon(it) && AddonClient.supports(it, "meta", type, id) }
        var lastError: Throwable? = null

        if (capable.isNotEmpty()) {
            val winner: MetaDetail? = coroutineScope {
                val channel = Channel<Pair<AddonDescriptor, Result<MetaDetail?>>>(Channel.UNLIMITED)
                val jobs = capable.map { addon ->
                    launch(Dispatchers.IO) {
                        val res = runCatching {
                            val url = AddonClient.metaUrl(addon, type, id)
                            val body = getText(metaHttp, url)
                            MetaDetail.parseResponse(body)
                        }
                        channel.send(addon to res)
                    }
                }
                var found: MetaDetail? = null
                repeat(capable.size) {
                    val (addon, res) = channel.receive()
                    val detail = res.getOrNull()
                    if (detail != null) {
                        found = detail
                        jobs.forEach { it.cancel() }
                        return@coroutineScope found
                    }
                    res.exceptionOrNull()?.let { err ->
                        lastError = err
                        logWarn("Meta failed on ${addon.manifest.name} for $type/$id: ${classifyAddonError(err)}")
                    }
                }
                found
            }
            if (winner != null) {
                metaCache[cacheKey] = winner
                return winner
            }
        }

        // Public Cinemeta fallback for IMDb movie/series IDs when installed meta addons fail (skipped in custom test apiBase).
        if (id.startsWith("tt") &&
            (type.equals("movie", ignoreCase = true) || type.equals("series", ignoreCase = true)) &&
            settings.apiBase == Settings.DEFAULT_API_BASE
        ) {
            val fallbackUrl = "$CINEMETA_BASE/meta/${AddonClient.encodeSegment(type)}/${AddonClient.encodeSegment(id)}.json"
            val fallback = runCatching { MetaDetail.parseResponse(getText(metaHttp, fallbackUrl)) }
                .onFailure { lastError = it }
                .getOrNull()
            if (fallback != null) {
                metaCache[cacheKey] = fallback
                return fallback
            }
        }

        throw lastError ?: IOException("No addon could load metadata for $type/$id")
    }

    private data class AddonStreamOutcome(
        val index: Int,
        val addon: AddonDescriptor,
        val streams: List<StreamItem>,
        val error: String?,
    )

    suspend fun streamsProgressive(
        type: String,
        videoId: String,
        alternateVideoIds: List<String> = emptyList(),
        onProgress: (StreamsFetchResult) -> Unit = {},
    ): StreamsFetchResult = coroutineScope {
        val candidates = (listOf(videoId) + alternateVideoIds).filter { it.isNotBlank() }.distinct()
        val targets = addons()
            .filter { AddonClient.isHttpRestAddon(it) }
            .mapNotNull { addon ->
                val matchedId = candidates.firstOrNull { cid -> AddonClient.supports(addon, "stream", type, cid) }
                matchedId?.let { addon to it }
            }
        if (targets.isEmpty()) {
            return@coroutineScope StreamsFetchResult(emptyList(), emptyList(), queriedAddonCount = 0, pendingAddonCount = 0)
        }

        val channel = Channel<AddonStreamOutcome>(Channel.UNLIMITED)
        targets.forEachIndexed { idx, (addon, targetId) ->
            launch(Dispatchers.IO) {
                try {
                    val url = AddonClient.streamUrl(addon, type, targetId)
                    val body = getText(streamHttp, url)
                    val items = stremioJson.decodeFromString<StreamResponseRaw>(body).parsedObjects()
                        .map(StreamItem::fromJsonObject)
                        .filter { !it.isUnsupportedExternal && (!it.url.isNullOrBlank() || !it.infoHash.isNullOrBlank()) }
                    channel.send(AddonStreamOutcome(idx, addon, items, null))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    val msg = classifyAddonError(t)
                    logWarn("Streams failed on ${addon.manifest.name} ($type/$targetId): $msg")
                    channel.send(AddonStreamOutcome(idx, addon, emptyList(), msg))
                }
            }
        }

        val groupsByIndex = arrayOfNulls<AddonStreams>(targets.size)
        val errorsByIndex = arrayOfNulls<Pair<String, String>>(targets.size)
        var pending = targets.size
        var latest = StreamsFetchResult(emptyList(), emptyList(), queriedAddonCount = targets.size, pendingAddonCount = pending)

        repeat(targets.size) {
            val outcome = channel.receive()
            pending--
            if (outcome.streams.isNotEmpty()) {
                groupsByIndex[outcome.index] = AddonStreams(outcome.addon, outcome.streams)
            }
            if (outcome.error != null) {
                errorsByIndex[outcome.index] = outcome.addon.manifest.name to outcome.error
            }
            latest = StreamsFetchResult(
                groups = groupsByIndex.filterNotNull(),
                errors = errorsByIndex.filterNotNull(),
                queriedAddonCount = targets.size,
                pendingAddonCount = pending,
            )
            onProgress(latest)
        }
        latest
    }

    suspend fun streams(type: String, videoId: String): List<AddonStreams> =
        streamsProgressive(type, videoId).groups

    suspend fun subtitles(type: String, videoId: String): List<SubtitleItem> = coroutineScope {
        val capable = addons().filter { AddonClient.isHttpRestAddon(it) && AddonClient.supports(it, "subtitles", type, videoId) }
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

    private suspend fun getText(client: OkHttpClient, url: String): String = suspendCancellableCoroutine { cont ->
        val req = Request.Builder().url(url).get().build()
        val call = client.newCall(req)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        val text = resp.body?.string() ?: ""
                        if (!resp.isSuccessful) {
                            if (cont.isActive) cont.resumeWithException(ApiException("HTTP ${resp.code} for $url", resp.code))
                            return
                        }
                        if (text.isBlank()) {
                            if (cont.isActive) cont.resumeWithException(IOException("Empty body for $url"))
                            return
                        }
                        val contentType = resp.header("Content-Type").orEmpty()
                        if (contentType.contains("text/html", ignoreCase = true) || text.trimStart().startsWith("<")) {
                            if (cont.isActive) cont.resumeWithException(IOException("Blocked / non-JSON response from $url"))
                            return
                        }
                        if (cont.isActive) cont.resume(text)
                    }
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }
        })
    }

    private fun logWarn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object {
        private const val TAG = "StremioAddon"
        private const val MANIFEST_REFRESH_TIMEOUT_MS = 4_000L
        private const val MANIFEST_REFRESH_TTL_MS = 10 * 60_000L
        private const val CINEMETA_BASE = "https://v3-cinemeta.strem.io"

        fun classifyAddonError(t: Throwable): String = when {
            t is ApiException && t.code == 403 -> "HTTP 403 (blocked by Cloudflare/ISP)"
            t is ApiException && t.code == 429 -> "HTTP 429 (rate limited)"
            t is ApiException && t.code in 500..599 -> "HTTP ${t.code} (server error)"
            t is ApiException && t.code > 0 -> "HTTP ${t.code}"
            t is SocketTimeoutException || t is InterruptedIOException -> "Timed out"
            t.message?.contains("Blocked / non-JSON", ignoreCase = true) == true -> "Blocked / non-JSON response"
            else -> t.message?.take(80) ?: t.javaClass.simpleName
        }
    }
}
