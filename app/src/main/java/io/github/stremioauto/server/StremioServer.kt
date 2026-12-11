package io.github.stremioauto.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin port of Stremio's EngineFS + HTTP streaming server (`server.js` v4.20.8).
 *
 * Implements:
 * - CORS (`OPTIONS` preflight + `Access-Control-Allow-Origin: *`)
 * - `GET /settings`, `POST /settings`
 * - `GET /network-info`, `GET /favicon.ico` (404)
 * - `GET /stats.json`, `GET /:infoHash/stats.json`, `GET /:infoHash/:idx/stats.json`
 * - `ALL /:infoHash/create`, `ALL /create`
 * - `GET /:infoHash/remove`, `GET /removeAll`
 * - `GET / HEAD /:infoHash/:idx` and `/:infoHash/:idx/<name>` (Range 206, DLNA headers, `-1` GuessFileIdx,
 *   filename route, `?f=` fileMustInclude, `?tr=` trackers, `?external=1` 307, `?download=1`, `?subtitles=`)
 * - `GET /subtitles.vtt`, `GET /subtitles.srt`
 * - `ALL /proxy/:opts/:pathname*` (including HLS `.m3u8` URL rewriting)
 */
class StremioServer(
    private val cacheRoot: File,
    private val host: String = "127.0.0.1",
    private val preferredPorts: List<Int> = listOf(11470, 11471, 11472, 11473, 11474),
    http: OkHttpClient? = null,
    private val defaultTrackers: List<String> = DEFAULT_TRACKERS,
    private val enableDhtFallback: Boolean = true,
    private val proxyAllowInsecureTls: Boolean = false,
    private val allowLocalFileCreate: Boolean = false,
    private val defaultMaxConnections: Int = 55,
    private val allowSeeding: Boolean = true,
    private val windowedStreamingProvider: () -> Boolean = { false },
    private val softSpeedLimitBytesPerSec: Long = 0L,
) : Closeable {

    private val httpClient: OkHttpClient = http ?: OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val proxyHttpClient: OkHttpClient = if (proxyAllowInsecureTls) {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustAll), SecureRandom())
        }
        httpClient.newBuilder()
            .sslSocketFactory(sslCtx.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    } else {
        httpClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var boundPort: Int = -1
    @Volatile private var pool: ExecutorService? = null
    private val running = AtomicBoolean(false)

    private val engines = ConcurrentHashMap<String, TorrentEngine>()
    private val settingsLock = Any()
    private val settingsValues = LinkedHashMap<String, JsonElement>().apply {
        put("appPath", JsonPrimitive(cacheRoot.absolutePath))
        put("cacheRoot", JsonPrimitive(cacheRoot.absolutePath))
        put("cacheSize", JsonPrimitive(2_147_483_648L)) // 2 GiB
        put("btMaxConnections", JsonPrimitive(defaultMaxConnections))
        put("btHandshakeTimeout", JsonPrimitive(20_000))
        put("btRequestTimeout", JsonPrimitive(4_000))
        put("btDownloadSpeedSoftLimit", JsonPrimitive(2_621_440))
        put("btDownloadSpeedHardLimit", JsonPrimitive(3_670_016))
        put("btMinPeersForStable", JsonPrimitive(5))
        put("remoteHttps", JsonPrimitive(""))
        put("localAddonEnabled", JsonPrimitive(false))
        put("transcodeHorsepower", JsonPrimitive(0.75))
        put("transcodeMaxBitRate", JsonPrimitive(0))
        put("transcodeConcurrency", JsonPrimitive(1))
        put("transcodeTrackConcurrency", JsonPrimitive(1))
        put("transcodeHardwareAccel", JsonPrimitive(false))
        put("transcodeProfile", JsonPrimitive(""))
        put("allTranscodeProfiles", JsonArray(emptyList()))
        put("proxyStreamsEnabled", JsonPrimitive(false))
    }

    val port: Int get() = boundPort
    val baseUrl: String get() = "http://$host:$port"
    val isRunning: Boolean get() = running.get() && boundPort > 0

    fun start(): String {
        if (!running.compareAndSet(false, true)) return baseUrl
        var bound: ServerSocket? = null
        var exec: ExecutorService? = null
        try {
            cacheRoot.mkdirs()

            val bindAddr = InetAddress.getByName(host)
            for (p in preferredPorts) {
                bound = runCatching { ServerSocket(p, 64, bindAddr) }.getOrNull()
                if (bound != null) break
            }
            if (bound == null) {
                bound = ServerSocket(0, 64, bindAddr)
            }
            serverSocket = bound
            boundPort = bound.localPort

            exec = Executors.newCachedThreadPool { r ->
                Thread(r, "stremio-srv").apply { isDaemon = true }
            }
            pool = exec
            val srv = bound
            exec.execute { acceptLoop(srv) }
            return baseUrl
        } catch (t: Throwable) {
            runCatching { bound?.close() }
            runCatching { exec?.shutdownNow() }
            serverSocket = null
            boundPort = -1
            pool = null
            running.set(false)
            throw t
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running.get() && !server.isClosed) {
            try {
                val sock = server.accept()
                val exec = pool
                if (!running.get() || exec == null) {
                    runCatching { sock.close() }
                    break
                }
                try {
                    exec.execute { handleClient(sock) }
                } catch (_: RejectedExecutionException) {
                    runCatching { sock.close() }
                    break
                }
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    /** Exposed for tests/seeding: gets an active engine by lowercase infoHash if present. */
    fun getEngine(infoHash: String): TorrentEngine? = engines[infoHash.lowercase()]

    /** Exposed for tests: installs a pre-seeded engine so this server seeds a torrent locally. */
    fun seedTorrent(meta: TorrentMetainfo, contiguousBytes: ByteArray): TorrentEngine {
        val ih = meta.infoHashHex.lowercase()
        val eng = getOrCreateEngine(ih, initialMetainfo = meta, sources = emptyList())
        eng.seedLocal(meta, contiguousBytes)
        return eng
    }

    private fun getOrCreateEngine(
        infoHashLower: String,
        initialMetainfo: TorrentMetainfo? = null,
        sources: List<String> = emptyList(),
    ): TorrentEngine {
        if (!running.get()) throw IllegalStateException("Server stopped")
        val existing = engines[infoHashLower]
        if (existing != null) {
            if (sources.isNotEmpty()) existing.addSources(sources)
            return existing
        }
        val maxConn = synchronized(settingsLock) {
            settingsValues["btMaxConnections"]?.jsonPrimitive?.intOrNull ?: 55
        }
        val hsTimeout = minOf(
            synchronized(settingsLock) {
                settingsValues["btHandshakeTimeout"]?.jsonPrimitive?.intOrNull ?: 6_000
            },
            6_000,
        )
        val created = TorrentEngine(
            infoHashHex = infoHashLower,
            cacheDir = File(cacheRoot, infoHashLower),
            http = httpClient,
            initialMetainfo = initialMetainfo,
            maxConnections = maxConn,
            handshakeTimeoutMs = hsTimeout,
            enableListener = true,
            allowSeeding = allowSeeding,
            windowedStreamingProvider = windowedStreamingProvider,
            softSpeedLimitBytesPerSec = softSpeedLimitBytesPerSec,
        )
        val prev = engines.putIfAbsent(infoHashLower, created)
        val eng = if (prev != null) {
            created.destroy(deleteCache = false)
            prev
        } else {
            created
        }
        if (!running.get()) {
            removeEngine(infoHashLower)
            throw IllegalStateException("Server stopped")
        }

        val effectiveSources = buildList {
            addAll(sources)
            if (initialMetainfo == null) {
                addAll(defaultTrackers)
                if (enableDhtFallback) add("dht:$infoHashLower")
            }
        }
        if (effectiveSources.isNotEmpty()) {
            eng.addSources(effectiveSources)
        }
        return eng
    }

    /** Creates or pins a file-scoped engine for offline downloads (loading saved metadata/bitfield if present). */
    fun getOrCreatePinnedEngine(
        infoHashLower: String,
        fileIdx: Int,
        sources: List<String> = emptyList(),
        storageDir: File,
    ): TorrentEngine {
        if (!running.get()) throw IllegalStateException("Server stopped")
        val existing = engines[infoHashLower]
        if (existing != null) {
            existing.pinnedForDownload = true
            val resolved = existing.resolveFileIndex(fileIdx)
            if (resolved != null) existing.pinnedFileIndex = resolved
            existing.setPaused(false)
            if (sources.isNotEmpty()) existing.addSources(sources)
            return existing
        }
        val cachedMeta = PieceStore.loadMetainfo(storageDir)
        val maxConn = synchronized(settingsLock) {
            settingsValues["btMaxConnections"]?.jsonPrimitive?.intOrNull ?: defaultMaxConnections
        }
        val hsTimeout = minOf(
            synchronized(settingsLock) {
                settingsValues["btHandshakeTimeout"]?.jsonPrimitive?.intOrNull ?: 6_000
            },
            6_000,
        )
        val created = TorrentEngine(
            infoHashHex = infoHashLower,
            cacheDir = storageDir,
            http = httpClient,
            initialMetainfo = cachedMeta,
            maxConnections = maxConn,
            handshakeTimeoutMs = hsTimeout,
            enableListener = true,
            allowSeeding = allowSeeding,
            windowedStreamingProvider = windowedStreamingProvider,
            softSpeedLimitBytesPerSec = softSpeedLimitBytesPerSec,
            targetFileIndex = fileIdx,
            customStorageDir = storageDir,
        ).apply {
            pinnedForDownload = true
        }
        val prev = engines.putIfAbsent(infoHashLower, created)
        val eng = if (prev != null) {
            created.destroy(deleteCache = false)
            prev.pinnedForDownload = true
            prev.resolveFileIndex(fileIdx)?.let { prev.pinnedFileIndex = it }
            prev
        } else {
            created
        }
        if (!running.get()) {
            removeEngine(infoHashLower, deleteCache = false)
            throw IllegalStateException("Server stopped")
        }
        val effectiveSources = buildList {
            addAll(sources)
            addAll(defaultTrackers)
            if (enableDhtFallback) add("dht:$infoHashLower")
        }
        if (effectiveSources.isNotEmpty()) {
            eng.addSources(effectiveSources)
        }
        return eng
    }

    fun activeEngineCount(): Int = engines.size

    fun activeInfoHashes(): Set<String> = engines.keys.toSet()

    fun pauseEngine(infoHash: String) {
        engines[infoHash.lowercase()]?.setPaused(true)
    }

    fun resumeEngine(infoHash: String) {
        engines[infoHash.lowercase()]?.setPaused(false)
    }

    fun pauseAllEngines() {
        for (eng in engines.values) eng.setPaused(true)
    }

    fun removeEngine(infoHash: String, deleteCache: Boolean = true) {
        engines.remove(infoHash.lowercase())?.destroy(deleteCache = deleteCache)
    }

    fun removeAllEngines() {
        val keys = engines.keys.toList()
        for (k in keys) removeEngine(k, deleteCache = true)
    }

    // ---------------------------------------------------------------------------------------------
    // HTTP/1.1 Connection & Request Handling
    // ---------------------------------------------------------------------------------------------

    private data class HttpRequest(
        val method: String,
        val rawTarget: String,
        val path: String,
        val rawQuery: String,
        val queryParams: Map<String, List<String>>,
        val headers: Map<String, String>, // lowercased keys
        val body: ByteArray,
        val payloadTooLarge: Boolean = false,
    ) {
        fun queryFirst(name: String): String? = queryParams[name]?.firstOrNull()
        fun queryAll(name: String): List<String> = queryParams[name].orEmpty()
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 30_000
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                val req = readHttpRequest(input) ?: return
                if (req.payloadTooLarge) {
                    writeResponse(output, 413, "Payload Too Large", corsHeaders(req), ByteArray(0))
                } else {
                    routeRequest(req, output)
                }
                output.flush()
            }
        }
    }

    private fun readHttpRequest(input: InputStream): HttpRequest? {
        val requestLine = readLineCrlf(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val rawTarget = parts[1]

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLineCrlf(input) ?: break
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADER_COUNT) return null
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                headers[k] = if (k in headers) "${headers[k]}, $v" else v
            }
        }

        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val rawQuery = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val queryParams = parseQueryString(rawQuery)

        val contentLenLong = headers["content-length"]?.toLongOrNull() ?: 0L
        if (contentLenLong > MAX_BODY_BYTES.toLong()) {
            return HttpRequest(method, rawTarget, path, rawQuery, queryParams, headers, ByteArray(0), payloadTooLarge = true)
        }
        val contentLen = contentLenLong.toInt()
        val body = if (contentLen in 1..MAX_BODY_BYTES) {
            val buf = ByteArray(contentLen)
            var off = 0
            while (off < contentLen) {
                val n = input.read(buf, off, contentLen - off)
                if (n < 0) break
                off += n
            }
            if (off == contentLen) buf else buf.copyOf(off)
        } else if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            readChunkedBody(input)
        } else {
            ByteArray(0)
        }

        return HttpRequest(method, rawTarget, path, rawQuery, queryParams, headers, body)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val baos = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLineCrlf(input) ?: break
            val size = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size <= 0) {
                readLineCrlf(input)
                break
            }
            if (baos.size() + size > MAX_BODY_BYTES) break
            val chunk = ByteArray(size)
            var off = 0
            while (off < size) {
                val n = input.read(chunk, off, size - off)
                if (n < 0) break
                off += n
            }
            baos.write(chunk, 0, off)
            readLineCrlf(input) // trailing CRLF
        }
        return baos.toByteArray()
    }

    private fun readLineCrlf(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val arr = baos.toByteArray()
                val len = if (prev == '\r'.code && arr.isNotEmpty()) arr.size - 1 else arr.size
                return String(arr, 0, len, Charsets.ISO_8859_1)
            }
            if (baos.size() >= MAX_HEADER_LINE_BYTES) return null
            baos.write(b)
            prev = b
        }
    }

    private fun parseQueryString(rawQuery: String): Map<String, List<String>> {
        if (rawQuery.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, MutableList<String>>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = urlDecode(if (eq >= 0) pair.substring(0, eq) else pair)
            val v = if (eq >= 0) urlDecode(pair.substring(eq + 1)) else ""
            map.getOrPut(k) { mutableListOf() }.add(v)
        }
        return map
    }

    private fun urlDecode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    /** RFC 3986 percent-decoder for URL path segments (preserves literal `+`). */
    private fun decodePathSegment(s: String): String {
        val baos = ByteArrayOutputStream(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) {
                    baos.write(v)
                    i += 3
                    continue
                }
            }
            baos.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return baos.toString("UTF-8")
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            baos.write(buf, 0, n)
        }
        return baos.toByteArray()
    }

    private fun encodeUriComponent(s: String): String =
        URLEncoder.encode(s, "UTF-8")
            .replace("+", "%20")
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")

    // ---------------------------------------------------------------------------------------------
    // Routing
    // ---------------------------------------------------------------------------------------------

    private fun corsHeaders(req: HttpRequest): LinkedHashMap<String, String> {
        val h = LinkedHashMap<String, String>()
        if (req.headers.containsKey("origin")) {
            h["Access-Control-Allow-Origin"] = "*"
        }
        return h
    }

    private fun routeRequest(req: HttpRequest, out: OutputStream) {
        // 1. CORS preflight (matches sendCORSHeaders in server.js)
        if (req.method == "OPTIONS" && req.headers.containsKey("origin")) {
            val h = LinkedHashMap<String, String>()
            h["Access-Control-Allow-Origin"] = "*"
            h["Access-Control-Allow-Methods"] = "POST, GET, OPTIONS"
            h["Access-Control-Allow-Headers"] = req.headers["access-control-request-headers"] ?: "Range"
            h["Access-Control-Max-Age"] = "1728000"
            writeResponse(out, 200, "OK", h, ByteArray(0))
            return
        }

        val path = req.path

        // 2. /favicon.ico -> 404
        if (path == "/favicon.ico") {
            val h = corsHeaders(req).apply { put("Content-Type", "application/json") }
            writeResponse(out, 404, "Not Found", h, ByteArray(0))
            return
        }

        // 3. /settings (GET / POST)
        if (path == "/settings") {
            if (req.method == "POST") handlePostSettings(req, out) else handleGetSettings(req, out)
            return
        }

        // 4. /network-info
        if (path == "/network-info") {
            handleNetworkInfo(req, out)
            return
        }

        // 5. /stats.json
        if (path == "/stats.json") {
            handleAllStats(req, out)
            return
        }

        // 6. /removeAll
        if (path == "/removeAll") {
            removeAllEngines()
            writeJson(out, 200, corsHeaders(req), "{}")
            return
        }

        // 7. /create (ALL)
        if (path == "/create") {
            handleCreateFromTorrent(req, out)
            return
        }

        // 8. /subtitles.vtt and /subtitles.srt
        if (path == "/subtitles.vtt" || path == "/subtitles.srt") {
            handleSubtitles(req, out, toVtt = path == "/subtitles.vtt")
            return
        }

        // 9. /proxy/:opts/:pathname*
        if (path.startsWith("/proxy/")) {
            handleProxy(req, out)
            return
        }

        // 10. /:infoHash/... routes
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size >= 2) {
            val first = segments[0]
            val second = segments[1]

            if (segments.size == 2 && second == "stats.json") {
                val stats = engines[first.lowercase()]?.statsJson()
                writeJson(out, 200, corsHeaders(req), stats?.toString() ?: "null")
                return
            }

            if (segments.size == 3 && segments[2] == "stats.json") {
                val idx = second.toIntOrNull()
                val eng = engines[first.lowercase()]
                val stats = if (eng != null && idx != null) eng.statsJson(fileIdx = idx) else null
                writeJson(out, 200, corsHeaders(req), stats?.toString() ?: "null")
                return
            }

            if (segments.size == 2 && second == "create") {
                handleCreateEngine(req, out, first)
                return
            }

            if (segments.size == 2 && second == "remove") {
                removeEngine(first)
                writeJson(out, 200, corsHeaders(req), "{}")
                return
            }

            // GET / HEAD /:infoHash/:idx and /:infoHash/:idx/*
            if (req.method == "GET" || req.method == "HEAD") {
                handleTorrentStream(req, out, segments)
                return
            }
        }

        writeResponse(out, 404, "Not Found", corsHeaders(req), "Not Found".toByteArray())
    }

    // ---------------------------------------------------------------------------------------------
    // Endpoint Implementations
    // ---------------------------------------------------------------------------------------------

    private fun handleGetSettings(req: HttpRequest, out: OutputStream) {
        val body = buildJsonObject {
            putJsonArray("options") {
                addJsonObject {
                    put("id", "cacheSize")
                    put("label", "CACHE_SIZE")
                    put("type", "select")
                    putJsonArray("selections") {
                        addJsonObject { put("name", "no caching"); put("val", 0) }
                        addJsonObject { put("name", "2GiB"); put("val", 2_147_483_648L) }
                        addJsonObject { put("name", "5GiB"); put("val", 5_368_709_120L) }
                        addJsonObject { put("name", "10GiB"); put("val", 10_737_418_240L) }
                    }
                }
            }
            putJsonObject("values") {
                synchronized(settingsLock) {
                    for ((k, v) in settingsValues) put(k, v)
                }
            }
            put("baseUrl", advertisedBaseUrl())
        }.toString()
        writeJson(out, 200, corsHeaders(req), body)
    }

    private fun advertisedBaseUrl(): String =
        "http://${firstNonLoopbackIpv4() ?: host}:$port"

    private fun firstNonLoopbackIpv4(): String? = nonLoopbackIpv4Addresses().firstOrNull()

    private fun nonLoopbackIpv4Addresses(): List<String> {
        val ips = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        a.hostAddress?.let { ips.add(it) }
                    }
                }
            }
        }
        return ips
    }

    private fun handlePostSettings(req: HttpRequest, out: OutputStream) {
        val parsed = parseRequestBodyJson(req)
        if (parsed != null) {
            synchronized(settingsLock) {
                for ((k, v) in parsed) {
                    settingsValues[k] = v
                }
            }
        }
        writeJson(out, 200, corsHeaders(req), """{"success":true}""")
    }

    private fun handleNetworkInfo(req: HttpRequest, out: OutputStream) {
        val ips = nonLoopbackIpv4Addresses()
        val body = buildJsonObject {
            putJsonArray("availableInterfaces") {
                for (ip in ips) add(ip)
            }
        }.toString()
        writeJson(out, 200, corsHeaders(req), body)
    }

    private fun handleAllStats(req: HttpRequest, out: OutputStream) {
        val includeSys = req.rawQuery.contains("sys=1")
        val body = buildJsonObject {
            if (includeSys) {
                putJsonObject("sys") {
                    putJsonArray("loadavg") { add(0); add(0); add(0) }
                    putJsonArray("cpus") {
                        repeat(Runtime.getRuntime().availableProcessors()) {
                            addJsonObject { put("model", "jvm"); put("speed", 0) }
                        }
                    }
                }
            }
            for ((ih, eng) in engines) {
                put(ih, eng.statsJson())
            }
        }.toString()
        writeJson(out, 200, corsHeaders(req), body)
    }

    private fun handleCreateFromTorrent(req: HttpRequest, out: OutputStream) {
        val bodyJson = parseRequestBodyJson(req)
        val blobHex = bodyJson?.get("blob")?.let { (it as? JsonPrimitive)?.content }
        val from = bodyJson?.get("from")?.let { (it as? JsonPrimitive)?.content }

        val torrentBytes: ByteArray? = try {
            when {
                blobHex != null -> TorrentMetainfo.decodeHex(blobHex)
                from != null && (from.startsWith("http://") || from.startsWith("https://")) -> {
                    httpClient.newCall(Request.Builder().url(from).get().build()).execute().use { resp ->
                        if (!resp.isSuccessful) null
                        else resp.body?.byteStream()?.let { readBoundedBytes(it, MAX_BODY_BYTES) }
                    }
                }
                from != null && allowLocalFileCreate -> {
                    val f = File(from)
                    if (f.isFile && f.length() <= MAX_BODY_BYTES.toLong()) f.readBytes() else null
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }

        if (torrentBytes == null) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }
        val meta = runCatching { TorrentMetainfo.fromTorrentBytes(torrentBytes) }.getOrNull()
        if (meta == null) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }
        val eng = getOrCreateEngine(
            infoHashLower = meta.infoHashHex.lowercase(),
            initialMetainfo = meta,
            sources = meta.trackers.map { "tracker:$it" },
        )
        writeJson(out, 200, corsHeaders(req), eng.statsJson().toString())
    }

    private fun handleCreateEngine(req: HttpRequest, out: OutputStream, rawInfoHash: String) {
        val ih = rawInfoHash.lowercase()
        if (!EngineHelpers.INFO_HASH_REGEX.matches(ih)) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }
        val bodyJson = parseRequestBodyJson(req)
        val sources = mutableListOf<String>()
        bodyJson?.get("peerSearch")?.let { ps ->
            runCatching {
                ps.jsonObject["sources"]?.jsonArray?.forEach { el ->
                    el.jsonPrimitive.content.takeIf { it.isNotBlank() }?.let { sources.add(it) }
                }
            }
        }
        val eng = getOrCreateEngine(ih, initialMetainfo = null, sources = sources)

        // Wait for metadata (matching server.js createEngine waiting for engine.ready)
        val meta = runCatching { eng.awaitMetadata(timeoutMs = 35_000L) }.getOrNull()
        if (meta == null) {
            writeJson(out, 200, corsHeaders(req), eng.statsJson().toString())
            return
        }

        var guessedIdx: Int? = null
        val fileMustInclude = bodyJson?.get("fileMustInclude")?.let { el ->
            runCatching { el.jsonArray.map { it.jsonPrimitive.content } }.getOrNull()
        }.orEmpty()
        if (fileMustInclude.isNotEmpty()) {
            guessedIdx = EngineHelpers.matchFileMustInclude(meta.files, fileMustInclude)
        }
        val guessArg = bodyJson?.get("guessFileIdx")
        if (guessArg != null && guessArg !is JsonNull && guessedIdx == null) {
            val (season, episode) = if (guessArg is JsonObject) {
                val metaObj = guessArg["meta"] as? JsonObject ?: guessArg
                (metaObj["season"] as? JsonPrimitive)?.intOrNull to (metaObj["episode"] as? JsonPrimitive)?.intOrNull
            } else {
                null to null
            }
            val g = EngineHelpers.guessFileIdx(meta.files, season, episode)
            if (g >= 0) guessedIdx = g
        }

        writeJson(out, 200, corsHeaders(req), eng.statsJson(guessedFileIdx = guessedIdx).toString())
    }

    private fun handleTorrentStream(req: HttpRequest, out: OutputStream, segments: List<String>) {
        val dlna = corsHeaders(req).apply {
            put("transferMode.dlna.org", "Streaming")
            put("contentFeatures.dlna.org", "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=017000 00000000000000000000000000")
        }

        val ih = segments[0].lowercase()
        if (!EngineHelpers.INFO_HASH_REGEX.matches(ih)) {
            writeResponse(out, 500, "Internal Server Error", dlna, ByteArray(0))
            return
        }

        val trackers = req.queryAll("tr").filter { it.isNotBlank() }
        val fileMustInclude = req.queryAll("f").filter { it.isNotBlank() }

        val eng = getOrCreateEngine(ih, initialMetainfo = null, sources = trackers)
        eng.setPaused(false)
        val meta = runCatching { eng.awaitMetadata(timeoutMs = 35_000L) }.getOrNull()
        if (meta == null) {
            writeResponse(out, 500, "Internal Server Error", dlna, ByteArray(0))
            return
        }

        val rawIdxPart = segments[1]
        var fileIndex: Int? = rawIdxPart.toIntOrNull()

        if (fileMustInclude.isNotEmpty()) {
            EngineHelpers.matchFileMustInclude(meta.files, fileMustInclude)?.let { fileIndex = it }
        }

        if (fileIndex == null) {
            val decodedName = decodePathSegment(rawIdxPart)
            val matched = meta.files.indexOfFirst { it.name == decodedName }
            if (matched < 0) {
                writeResponse(out, 500, "Internal Server Error", dlna, ByteArray(0))
                return
            }
            fileIndex = matched
        } else if (fileIndex == -1) {
            val guessed = EngineHelpers.guessFileIdx(meta.files)
            if (guessed < 0) {
                writeResponse(out, 500, "Internal Server Error", dlna, ByteArray(0))
                return
            }
            fileIndex = guessed
        }

        if (fileIndex !in meta.files.indices) {
            writeResponse(out, 500, "Internal Server Error", dlna, ByteArray(0))
            return
        }

        val file = meta.files[fileIndex]

        // ?external=1 -> 307 redirect to /<infoHash>/<encodedFileName>[?download=1]
        if (!req.queryFirst("external").isNullOrEmpty()) {
            val loc = "/" + ih + "/" + encodeUriComponent(file.name) +
                if (!req.queryFirst("download").isNullOrEmpty()) "?download=1" else ""
            dlna["Location"] = loc
            writeResponse(out, 307, "Temporary Redirect", dlna, ByteArray(0))
            return
        }

        dlna["Accept-Ranges"] = "bytes"
        dlna["Content-Type"] = EngineHelpers.mimeTypeFor(file.name)
        dlna["Cache-Control"] = "max-age=0, no-cache"
        if (!req.queryFirst("download").isNullOrEmpty()) {
            val safeName = file.name.replace("\r", "").replace("\n", "").replace("\"", "'")
            dlna["Content-Disposition"] = "attachment; filename=\"$safeName\";"
        }
        req.queryFirst("subtitles")?.takeIf { it.isNotEmpty() }?.let {
            dlna["CaptionInfo.sec"] = it
        }

        val rangeRes = EngineHelpers.parseByteRange(req.headers["range"], file.length)
        if (rangeRes is ByteRangeResult.Unsatisfiable) {
            dlna["Content-Range"] = "bytes */${file.length}"
            dlna["Content-Length"] = "0"
            writeResponse(out, 416, "Range Not Satisfiable", dlna, ByteArray(0))
            return
        }
        val (statusCode, statusText, startByte, endByte) = when (rangeRes) {
            is ByteRangeResult.Satisfiable -> {
                dlna["Content-Range"] = "bytes ${rangeRes.start}-${rangeRes.end}/${file.length}"
                dlna["Content-Length"] = rangeRes.length.toString()
                Quad(206, "Partial Content", rangeRes.start, rangeRes.end)
            }
            else -> {
                dlna["Content-Length"] = file.length.toString()
                Quad(200, "OK", 0L, (file.length - 1L).coerceAtLeast(0L))
            }
        }

        writeHeadersOnly(out, statusCode, statusText, dlna)
        out.flush()
        if (req.method == "HEAD" || file.length <= 0L) return

        eng.openStream(file, startByte, endByte).use { stream ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }

    private fun handleSubtitles(req: HttpRequest, out: OutputStream, toVtt: Boolean) {
        val fromUrl = req.queryFirst("from")
        if (fromUrl.isNullOrBlank()) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }
        val offsetMs = req.queryFirst("offset")?.toLongOrNull()
        val raw = runCatching {
            httpClient.newCall(Request.Builder().url(fromUrl).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) null
                else resp.body?.byteStream()?.let { readBoundedBytes(it, MAX_SUBTITLE_BYTES)?.toString(Charsets.UTF_8) }
            }
        }.getOrNull()

        if (raw.isNullOrEmpty()) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }
        val converted = SubtitlesConverter.convert(raw, toVtt = toVtt, offsetMs = offsetMs)
        if (converted == null) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }
        val h = corsHeaders(req).apply {
            put("Content-Type", if (toVtt) "text/vtt; charset=utf-8" else "text/plain; charset=utf-8")
        }
        writeResponse(out, 200, "OK", h, converted.toByteArray(Charsets.UTF_8))
    }

    private fun handleProxy(req: HttpRequest, out: OutputStream) {
        // Path format: /proxy/<opts> or /proxy/<opts>/<pathname...>
        val afterProxy = req.path.removePrefix("/proxy/")
        val slash = afterProxy.indexOf('/')
        val rawOptsSegment = if (slash >= 0) afterProxy.substring(0, slash) else afterProxy
        val restPathname = if (slash >= 0) afterProxy.substring(slash) else ""

        // Decode one level only when the whole opts segment was percent-encoded (preserving %26 inside values)
        val optsStr = if ('=' !in rawOptsSegment && rawOptsSegment.contains("%3D", ignoreCase = true)) {
            decodePathSegment(rawOptsSegment)
        } else {
            rawOptsSegment
        }
        val optsParams = parseQueryString(optsStr)
        val destBase = optsParams["d"]?.firstOrNull()
        if (destBase.isNullOrBlank()) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }

        val destUri = runCatching {
            val base = URI(destBase)
            val authority = base.rawAuthority ?: return@runCatching null
            val finalPath = if (restPathname.isNotEmpty()) restPathname else base.rawPath.orEmpty().ifEmpty { "/" }
            val finalQuery = req.rawQuery.ifEmpty { base.rawQuery.orEmpty() }
            val rawUrl = buildString {
                append(base.scheme).append("://").append(authority).append(finalPath)
                if (finalQuery.isNotEmpty()) append('?').append(finalQuery)
            }
            URI(rawUrl)
        }.getOrNull()

        if (destUri == null) {
            writeResponse(out, 500, "Internal Server Error", corsHeaders(req), ByteArray(0))
            return
        }

        val reqBuilder = Request.Builder().url(destUri.toString())
        val outHeaders = LinkedHashMap<String, String>()
        for (allowed in PROXY_REQ_HEADERS) {
            req.headers[allowed]?.let { outHeaders[allowed] = it }
        }
        for (hSpec in optsParams["h"].orEmpty()) {
            val colon = hSpec.indexOf(':')
            if (colon > 0) {
                val name = hSpec.substring(0, colon).trim()
                val value = hSpec.substring(colon + 1).trim()
                outHeaders.keys.removeAll { it.equals(name, ignoreCase = true) }
                outHeaders[name] = value
            }
        }
        for ((k, v) in outHeaders) {
            if (!k.equals("connection", ignoreCase = true) && !k.equals("transfer-encoding", ignoreCase = true)) {
                reqBuilder.header(k, v)
            }
        }

        val method = req.method
        val reqBody = if (method in setOf("POST", "PUT", "PATCH")) {
            req.body.toRequestBody(req.headers["content-type"]?.toMediaTypeOrNull())
        } else null
        reqBuilder.method(method, reqBody)

        try {
            proxyHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val resHeaders = corsHeaders(req)
                for (allowed in PROXY_RES_HEADERS) {
                    val v = resp.header(allowed)
                    if (v != null && allowed != "connection" && allowed != "transfer-encoding") {
                        resHeaders[allowed] = v
                    }
                }
                for (rSpec in optsParams["r"].orEmpty()) {
                    val colon = rSpec.indexOf(':')
                    if (colon > 0) {
                        val name = rSpec.substring(0, colon).trim()
                        val value = rSpec.substring(colon + 1).trim()
                        resHeaders.keys.removeAll { it.equals(name, ignoreCase = true) }
                        resHeaders[name] = value
                    }
                }

                val contentType = resHeaders.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value.orEmpty()
                val lowerPath = destUri.path.orEmpty().lowercase()
                val isPlaylist = lowerPath.endsWith(".m3u8") || lowerPath.endsWith(".m3u") ||
                    contentType.lowercase().contains("mpegurl")

                val reason = resp.message.ifBlank { reasonPhrase(resp.code) }
                if (isPlaylist) {
                    resHeaders.keys.removeAll { it.equals("content-length", ignoreCase = true) }
                    resHeaders["accept-ranges"] = "none"
                    if (method == "HEAD") {
                        writeHeadersOnly(out, resp.code, reason, resHeaders)
                        out.flush()
                    } else {
                        val rawPlaylist = resp.body?.byteStream()
                            ?.let { readBoundedBytes(it, MAX_SUBTITLE_BYTES)?.toString(Charsets.UTF_8) }
                            .orEmpty()
                        val virtualRoot = "/proxy/$rawOptsSegment"
                        val rewritten = rewritePlaylist(rawPlaylist, virtualRoot, destUri)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)
                        writeResponse(out, resp.code, reason, resHeaders, bytes)
                    }
                } else if (method == "HEAD") {
                    writeHeadersOnly(out, resp.code, reason, resHeaders)
                    out.flush()
                } else {
                    writeHeadersOnly(out, resp.code, reason, resHeaders)
                    out.flush()
                    resp.body?.byteStream()?.use { upstream ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = upstream.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        out.flush()
                    }
                }
            }
        } catch (_: Throwable) {
            writeResponse(out, 502, "Bad Gateway", corsHeaders(req), ByteArray(0))
        }
    }

    private fun rewritePlaylist(content: String, virtualRoot: String, dest: URI): String {
        val destOrigin = buildString {
            append(dest.scheme).append("://").append(dest.host)
            if (dest.port > 0) append(':').append(dest.port)
        }
        val uriAttr = Regex("""URI="([^"]+)"""")

        fun rewriteUrl(url: String): String {
            return when {
                url.startsWith("http://") || url.startsWith("https://") -> {
                    val u = runCatching { URI(url) }.getOrNull() ?: return url
                    val origin = buildString {
                        append(u.scheme).append("://").append(u.host)
                        if (u.port > 0) append(':').append(u.port)
                    }
                    if (origin != destOrigin) url
                    else virtualRoot.trimEnd('/') + "/" + u.rawPath.trimStart('/') +
                        (u.rawQuery?.let { "?$it" }.orEmpty())
                }
                url.startsWith("/") -> virtualRoot.trimEnd('/') + url
                else -> url
            }
        }

        val eol = if ("\r\n" in content) "\r\n" else "\n"
        return content.split(Regex("\r?\n")).joinToString(eol) { line ->
            when {
                line.isEmpty() -> line
                !line.startsWith("#") -> rewriteUrl(line)
                else -> uriAttr.replace(line) { m -> """URI="${rewriteUrl(m.groupValues[1])}"""" }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers & Response Writing
    // ---------------------------------------------------------------------------------------------

    private fun parseRequestBodyJson(req: HttpRequest): JsonObject? {
        if (req.body.isEmpty()) return null
        val ct = req.headers["content-type"].orEmpty().lowercase()
        val text = req.body.toString(Charsets.UTF_8).trim()
        if (text.isEmpty()) return null
        if (ct.contains("application/x-www-form-urlencoded")) {
            val map = parseQueryString(text)
            return buildJsonObject {
                for ((k, vals) in map) {
                    if (vals.size == 1) put(k, vals[0])
                    else putJsonArray(k) { vals.forEach { add(it) } }
                }
            }
        }
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    private fun writeJson(out: OutputStream, status: Int, headers: LinkedHashMap<String, String>, jsonBody: String) {
        headers["Content-Type"] = "application/json"
        writeResponse(out, status, reasonPhrase(status), headers, jsonBody.toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        headers: LinkedHashMap<String, String>,
        body: ByteArray,
    ) {
        if (headers.keys.none { it.equals("content-length", ignoreCase = true) }) {
            headers["Content-Length"] = body.size.toString()
        }
        writeHeadersOnly(out, status, reason, headers)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun writeHeadersOnly(
        out: OutputStream,
        status: Int,
        reason: String,
        headers: LinkedHashMap<String, String>,
    ) {
        val cleanReason = reason.replace("\r", "").replace("\n", "")
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(cleanReason).append("\r\n")
        for ((k, v) in headers) {
            val ck = k.replace("\r", "").replace("\n", "")
            val cv = v.replace("\r", "").replace("\n", "")
            sb.append(ck).append(": ").append(cv).append("\r\n")
        }
        sb.append("Connection: close\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        206 -> "Partial Content"
        307 -> "Temporary Redirect"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        else -> "OK"
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        boundPort = -1
        removeAllEngines()
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool?.shutdownNow()
        pool = null
    }

    companion object {
        private const val MAX_BODY_BYTES = 16 * 1024 * 1024
        private const val MAX_SUBTITLE_BYTES = 4 * 1024 * 1024
        private const val MAX_HEADER_LINE_BYTES = 16 * 1024
        private const val MAX_HEADER_COUNT = 100

        private val PROXY_REQ_HEADERS = listOf(
            "accept",
            "accept-language",
            "connection",
            "transfer-encoding",
            "range",
            "if-range",
            "user-agent",
        )
        private val PROXY_RES_HEADERS = listOf(
            "accept-ranges",
            "content-type",
            "content-length",
            "content-range",
            "connection",
            "transfer-encoding",
            "last-modified",
            "etag",
            "server",
            "date",
        )

        val DEFAULT_TRACKERS = listOf(
            "tracker:udp://tracker.opentrackr.org:1337/announce",
            "tracker:udp://open.stealth.si:80/announce",
            "tracker:udp://tracker.torrent.eu.org:451/announce",
            "tracker:udp://exodus.desync.com:6969/announce",
            "tracker:udp://open.demonii.com:1337/announce",
            "tracker:udp://tracker.openbittorrent.com:6969/announce",
            "tracker:udp://tracker.dler.org:6969/announce",
            "tracker:udp://tracker.moeking.me:6969/announce",
        )
    }
}
