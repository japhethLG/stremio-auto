package io.github.stremioauto.offline

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Repository
import io.github.stremioauto.data.SeriesVideoRef
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StreamAutoPicker
import io.github.stremioauto.data.StreamBadgeParser
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.SubtitleItem
import io.github.stremioauto.data.Video
import io.github.stremioauto.server.BuiltInServerController
import io.github.stremioauto.server.EngineHelpers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Process-wide orchestrator for offline downloads, watch-while-downloading, and mid-watch
 * download promotion across both Built-in P2P Torrents and Direct HTTP/Debrid streams.
 *
 * Enforces:
 * - Concurrency = 1 active background download at a time
 * - Wi-Fi only default with per-download cellular override
 * - Pause background downloads while streaming a different title
 * - Thermal (PowerManager) and low-battery (<15% unplugged) protection
 * - 90-second torrent zero-progress stall detection
 * - Pre-flight storage reservation checks and optional storage cap
 * - Complete offline bundle creation (MetaDetail snapshot + artwork + external subtitles)
 */
class OfflineDownloadManager(
    context: Context,
    private val http: OkHttpClient,
    private val settings: Settings,
    private val progress: ProgressStore,
    private val repositoryProvider: () -> Repository,
    val store: DownloadStore = DownloadStore(context),
) {
    private val appContext = context.applicationContext
    private val ui = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val activeHttpStores = ConcurrentHashMap<String, HttpProgressiveStore>()
    private val activeHlsStores = ConcurrentHashMap<String, HlsOfflineStore>()
    private val pausedByPlaybackIds = CopyOnWriteArraySet<String>()
    private val pausedByThermalIds = CopyOnWriteArraySet<String>()
    private val stateLock = Any()

    // Monitor active torrent downloads & battery/stall checks every 2s
    private val monitorExec = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "offline-dl-mon").apply { isDaemon = true }
    }
    private var monitorFuture: ScheduledFuture<*>? = null
    private val torrentStallTracker = ConcurrentHashMap<String, Pair<Long, Long>>() // id -> (lastBytes, sinceMs)

    @Volatile private var activePlaybackVideoId: String? = null
    @Volatile private var closed = false
    @Volatile private var lastNotifUpdateMs = 0L
    @Volatile private var lastListenerNotifyMs = 0L

    private val connectivityManager: ConnectivityManager? =
        runCatching { appContext.getSystemService(ConnectivityManager::class.java) }.getOrNull()
    private val powerManager: PowerManager? =
        runCatching { appContext.getSystemService(PowerManager::class.java) }.getOrNull()
    private val batteryManager: BatteryManager? =
        runCatching { appContext.getSystemService(BatteryManager::class.java) }.getOrNull()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onNetworkChanged()
        override fun onLost(network: Network) = onNetworkChanged()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onNetworkChanged()
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        onThermalStatusChanged(status)
    }

    init {
        runCatching {
            val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            connectivityManager?.registerNetworkCallback(req, networkCallback)
        }
        runCatching {
            powerManager?.addThermalStatusListener(thermalListener)
        }
        BuiltInServerController.onPlaybackIdle = {
            if (!closed) onPlaybackStopped()
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners(immediate: Boolean = true) {
        val now = System.currentTimeMillis()
        if (!immediate && now - lastListenerNotifyMs < 400L) return
        lastListenerNotifyMs = now
        ui.post {
            listeners.forEach { runCatching { it() } }
        }
    }

    // -------------------------------------------------------------------------
    // Query API
    // -------------------------------------------------------------------------

    fun all(): List<DownloadRecord> = store.all()

    fun get(id: String): DownloadRecord? = store.get(id)

    fun completed(): List<DownloadRecord> = store.all().filter { it.status == DownloadStatus.COMPLETED }

    fun activeOrQueued(): List<DownloadRecord> = store.all().filter {
        it.status == DownloadStatus.DOWNLOADING ||
            it.status == DownloadStatus.PREPARING ||
            it.status == DownloadStatus.QUEUED ||
            it.status == DownloadStatus.WAITING_FOR_WIFI
    }

    fun findCompleted(videoId: String): DownloadRecord? = store.findCompleted(videoId)

    fun findPlayable(videoId: String, streamJson: String? = null): DownloadRecord? =
        store.findPlayable(videoId, streamJson)

    fun findByVideoId(videoId: String): List<DownloadRecord> = store.findByVideoId(videoId)

    fun findByMetaId(metaId: String): List<DownloadRecord> = store.findByMetaId(metaId)

    fun findByInfoHash(infoHash: String, fileIdx: Int? = null): DownloadRecord? =
        store.findByInfoHash(infoHash, fileIdx)

    fun loadSavedMeta(metaId: String): MetaDetail? = store.loadSavedMeta(metaId)

    fun usedSpaceBytes(): Long = store.usedSpaceBytes()

    fun availableSpaceBytes(): Long = store.availableSpaceBytes()

    fun isOnline(): Boolean {
        val cm = connectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isOnUnmeteredOrWifi(): Boolean {
        val cm = connectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    fun isHlsStream(stream: StreamItem): Boolean {
        val u = stream.url?.lowercase().orEmpty()
        return (u.startsWith("http://") || u.startsWith("https://")) &&
            (u.contains(".m3u8") || u.contains("/hls/"))
    }

    fun isStreamDownloadable(stream: StreamItem): Boolean {
        if (!stream.url.isNullOrBlank()) {
            val u = stream.url.lowercase()
            return u.startsWith("http://") || u.startsWith("https://")
        }
        return !stream.infoHash.isNullOrBlank()
    }

    fun activeHttpStore(downloadId: String): HttpProgressiveStore? = activeHttpStores[downloadId]

    /** Returns or opens an [HttpProgressiveStore] for watching a partial HTTP download. */
    fun ensureHttpStoreForWatch(downloadId: String): HttpProgressiveStore? {
        activeHttpStores[downloadId]?.takeIf { !it.isClosed() }?.let { return it }
        val rec = store.get(downloadId) ?: return null
        if (rec.sourceKind != DownloadSourceKind.HTTP || rec.sourceUrl.isNullOrBlank()) return null
        val hs = createHttpStore(rec)
        activeHttpStores[downloadId] = hs
        if (rec.status == DownloadStatus.DOWNLOADING || rec.status == DownloadStatus.PAUSED || rec.status == DownloadStatus.QUEUED) {
            store.update(downloadId) { it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null) }
            hs.startWorker()
            ensureMonitorRunning()
            updateServiceNotification(immediate = true)
            notifyListeners(immediate = true)
        }
        return hs
    }

    // -------------------------------------------------------------------------
    // Enqueue & Mid-Watch Promotion
    // -------------------------------------------------------------------------

    fun enqueue(
        request: PlayRequest,
        meta: MetaDetail?,
        allowCellular: Boolean = false,
        replaceExisting: Boolean = false,
        queueForWifiIfMetered: Boolean = false,
    ): DownloadStartResult {
        val stream = StreamItem.fromRawJson(request.streamJson)
            ?: return DownloadStartResult.Unsupported("Invalid stream data")
        if (!isStreamDownloadable(stream)) {
            return DownloadStartResult.Unsupported("HLS and external streams are not supported for offline downloads yet")
        }

        val existingForVideo = store.findByVideoId(request.videoId).filter { it.status != DownloadStatus.FAILED }
        val sameStream = existingForVideo.firstOrNull { it.streamJson == request.streamJson }
        if (sameStream != null) {
            if (sameStream.status == DownloadStatus.PAUSED || sameStream.status == DownloadStatus.STALLED || sameStream.status == DownloadStatus.WAITING_FOR_WIFI) {
                resume(sameStream.id, allowCellular = allowCellular)
            }
            return DownloadStartResult.AlreadyExists(store.get(sameStream.id) ?: sameStream)
        }
        val otherCompletedOrActive = existingForVideo.firstOrNull()
        if (otherCompletedOrActive != null && !replaceExisting) {
            return DownloadStartResult.NeedsReplaceConfirm(otherCompletedOrActive)
        }

        val estimatedBytes = estimateSizeBytes(stream)
        val space = store.checkSpaceAvailable(
            neededBytes = estimatedBytes,
            storageLimitBytes = settings.downloadStorageLimitBytes,
            excludeId = if (replaceExisting) otherCompletedOrActive?.id else null,
        )
        if (!space.ok) {
            return DownloadStartResult.InsufficientSpace(estimatedBytes, space.availableBytes)
        }

        val wifiBlocked = settings.downloadWifiOnly && !allowCellular && !isOnUnmeteredOrWifi()
        if (wifiBlocked && !queueForWifiIfMetered) {
            return DownloadStartResult.NeedsCellularConfirm(estimatedBytes)
        }

        if (replaceExisting && otherCompletedOrActive != null) {
            delete(otherCompletedOrActive.id)
        }

        val id = store.newId()
        val parsed = StreamBadgeParser.parseCard(stream, request.addonName, serverReachable = true)
        val badgeSummary = listOfNotNull(parsed.resolution, parsed.sizeLabel, parsed.hdr, parsed.audio).joinToString(" · ")
        val isTorrent = stream.url.isNullOrBlank() && !stream.infoHash.isNullOrBlank()
        val isHls = !isTorrent && isHlsStream(stream)
        val playable = StreamResolver.resolve(stream, "")
        val initialStatus = if (wifiBlocked) DownloadStatus.WAITING_FOR_WIFI else DownloadStatus.QUEUED

        val record = DownloadRecord(
            id = id,
            metaId = request.metaId,
            videoId = request.videoId,
            type = request.type,
            name = request.name,
            episodeLabel = request.episodeLabel,
            sourceKind = when {
                isTorrent -> DownloadSourceKind.TORRENT
                isHls -> DownloadSourceKind.HLS
                else -> DownloadSourceKind.HTTP
            },
            status = initialStatus,
            totalBytes = estimatedBytes,
            streamJson = request.streamJson,
            addonName = request.addonName,
            addonId = request.addonId,
            badgeSummary = badgeSummary,
            fileName = inferFileName(stream, request.name),
            remotePoster = meta?.poster ?: request.poster,
            infoHash = stream.infoHash?.lowercase(),
            fileIdx = stream.fileIdx ?: -1,
            sourceUrl = playable?.url,
            requestHeaders = playable?.headers.orEmpty(),
            allowCellularOnce = allowCellular,
            seriesVideos = request.seriesVideos,
        )
        store.upsert(record)
        bundleAssetsAsync(record, meta, activeSubtitle = null)
        pumpQueue()
        notifyListeners(immediate = true)
        return DownloadStartResult.Started(store.get(id) ?: record)
    }

    data class BatchDownloadSummary(
        val queued: Int,
        val alreadySaved: Int,
        val skipped: Int,
        val waitingWifi: Int,
        val failedReason: String? = null,
    )

    /**
     * One-tap "Road Trip Pack": resolves each requested episode's best downloadable stream using
     * [StreamAutoPicker] and queues them into the concurrency-1 offline download queue.
     */
    fun enqueueSeriesBatch(
        meta: MetaDetail,
        episodes: List<Video>,
        allowCellular: Boolean = false,
        queueForWifiIfMetered: Boolean = true,
        onComplete: (BatchDownloadSummary) -> Unit = {},
    ) {
        scope.launch {
            val repo = repositoryProvider()
            val prefs = settings.autoPickPrefs()
            val seriesRefs = meta.orderedVideos().map { SeriesVideoRef(it.id, it.fullLabel()) }
            var queued = 0
            var alreadySaved = 0
            var skipped = 0
            var waitingWifi = 0
            var failedReason: String? = null

            for (ep in episodes) {
                val existing = store.findByVideoId(ep.id).any { it.status != DownloadStatus.FAILED }
                if (existing) {
                    alreadySaved++
                    continue
                }
                val groups = runCatching { repo.streams(meta.type, ep.id) }.getOrDefault(emptyList())
                val ranked = StreamAutoPicker.rank(
                    groups = groups,
                    prefs = prefs,
                    serverReachable = true,
                    downloadableOnly = true,
                )
                val best = ranked.firstOrNull()
                if (best == null) {
                    skipped++
                    continue
                }
                val raw = best.stream.rawJsonString()
                val req = PlayRequest(
                    metaId = meta.id,
                    type = meta.type,
                    videoId = ep.id,
                    name = meta.name.ifBlank { meta.id },
                    poster = meta.poster,
                    episodeLabel = ep.fullLabel(),
                    streamJson = raw,
                    addonName = best.addonName,
                    addonId = best.addonId,
                    startPositionMs = 0L,
                    seriesVideos = seriesRefs,
                )
                when (val res = enqueue(req, meta, allowCellular = allowCellular, replaceExisting = false, queueForWifiIfMetered = queueForWifiIfMetered)) {
                    is DownloadStartResult.Started -> {
                        queued++
                        if (res.record.status == DownloadStatus.WAITING_FOR_WIFI) waitingWifi++
                    }
                    is DownloadStartResult.AlreadyExists -> alreadySaved++
                    is DownloadStartResult.InsufficientSpace -> {
                        failedReason = "Storage limit reached (${formatBytesShort(res.availableBytes)} free)"
                        break
                    }
                    is DownloadStartResult.NeedsCellularConfirm -> {
                        failedReason = "On mobile data — enable cellular or connect to Wi-Fi"
                        break
                    }
                    is DownloadStartResult.NeedsReplaceConfirm -> alreadySaved++
                    is DownloadStartResult.Unsupported -> skipped++
                }
            }
            val summary = BatchDownloadSummary(queued, alreadySaved, skipped, waitingWifi, failedReason)
            ui.post { onComplete(summary) }
        }
    }

    /**
     * Zero-restart mid-watch promotion for an already-playing built-in P2P torrent.
     * Pins the running engine in place (keeping all verified pieces on disk) and disables windowed cap.
     */
    fun promoteTorrentMidWatch(
        request: PlayRequest,
        meta: MetaDetail?,
        activeSubtitle: SubtitleItem?,
        infoHash: String,
        fileIdx: Int,
        allowCellular: Boolean = false,
        queueForWifiIfMetered: Boolean = false,
    ): DownloadStartResult {
        val stream = StreamItem.fromRawJson(request.streamJson)
            ?: return DownloadStartResult.Unsupported("Invalid stream data")
        val existing = store.findByVideoId(request.videoId).firstOrNull { it.status != DownloadStatus.FAILED }
        if (existing != null && existing.streamJson == request.streamJson) {
            return DownloadStartResult.AlreadyExists(existing)
        }

        val engine = BuiltInServerController.activeServer()?.getEngine(infoHash)
        val resolvedIdx = engine?.resolveFileIndex(fileIdx) ?: fileIdx
        val fileLen = engine?.metainfo?.files?.getOrNull(resolvedIdx)?.length ?: estimateSizeBytes(stream)
        val verifiedNow = engine?.fileProgress(resolvedIdx)?.first ?: 0L
        val remainingNeeded = (fileLen - verifiedNow).coerceAtLeast(0L)

        val space = store.checkSpaceAvailable(remainingNeeded, settings.downloadStorageLimitBytes)
        if (!space.ok) {
            return DownloadStartResult.InsufficientSpace(fileLen, space.availableBytes)
        }
        val wifiBlocked = settings.downloadWifiOnly && !allowCellular && !isOnUnmeteredOrWifi()
        if (wifiBlocked && !queueForWifiIfMetered) {
            return DownloadStartResult.NeedsCellularConfirm(fileLen)
        }

        val id = store.newId()
        val parsed = StreamBadgeParser.parseCard(stream, request.addonName, serverReachable = true)
        val badgeSummary = listOfNotNull(parsed.resolution, parsed.sizeLabel, parsed.hdr, parsed.audio).joinToString(" · ")
        val fileName = engine?.metainfo?.files?.getOrNull(resolvedIdx)?.name
            ?: inferFileName(stream, request.name)

        val record = DownloadRecord(
            id = id,
            metaId = request.metaId,
            videoId = request.videoId,
            type = request.type,
            name = request.name,
            episodeLabel = request.episodeLabel,
            sourceKind = DownloadSourceKind.TORRENT,
            status = if (wifiBlocked) DownloadStatus.WAITING_FOR_WIFI else DownloadStatus.DOWNLOADING,
            bytesDownloaded = verifiedNow,
            totalBytes = fileLen,
            streamJson = request.streamJson,
            addonName = request.addonName,
            addonId = request.addonId,
            badgeSummary = badgeSummary,
            fileName = fileName,
            remotePoster = meta?.poster ?: request.poster,
            infoHash = infoHash.lowercase(),
            fileIdx = resolvedIdx,
            allowCellularOnce = allowCellular,
            seriesVideos = request.seriesVideos,
        )
        store.upsert(record)
        bundleAssetsAsync(record, meta, activeSubtitle)

        if (!wifiBlocked) {
            // Pin running engine in place with 0ms playback interruption!
            BuiltInServerController.pinEngine(
                context = appContext,
                infoHash = infoHash,
                fileIdx = resolvedIdx,
                sources = stream.sources,
                storageDir = store.dirFor(id),
            )
            torrentStallTracker[id] = verifiedNow to System.currentTimeMillis()
            ensureMonitorRunning()
            updateServiceNotification(immediate = true)
        }
        notifyListeners(immediate = true)
        return DownloadStartResult.Started(store.get(id) ?: record)
    }

    /**
     * Zero-restart Option A mid-watch promotion for a direct HTTP/Debrid stream.
     * Attaches an [HttpProgressiveStore] to [session] so the very next `read()` tees `[P..EOF]`
     * straight to disk while gently backfilling `[0..P)` only when buffer headroom >= 25s or paused.
     */
    fun promoteHttpMidWatch(
        request: PlayRequest,
        meta: MetaDetail?,
        activeSubtitle: SubtitleItem?,
        session: PromotableHttpSession,
        bufferedAheadProvider: () -> Long,
        isPlayingProvider: () -> Boolean,
        allowCellular: Boolean = false,
        queueForWifiIfMetered: Boolean = false,
    ): DownloadStartResult {
        val stream = StreamItem.fromRawJson(request.streamJson)
            ?: return DownloadStartResult.Unsupported("Invalid stream data")
        if (!isStreamDownloadable(stream)) {
            return DownloadStartResult.Unsupported("This stream format cannot be downloaded offline")
        }
        val existing = store.findByVideoId(request.videoId).firstOrNull { it.status != DownloadStatus.FAILED }
        if (existing != null && existing.streamJson == request.streamJson) {
            return DownloadStartResult.AlreadyExists(existing)
        }

        val totalLen = session.totalLength.takeIf { it > 0L } ?: estimateSizeBytes(stream)
        val space = store.checkSpaceAvailable(totalLen, settings.downloadStorageLimitBytes)
        if (!space.ok) {
            return DownloadStartResult.InsufficientSpace(totalLen, space.availableBytes)
        }
        val wifiBlocked = settings.downloadWifiOnly && !allowCellular && !isOnUnmeteredOrWifi()
        if (wifiBlocked && !queueForWifiIfMetered) {
            return DownloadStartResult.NeedsCellularConfirm(totalLen)
        }

        val id = store.newId()
        val parsed = StreamBadgeParser.parseCard(stream, request.addonName, serverReachable = true)
        val badgeSummary = listOfNotNull(parsed.resolution, parsed.sizeLabel, parsed.hdr, parsed.audio).joinToString(" · ")
        val record = DownloadRecord(
            id = id,
            metaId = request.metaId,
            videoId = request.videoId,
            type = request.type,
            name = request.name,
            episodeLabel = request.episodeLabel,
            sourceKind = DownloadSourceKind.HTTP,
            status = if (wifiBlocked) DownloadStatus.WAITING_FOR_WIFI else DownloadStatus.DOWNLOADING,
            totalBytes = totalLen,
            streamJson = request.streamJson,
            addonName = request.addonName,
            addonId = request.addonId,
            badgeSummary = badgeSummary,
            fileName = inferFileName(stream, request.name),
            remotePoster = meta?.poster ?: request.poster,
            sourceUrl = session.resolvedUrl,
            requestHeaders = session.requestHeaders,
            allowCellularOnce = allowCellular,
            seriesVideos = request.seriesVideos,
        )
        store.upsert(record)
        bundleAssetsAsync(record, meta, activeSubtitle)

        if (!wifiBlocked) {
            val hs = createHttpStore(
                record = record,
                initialTotal = session.totalLength.takeIf { it > 0L } ?: totalLen,
                initialAcceptRanges = session.acceptRanges,
            )
            hs.setMidWatchTeeState(
                active = true,
                startOffset = session.currentOffset.get().coerceAtLeast(0L),
                bufferedAhead = bufferedAheadProvider,
                isPlaying = isPlayingProvider,
            )
            activeHttpStores[id] = hs
            session.attach(hs) { ioErr ->
                store.update(id) {
                    it.copy(status = DownloadStatus.FAILED, speedBytesPerSec = 0L, errorMessage = ioErr.message ?: "Disk write failed")
                }
                hs.close(deletePartFiles = false)
                activeHttpStores.remove(id)
                notifyListeners(immediate = true)
            }
            hs.startWorker()
            ensureMonitorRunning()
            updateServiceNotification(immediate = true)
        }
        notifyListeners(immediate = true)
        return DownloadStartResult.Started(store.get(id) ?: record)
    }

    /** Called when player stops/closes after mid-watch HTTP promotion: transitions store to full-speed background finish. */
    fun onMidWatchHttpDetached(downloadId: String) {
        activeHttpStores[downloadId]?.let { hs ->
            hs.setMidWatchTeeState(active = false)
        }
    }

    /** Cancels an active mid-watch download without stopping live playback. */
    fun cancelMidWatchKeepPlaying(downloadId: String, httpSession: PromotableHttpSession? = null) {
        val rec = store.get(downloadId) ?: return
        httpSession?.detach()
        when (rec.sourceKind) {
            DownloadSourceKind.TORRENT -> {
                rec.infoHash?.let { BuiltInServerController.unpinEngine(it, destroyIfNoCursors = false, deleteCache = false) }
                torrentStallTracker.remove(downloadId)
            }
            DownloadSourceKind.HTTP -> {
                activeHttpStores.remove(downloadId)?.close(deletePartFiles = true)
            }
            DownloadSourceKind.HLS -> {
                activeHlsStores.remove(downloadId)?.close(deleteFiles = true)
            }
        }
        store.delete(downloadId)
        pumpQueue()
        updateServiceNotification(immediate = true)
        notifyListeners(immediate = true)
    }

    // -------------------------------------------------------------------------
    // Controls: Pause, Resume, Delete, Refresh Link, Clear
    // -------------------------------------------------------------------------

    fun pause(downloadId: String, reason: String? = null) {
        val rec = store.get(downloadId) ?: return
        if (rec.status == DownloadStatus.COMPLETED) return
        pausedByPlaybackIds.remove(downloadId)
        pausedByThermalIds.remove(downloadId)
        stopActiveTransport(rec, keepPartialFiles = true)
        store.update(downloadId) {
            it.copy(
                status = DownloadStatus.PAUSED,
                speedBytesPerSec = 0L,
                errorMessage = reason,
            )
        }
        pumpQueue()
        updateServiceNotification(immediate = true)
        notifyListeners(immediate = true)
    }

    fun resume(downloadId: String, allowCellular: Boolean = false): DownloadStartResult {
        val rec = store.get(downloadId) ?: return DownloadStartResult.Unsupported("Download not found")
        if (rec.status == DownloadStatus.COMPLETED) return DownloadStartResult.AlreadyExists(rec)
        val effectiveAllowCellular = allowCellular || rec.allowCellularOnce
        if (settings.downloadWifiOnly && !effectiveAllowCellular && !isOnUnmeteredOrWifi()) {
            return DownloadStartResult.NeedsCellularConfirm((rec.totalBytes - rec.bytesDownloaded).coerceAtLeast(0L))
        }
        pausedByPlaybackIds.remove(downloadId)
        pausedByThermalIds.remove(downloadId)
        store.update(downloadId) {
            it.copy(
                status = DownloadStatus.QUEUED,
                allowCellularOnce = effectiveAllowCellular,
                errorMessage = null,
            )
        }
        pumpQueue()
        notifyListeners(immediate = true)
        return DownloadStartResult.Started(store.get(downloadId) ?: rec)
    }

    fun delete(downloadId: String) {
        val rec = store.get(downloadId) ?: return
        pausedByPlaybackIds.remove(downloadId)
        pausedByThermalIds.remove(downloadId)
        torrentStallTracker.remove(downloadId)
        stopActiveTransport(rec, keepPartialFiles = false)
        store.delete(downloadId)
        pumpQueue()
        updateServiceNotification(immediate = true)
        notifyListeners(immediate = true)
    }

    fun clearAll() {
        val allRecs = store.all()
        for (rec in allRecs) {
            stopActiveTransport(rec, keepPartialFiles = false)
        }
        pausedByPlaybackIds.clear()
        pausedByThermalIds.clear()
        torrentStallTracker.clear()
        store.clearAll()
        DownloadService.stop(appContext)
        notifyListeners(immediate = true)
    }

    fun clearWatched(): Int {
        var count = 0
        for (rec in completed()) {
            if (progress.isVideoWatched(rec.videoId) && rec.videoId != activePlaybackVideoId) {
                delete(rec.id)
                count++
            }
        }
        return count
    }

    /** Re-resolves a fresh stream URL from addons for a [DownloadStatus.LINK_EXPIRED] HTTP/HLS download. */
    fun refreshAndResume(downloadId: String) {
        val rec = store.get(downloadId) ?: return
        if (rec.sourceKind != DownloadSourceKind.HTTP && rec.sourceKind != DownloadSourceKind.HLS) {
            resume(downloadId)
            return
        }
        store.update(downloadId) { it.copy(status = DownloadStatus.PREPARING, errorMessage = "Refreshing link…") }
        notifyListeners(immediate = true)
        scope.launch {
            try {
                val groups = repositoryProvider().streams(rec.type, rec.videoId)
                val candidates = groups.flatMap { g -> g.streams.map { g.addon.manifest.name to it } }
                val match = candidates.firstOrNull { (addon, s) ->
                    !s.url.isNullOrBlank() &&
                        addon == rec.addonName &&
                        (s.behaviorHints?.filename == rec.fileName || s.displayName.contains(rec.fileName.substringBeforeLast('.'), ignoreCase = true))
                } ?: candidates.firstOrNull { (addon, s) -> !s.url.isNullOrBlank() && addon == rec.addonName }
                    ?: candidates.firstOrNull { (_, s) -> !s.url.isNullOrBlank() && isStreamDownloadable(s) }

                val fresh = match?.second
                val playable = fresh?.let { StreamResolver.resolve(it, "") }
                if (fresh == null || playable == null) {
                    store.update(downloadId) {
                        it.copy(status = DownloadStatus.LINK_EXPIRED, errorMessage = "Couldn't find a fresh link — pick another stream")
                    }
                    notifyListeners(immediate = true)
                    return@launch
                }
                store.update(downloadId) {
                    it.copy(
                        sourceUrl = playable.url,
                        requestHeaders = playable.headers,
                        streamJson = fresh.rawJsonString(),
                        status = DownloadStatus.QUEUED,
                        errorMessage = null,
                    )
                }
                activeHttpStores[downloadId]?.updateSource(playable.url, playable.headers)
                activeHlsStores[downloadId]?.updateSource(playable.url, playable.headers)
                pumpQueue()
                notifyListeners(immediate = true)
            } catch (t: Throwable) {
                store.update(downloadId) {
                    it.copy(status = DownloadStatus.LINK_EXPIRED, errorMessage = t.message ?: "Failed to refresh link")
                }
                notifyListeners(immediate = true)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Playback, Network, Thermal, Watched & FGS Lifecycle Hooks
    // -------------------------------------------------------------------------

    fun onOnlinePlaybackStarted(playingVideoId: String?) {
        activePlaybackVideoId = playingVideoId
        if (!settings.pauseDownloadsWhileStreaming || playingVideoId == null) return
        val active = store.all().filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
        for (rec in active) {
            if (rec.videoId != playingVideoId) {
                pausedByPlaybackIds.add(rec.id)
                stopActiveTransport(rec, keepPartialFiles = true)
                store.update(rec.id) {
                    it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, errorMessage = "Paused while streaming")
                }
            }
        }
        updateServiceNotification(immediate = true)
        notifyListeners(immediate = true)
    }

    fun onPlaybackStopped() {
        activePlaybackVideoId = null
        if (pausedByPlaybackIds.isNotEmpty()) {
            val toResume = pausedByPlaybackIds.toList()
            pausedByPlaybackIds.clear()
            for (id in toResume) {
                val rec = store.get(id) ?: continue
                if (rec.status == DownloadStatus.PAUSED) {
                    store.update(id) { it.copy(status = DownloadStatus.QUEUED, errorMessage = null) }
                }
            }
            pumpQueue()
            notifyListeners(immediate = true)
        }
        // Finalize any 100%-downloaded torrent that deferred rename while active playback cursors were open
        if (!closed) {
            runCatching { monitorExec.execute { runCatching { tickMonitor() } } }
        }
    }

    fun onVideoMarkedWatched(videoId: String) {
        if (!settings.autoDeleteWatchedDownloads) return
        if (videoId == activePlaybackVideoId) return
        val completed = store.findCompleted(videoId) ?: return
        delete(completed.id)
    }

    fun onForegroundServiceTimeout() {
        val active = store.all().filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
        for (rec in active) {
            stopActiveTransport(rec, keepPartialFiles = true)
            store.update(rec.id) {
                it.copy(
                    status = DownloadStatus.PAUSED,
                    speedBytesPerSec = 0L,
                    errorMessage = "Paused by Android time limit — tap to resume",
                )
            }
        }
        notifyListeners(immediate = true)
    }

    private fun onNetworkChanged() {
        if (closed) return
        val wifiOk = isOnUnmeteredOrWifi()
        if (!wifiOk && settings.downloadWifiOnly) {
            val active = store.all().filter {
                (it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING) && !it.allowCellularOnce
            }
            for (rec in active) {
                stopActiveTransport(rec, keepPartialFiles = true)
                store.update(rec.id) {
                    it.copy(status = DownloadStatus.WAITING_FOR_WIFI, speedBytesPerSec = 0L, errorMessage = "Waiting for Wi-Fi")
                }
            }
            updateServiceNotification(immediate = true)
            notifyListeners(immediate = true)
        } else if (wifiOk) {
            val waiting = store.all().filter { it.status == DownloadStatus.WAITING_FOR_WIFI }
            if (waiting.isNotEmpty()) {
                for (rec in waiting) {
                    store.update(rec.id) { it.copy(status = DownloadStatus.QUEUED, errorMessage = null) }
                }
                pumpQueue()
                notifyListeners(immediate = true)
            }
        }
    }

    private fun onThermalStatusChanged(status: Int) {
        if (closed || !settings.downloadThermalProtection) {
            applyThermalThrottle(1.0f)
            return
        }
        when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> {
                val active = store.all().filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
                for (rec in active) {
                    pausedByThermalIds.add(rec.id)
                    stopActiveTransport(rec, keepPartialFiles = true)
                    store.update(rec.id) {
                        it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, errorMessage = "Paused to let phone cool down")
                    }
                }
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            }
            status >= PowerManager.THERMAL_STATUS_MODERATE -> {
                applyThermalThrottle(0.5f)
            }
            else -> {
                applyThermalThrottle(1.0f)
                if (pausedByThermalIds.isNotEmpty()) {
                    val toResume = pausedByThermalIds.toList()
                    pausedByThermalIds.clear()
                    for (id in toResume) {
                        val rec = store.get(id) ?: continue
                        if (rec.status == DownloadStatus.PAUSED) {
                            store.update(id) { it.copy(status = DownloadStatus.QUEUED, errorMessage = null) }
                        }
                    }
                    pumpQueue()
                    notifyListeners(immediate = true)
                }
            }
        }
    }

    private fun applyThermalThrottle(factor: Float) {
        BuiltInServerController.applyThermalThrottle(factor)
        activeHttpStores.values.forEach { it.thermalThrottleFactor = factor }
        activeHlsStores.values.forEach { it.thermalThrottleFactor = factor }
    }

    // -------------------------------------------------------------------------
    // Concurrency = 1 Queue Pump & Monitors
    // -------------------------------------------------------------------------

    private fun pumpQueue() {
        if (closed) return
        val nextToStart: DownloadRecord? = synchronized(stateLock) {
            val all = store.all()
            val alreadyRunning = all.any { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
            if (alreadyRunning) return@synchronized null

            // Respect pause-while-streaming when another video is playing
            val playingId = activePlaybackVideoId
            if (settings.pauseDownloadsWhileStreaming && playingId != null) {
                val matchingPlaying = all.firstOrNull { it.status == DownloadStatus.QUEUED && it.videoId == playingId }
                if (matchingPlaying == null) return@synchronized null
            }

            if (settings.downloadThermalProtection && isThermalOrBatteryBlocked()) {
                return@synchronized null
            }

            val candidate = all.firstOrNull { it.status == DownloadStatus.QUEUED } ?: return@synchronized null
            if (settings.downloadWifiOnly && !candidate.allowCellularOnce && !isOnUnmeteredOrWifi()) {
                store.update(candidate.id) {
                    it.copy(status = DownloadStatus.WAITING_FOR_WIFI, errorMessage = "Waiting for Wi-Fi")
                }
                return@synchronized null
            }
            store.update(candidate.id) { it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null) }
        }

        if (nextToStart != null) {
            startTransport(nextToStart)
            ensureMonitorRunning()
        }
        updateServiceNotification(immediate = true)
    }

    private fun isThermalOrBatteryBlocked(): Boolean {
        val thermal = runCatching { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
            .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) return true
        val bm = batteryManager ?: return false
        val pct = runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrDefault(100)
        val charging = runCatching { bm.isCharging }.getOrDefault(true)
        return pct in 1 until LOW_BATTERY_PCT && !charging
    }

    private fun startTransport(record: DownloadRecord) {
        when (record.sourceKind) {
            DownloadSourceKind.TORRENT -> {
                val ih = record.infoHash ?: run {
                    store.update(record.id) { it.copy(status = DownloadStatus.FAILED, errorMessage = "Missing infoHash") }
                    pumpQueue()
                    return
                }
                val stream = StreamItem.fromRawJson(record.streamJson)
                val sources = stream?.sources.orEmpty()
                scope.launch {
                    try {
                        BuiltInServerController.pinEngine(
                            context = appContext,
                            infoHash = ih,
                            fileIdx = record.fileIdx ?: -1,
                            sources = sources,
                            storageDir = store.dirFor(record.id),
                        )
                        torrentStallTracker[record.id] = record.bytesDownloaded to System.currentTimeMillis()
                    } catch (t: Throwable) {
                        store.update(record.id) {
                            it.copy(status = DownloadStatus.FAILED, errorMessage = t.message ?: "Torrent engine failed")
                        }
                        pumpQueue()
                        notifyListeners(immediate = true)
                    }
                }
            }
            DownloadSourceKind.HTTP -> {
                val url = record.sourceUrl
                if (url.isNullOrBlank()) {
                    store.update(record.id) { it.copy(status = DownloadStatus.FAILED, errorMessage = "Missing stream URL") }
                    pumpQueue()
                    return
                }
                val hs = activeHttpStores[record.id]?.takeIf { !it.isClosed() } ?: createHttpStore(record).also {
                    activeHttpStores[record.id] = it
                }
                hs.startWorker()
            }
            DownloadSourceKind.HLS -> {
                val url = record.sourceUrl
                if (url.isNullOrBlank()) {
                    store.update(record.id) { it.copy(status = DownloadStatus.FAILED, errorMessage = "Missing HLS URL") }
                    pumpQueue()
                    return
                }
                val hls = activeHlsStores[record.id]?.takeIf { !it.isClosed() } ?: createHlsStore(record).also {
                    activeHlsStores[record.id] = it
                }
                hls.startWorker()
            }
        }
    }

    private fun createHttpStore(
        record: DownloadRecord,
        initialTotal: Long = record.totalBytes,
        initialAcceptRanges: Boolean = true,
    ): HttpProgressiveStore {
        val ext = guessExtension(record.fileName)
        return HttpProgressiveStore(
            dir = store.dirFor(record.id),
            destFileName = "media.$ext",
            initialTotalLength = initialTotal,
            initialAcceptRanges = initialAcceptRanges,
            initialUrl = record.sourceUrl.orEmpty(),
            initialHeaders = record.requestHeaders,
            http = http,
            onProgress = { downloaded, total, speed ->
                store.update(record.id) {
                    it.copy(
                        bytesDownloaded = downloaded,
                        totalBytes = if (total > 0L) total else it.totalBytes,
                        speedBytesPerSec = speed,
                    )
                }
                updateServiceNotification(immediate = false)
                notifyListeners(immediate = false)
            },
            onCompleted = { finalFile ->
                activeHttpStores.remove(record.id)
                store.update(record.id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        bytesDownloaded = finalFile.length(),
                        totalBytes = finalFile.length(),
                        speedBytesPerSec = 0L,
                        mediaPath = finalFile.absolutePath,
                        completedAt = System.currentTimeMillis(),
                        errorMessage = null,
                    )
                }
                pumpQueue()
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            },
            onLinkExpired = { code ->
                activeHttpStores.remove(record.id)?.close(deletePartFiles = false)
                store.update(record.id) {
                    it.copy(
                        status = DownloadStatus.LINK_EXPIRED,
                        speedBytesPerSec = 0L,
                        errorMessage = "Link expired (HTTP $code) — tap Refresh to resume",
                    )
                }
                pumpQueue()
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            },
            onFailed = { msg ->
                activeHttpStores.remove(record.id)?.close(deletePartFiles = false)
                store.update(record.id) {
                    it.copy(
                        status = DownloadStatus.FAILED,
                        speedBytesPerSec = 0L,
                        errorMessage = msg,
                    )
                }
                pumpQueue()
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            },
        )
    }

    private fun createHlsStore(record: DownloadRecord): HlsOfflineStore {
        return HlsOfflineStore(
            dir = store.dirFor(record.id),
            initialUrl = record.sourceUrl.orEmpty(),
            initialHeaders = record.requestHeaders,
            http = http,
            maxResolution = settings.autoPickMaxResolution,
            preferredAudioLang = settings.preferredAudioLang,
            onProgress = { downloaded, estimatedTotal, speed ->
                store.update(record.id) {
                    it.copy(
                        bytesDownloaded = downloaded,
                        totalBytes = if (estimatedTotal > 0L) estimatedTotal else it.totalBytes,
                        speedBytesPerSec = speed,
                    )
                }
                updateServiceNotification(immediate = false)
                notifyListeners(immediate = false)
            },
            onCompleted = { playlistFile, totalBytes ->
                activeHlsStores.remove(record.id)
                store.update(record.id) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        bytesDownloaded = totalBytes,
                        totalBytes = totalBytes,
                        speedBytesPerSec = 0L,
                        mediaPath = playlistFile.absolutePath,
                        completedAt = System.currentTimeMillis(),
                        errorMessage = null,
                    )
                }
                pumpQueue()
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            },
            onLinkExpired = { code ->
                activeHlsStores.remove(record.id)?.close(deleteFiles = false)
                store.update(record.id) {
                    it.copy(
                        status = DownloadStatus.LINK_EXPIRED,
                        speedBytesPerSec = 0L,
                        errorMessage = "Link expired (HTTP $code) — tap Refresh to resume",
                    )
                }
                pumpQueue()
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            },
            onFailed = { msg ->
                activeHlsStores.remove(record.id)?.close(deleteFiles = false)
                store.update(record.id) {
                    it.copy(
                        status = DownloadStatus.FAILED,
                        speedBytesPerSec = 0L,
                        errorMessage = msg,
                    )
                }
                pumpQueue()
                updateServiceNotification(immediate = true)
                notifyListeners(immediate = true)
            },
        )
    }

    private fun stopActiveTransport(record: DownloadRecord, keepPartialFiles: Boolean) {
        when (record.sourceKind) {
            DownloadSourceKind.TORRENT -> {
                record.infoHash?.let { ih ->
                    if (keepPartialFiles) {
                        BuiltInServerController.activeServer()?.getEngine(ih)?.let { eng ->
                            eng.setPaused(true)
                            eng.pieceStore?.saveBitfieldNow()
                        }
                    } else {
                        BuiltInServerController.unpinEngine(ih, destroyIfNoCursors = true, deleteCache = true)
                    }
                }
            }
            DownloadSourceKind.HTTP -> {
                val hs = activeHttpStores.remove(record.id)
                if (hs != null) {
                    if (keepPartialFiles) hs.close(deletePartFiles = false)
                    else hs.close(deletePartFiles = true)
                }
            }
            DownloadSourceKind.HLS -> {
                val hls = activeHlsStores.remove(record.id)
                if (hls != null) {
                    hls.close(deleteFiles = !keepPartialFiles)
                }
            }
        }
    }

    private fun ensureMonitorRunning() {
        synchronized(stateLock) {
            if (monitorFuture != null && !monitorFuture!!.isDone) return
            monitorFuture = monitorExec.scheduleAtFixedRate(
                { runCatching { tickMonitor() } },
                1L,
                2L,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun tickMonitor() {
        if (closed) return
        val activeList = store.all().filter { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
        if (activeList.isEmpty()) {
            synchronized(stateLock) {
                monitorFuture?.cancel(false)
                monitorFuture = null
            }
            DownloadService.stop(appContext)
            return
        }

        // Low-battery check
        if (settings.downloadThermalProtection && isThermalOrBatteryBlocked()) {
            for (rec in activeList) {
                stopActiveTransport(rec, keepPartialFiles = true)
                store.update(rec.id) {
                    it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, errorMessage = "Paused on low battery or heat")
                }
            }
            updateServiceNotification(immediate = true)
            notifyListeners(immediate = true)
            return
        }

        val now = System.currentTimeMillis()
        for (rec in activeList) {
            if (rec.sourceKind != DownloadSourceKind.TORRENT) continue
            val ih = rec.infoHash ?: continue
            val engine = BuiltInServerController.activeServer()?.getEngine(ih) ?: continue
            val resolvedIdx = engine.resolveFileIndex(rec.fileIdx) ?: continue
            val fileEntry = engine.metainfo?.files?.getOrNull(resolvedIdx) ?: continue
            val (verifiedBytes, totalLen) = engine.fileProgress(resolvedIdx) ?: continue
            val speed = engine.currentDownloadSpeed()

            if (engine.isFileComplete(resolvedIdx)) {
                // Halt peer network/CPU work immediately once 100% of file pieces are verified
                engine.setPaused(true)
                if (engine.hasActiveCursors()) {
                    // Keep PieceStore open while playback is reading locally; finalize when playback stops
                    store.update(rec.id) {
                        it.copy(
                            bytesDownloaded = totalLen,
                            totalBytes = totalLen,
                            speedBytesPerSec = 0L,
                            fileIdx = resolvedIdx,
                            fileName = fileEntry.name,
                        )
                    }
                } else {
                    finalizeTorrentDownload(rec, engine, resolvedIdx, fileEntry.name)
                }
                continue
            }

            store.update(rec.id) {
                it.copy(
                    bytesDownloaded = verifiedBytes,
                    totalBytes = totalLen,
                    speedBytesPerSec = speed,
                    fileIdx = resolvedIdx,
                    fileName = fileEntry.name,
                )
            }

            // 90-second zero-progress stall guard when 0 unchoked peers
            val prev = torrentStallTracker[rec.id]
            if (prev == null || verifiedBytes > prev.first || engine.unchokedPeerCount() > 0) {
                torrentStallTracker[rec.id] = verifiedBytes to now
            } else if (now - prev.second >= TORRENT_STALL_TIMEOUT_MS) {
                torrentStallTracker.remove(rec.id)
                BuiltInServerController.unpinEngine(ih, destroyIfNoCursors = true, deleteCache = false)
                store.update(rec.id) {
                    it.copy(
                        status = DownloadStatus.STALLED,
                        speedBytesPerSec = 0L,
                        errorMessage = "No active peers — tap to retry or pick another stream",
                    )
                }
                pumpQueue()
                notifyListeners(immediate = true)
                continue
            }
        }
        updateServiceNotification(immediate = false)
        notifyListeners(immediate = false)
    }

    private fun finalizeTorrentDownload(
        rec: DownloadRecord,
        engine: io.github.stremioauto.server.TorrentEngine,
        fileIdx: Int,
        fileName: String,
    ) {
        val ext = guessExtension(fileName)
        val destFile = File(store.dirFor(rec.id), "media.$ext")
        val ok = engine.exportCompletedFile(fileIdx, destFile)
        val ih = rec.infoHash
        if (ih != null) {
            BuiltInServerController.unpinEngine(ih, destroyIfNoCursors = false, deleteCache = false)
            BuiltInServerController.activeServer()?.removeEngine(ih, deleteCache = false)
        }
        torrentStallTracker.remove(rec.id)
        if (ok && destFile.isFile) {
            store.update(rec.id) {
                it.copy(
                    status = DownloadStatus.COMPLETED,
                    bytesDownloaded = destFile.length(),
                    totalBytes = destFile.length(),
                    speedBytesPerSec = 0L,
                    fileIdx = fileIdx,
                    fileName = fileName,
                    mediaPath = destFile.absolutePath,
                    completedAt = System.currentTimeMillis(),
                    errorMessage = null,
                )
            }
        } else {
            store.update(rec.id) {
                it.copy(
                    status = DownloadStatus.FAILED,
                    speedBytesPerSec = 0L,
                    errorMessage = "Failed to finalize downloaded file",
                )
            }
        }
        pumpQueue()
        updateServiceNotification(immediate = true)
        notifyListeners(immediate = true)
    }

    private fun bundleAssetsAsync(record: DownloadRecord, meta: MetaDetail?, activeSubtitle: SubtitleItem?) {
        scope.launch {
            val resolvedMeta = meta ?: runCatching { repositoryProvider().meta(record.type, record.metaId) }.getOrNull()
            val (metaPath, posterPath, backdropPath) = store.saveMetaBundle(
                id = record.id,
                meta = resolvedMeta,
                fallbackPosterUrl = record.remotePoster,
                http = http,
            )
            val remoteSubs = runCatching { repositoryProvider().subtitles(record.type, record.videoId) }.getOrDefault(emptyList())
            val savedSubs = store.saveSubtitles(
                id = record.id,
                candidates = remoteSubs,
                preferredLang = settings.preferredSubtitleLang,
                activeSubtitle = activeSubtitle,
                http = http,
            )
            store.update(record.id) { cur ->
                cur.copy(
                    metaPath = metaPath ?: cur.metaPath,
                    posterPath = posterPath ?: cur.posterPath,
                    backdropPath = backdropPath ?: cur.backdropPath,
                    subtitles = if (savedSubs.isNotEmpty()) savedSubs else cur.subtitles,
                )
            }
            notifyListeners(immediate = true)
        }
    }

    private fun updateServiceNotification(immediate: Boolean) {
        val now = System.currentTimeMillis()
        if (!immediate && now - lastNotifUpdateMs < 1500L) return
        lastNotifUpdateMs = now
        val active = store.all().firstOrNull { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.PREPARING }
        if (active == null) {
            DownloadService.stop(appContext)
            return
        }
        val pct = active.progressPercent
        val speedStr = if (active.speedBytesPerSec > 0L) " · ${formatBytesShort(active.speedBytesPerSec)}/s" else ""
        val sub = "${pct}%$speedStr" + (active.episodeLabel?.let { " · $it" } ?: "")
        DownloadService.startOrUpdate(appContext, active.id, active.name, sub, pct)
    }

    fun closeForTest() {
        closed = true
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        BuiltInServerController.onPlaybackIdle = null
        monitorExec.shutdownNow()
        activeHttpStores.values.forEach { runCatching { it.close(deletePartFiles = false) } }
        activeHttpStores.clear()
        activeHlsStores.values.forEach { runCatching { it.close(deleteFiles = false) } }
        activeHlsStores.clear()
        DownloadService.stop(appContext)
        scope.cancel()
        listeners.clear()
    }

    companion object {
        private const val TORRENT_STALL_TIMEOUT_MS = 90_000L
        private const val LOW_BATTERY_PCT = 15

        private fun estimateSizeBytes(stream: StreamItem): Long {
            val fromRaw = (stream.raw["behaviorHints"] as? kotlinx.serialization.json.JsonObject)
                ?.get("videoSize")?.toString()?.trim('"')?.toLongOrNull()
            if (fromRaw != null && fromRaw > 0L) return fromRaw
            return StreamBadgeParser.parseCard(stream, "", true).sizeBytes.coerceAtLeast(0L)
        }

        private fun inferFileName(stream: StreamItem, fallbackName: String): String {
            stream.behaviorHints?.filename?.takeIf { it.isNotBlank() }?.let { return it }
            stream.url?.substringAfterLast('/')?.substringBefore('?')?.takeIf { it.contains('.') && it.length < 180 }?.let { return it }
            return "${fallbackName.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(80)}.mp4"
        }

        private fun guessExtension(fileName: String): String {
            val raw = fileName.substringAfterLast('.', "").lowercase()
            return if (raw in setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts")) raw else "mp4"
        }
    }
}
