package io.github.stremioauto

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stremioauto.data.stremioJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.URLDecoder
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process MockWebServer implementing the Stremio API, addons A/B/C/D,
 * media fixtures (with Range & proxy header support), streaming server, and PNG posters.
 *
 * All socket lifecycle operations (start/shutdown) run off the main thread so tests can
 * safely construct and tear down [FakeStremio] from any thread without triggering
 * NetworkOnMainThreadException.
 */
class FakeStremio : Closeable {

    data class LoggedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private val server = MockWebServer()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val assetCache = ConcurrentHashMap<String, ByteArray>()
    private val imageCache = ConcurrentHashMap<String, ByteArray>()

    val requests: CopyOnWriteArrayList<LoggedRequest> = CopyOnWriteArrayList()

    @Volatile
    var extraMovieStreams: List<JsonObject> = emptyList()

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var baseUrl: String = ""
        private set

    val apiBase: String get() = baseUrl
    val serverUrl: String get() = "$baseUrl/server"
    val addonAUrl: String get() = "$baseUrl/a/manifest.json"
    val addonBUrl: String get() = "$baseUrl/b/manifest.json"
    val addonCUrl: String get() = "$baseUrl/c/manifest.json"
    val addonDUrl: String get() = "$baseUrl/d/manifest.json"

    fun url(path: String): String =
        baseUrl + if (path.startsWith("/")) path else "/$path"

    fun clearRequests() {
        requests.clear()
    }

    init {
        start()
    }

    fun start(): FakeStremio {
        if (started.compareAndSet(false, true)) {
            server.dispatcher = createDispatcher()
            runOffMainThread {
                server.start(InetAddress.getByName("127.0.0.1"), 0)
                port = server.port
                baseUrl = "http://127.0.0.1:$port"
            }
        }
        return this
    }

    fun shutdown() = close()

    override fun close() {
        if (closed.compareAndSet(false, true) && started.get()) {
            runOffMainThread {
                runCatching { server.shutdown() }
            }
        }
    }

    private fun createDispatcher(): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val method = request.method.orEmpty().uppercase()
            val rawPath = request.path.orEmpty()
            val bodyText = request.body.readUtf8()
            val headerMap = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
            for (i in 0 until request.headers.size) {
                headerMap[request.headers.name(i)] = request.headers.value(i)
            }
            requests.add(LoggedRequest(method = method, path = rawPath, headers = headerMap, body = bodyText))

            val path = rawPath.substringBefore('?')
            return try {
                route(method, path, request, bodyText)
            } catch (t: Throwable) {
                jsonResponse(500, buildJsonObject {
                    putJsonObject("error") {
                        put("message", t.message ?: t.javaClass.simpleName)
                        put("code", 500)
                    }
                })
            }
        }
    }

    private fun route(
        method: String,
        path: String,
        request: RecordedRequest,
        bodyText: String,
    ): MockResponse {
        // Stremio API routes
        when (path) {
            "/api/login" -> return handleLogin(bodyText)
            "/api/logout" -> return jsonResponse(200, buildJsonObject {
                putJsonObject("result") { put("success", true) }
            })
            "/api/addonCollectionGet" -> return handleAddonCollectionGet(bodyText)
            "/api/datastoreGet" -> return handleDatastoreGet()
            "/api/datastorePut" -> return jsonResponse(200, buildJsonObject {
                putJsonObject("result") { put("success", true) }
            })
            "/a/manifest.json" -> return jsonResponse(200, manifestA())
            "/b/manifest.json" -> return jsonResponse(200, manifestB())
            "/c/manifest.json" -> return jsonResponse(200, manifestC())
            "/d/manifest.json" -> return jsonResponse(200, manifestD())
            "/d-reconfigured/manifest.json" -> return jsonResponse(200, manifestD(version = "1.2.4", description = "Reconfigured custom addon"))
            "/server/settings" -> return jsonResponse(200, buildJsonObject {
                putJsonObject("values") {}
            })
        }

        // Streaming server: GET /server/<hash>/<idx>
        if (path.startsWith("/server/")) {
            val parts = path.removePrefix("/server/").split('/').filter { it.isNotEmpty() }
            if (parts.size >= 2) {
                return serveAssetMedia("sample.mp4", method, request)
            }
        }

        // HLS VOD test routes: /hls/master.m3u8, /hls/{720p,1080p}/index.m3u8, /hls/{720p,1080p}/seg*.aac
        if (path == "/hls/master.m3u8") {
            val body = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
                720p/index.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080
                1080p/index.m3u8
            """.trimIndent() + "\n"
            return MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(body)
        }
        if (path == "/hls/1080p/index.m3u8" || path == "/hls/720p/index.m3u8") {
            val body = """
                #EXTM3U
                #EXT-X-VERSION:3
                #EXT-X-TARGETDURATION:4
                #EXT-X-MEDIA-SEQUENCE:0
                #EXTINF:3.13,
                seg0.aac
                #EXTINF:3.13,
                seg1.aac
                #EXTINF:3.13,
                seg2.aac
                #EXT-X-ENDLIST
            """.trimIndent() + "\n"
            return MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                .setBody(body)
        }
        if (path.startsWith("/hls/") && path.endsWith(".aac")) {
            return serveAssetMedia("sample_hls.aac", method, request)
        }

        // Media routes: /media/proxy/<file> and /media/<file>
        if (path.startsWith("/media/proxy/")) {
            val file = decodeSegment(path.removePrefix("/media/proxy/"))
            if (request.getHeader("X-Test") != "1") {
                return MockResponse()
                    .setResponseCode(403)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("Forbidden: missing X-Test: 1 header")
            }
            return serveAssetMedia(file, method, request)
        }
        if (path.startsWith("/media/")) {
            val file = decodeSegment(path.removePrefix("/media/"))
            return serveAssetMedia(file, method, request)
        }

        // Generated PNG posters: /img/<n>.png
        if (path.startsWith("/img/") && path.endsWith(".png")) {
            val label = path.removePrefix("/img/").removeSuffix(".png")
            return serveImage(label, method)
        }

        // Addon resource routes: /{addon}/{resource}/{type}/{id}[/{extras}].json
        val segments = path.trimStart('/').split('/')
        if (segments.size >= 4) {
            val addon = segments[0]
            val resource = segments[1]
            val type = decodeSegment(segments[2])
            when (resource) {
                "catalog" -> return handleCatalog(addon, type, segments.drop(3))
                "meta" -> {
                    val id = decodeSegment(segments[3].removeSuffix(".json"))
                    return handleMeta(addon, type, id)
                }
                "stream" -> {
                    val videoId = decodeSegment(segments[3].removeSuffix(".json"))
                    return handleStream(addon, type, videoId)
                }
                "subtitles" -> {
                    val videoId = decodeSegment(segments[3].removeSuffix(".json"))
                    return handleSubtitles(addon, type, videoId)
                }
            }
        }

        return MockResponse().setResponseCode(404).setBody("Not found: $path")
    }

    // ---- Stremio API ----

    private fun handleLogin(bodyText: String): MockResponse {
        val obj = runCatching { stremioJson.parseToJsonElement(bodyText).jsonObject }.getOrNull()
        val email = obj?.get("email")?.jsonPrimitive?.contentOrNull
        val password = obj?.get("password")?.jsonPrimitive?.contentOrNull
        return if (email == TEST_EMAIL && password == TEST_PASSWORD) {
            jsonResponse(200, buildJsonObject {
                putJsonObject("result") {
                    put("authKey", AUTH_KEY)
                    putJsonObject("user") {
                        put("email", TEST_EMAIL)
                    }
                }
            })
        } else {
            jsonResponse(401, buildJsonObject {
                putJsonObject("error") {
                    put("message", "Wrong password")
                    put("code", 2)
                }
            })
        }
    }

    private fun handleAddonCollectionGet(bodyText: String): MockResponse {
        val signedIn = bodyText.contains(AUTH_KEY)
        return jsonResponse(200, buildJsonObject {
            putJsonObject("result") {
                putJsonArray("addons") {
                    addJsonObject {
                        put("transportUrl", addonAUrl)
                        put("manifest", manifestA())
                    }
                    addJsonObject {
                        put("transportUrl", addonBUrl)
                        put("manifest", manifestB())
                    }
                    if (signedIn) {
                        addJsonObject {
                            put("transportUrl", addonCUrl)
                            put("manifest", manifestC())
                        }
                    }
                }
            }
        })
    }

    private fun handleDatastoreGet(): MockResponse = jsonResponse(200, buildJsonObject {
        putJsonArray("result") {
            addJsonObject {
                put("_id", SERIES_ID)
                put("name", "Fake Series")
                put("type", "series")
                put("poster", "$baseUrl/img/200.png")
                put("removed", false)
                putJsonObject("state") {
                    put("timeOffset", 15_000L)
                    put("duration", 60_000L)
                    put("video_id", "$SERIES_ID:1:1")
                    put("lastWatched", "2026-06-01T00:00:00Z")
                }
            }
        }
    })

    // ---- Manifests ----

    private fun manifestA(): JsonObject = buildJsonObject {
        put("id", "fake.addon.a")
        put("name", "Addon A")
        put("version", "1.0.0")
        put("description", "Fake test catalog, meta, and stream addon")
        putJsonArray("types") {
            add("movie")
            add("series")
        }
        putJsonArray("resources") {
            add("catalog")
            add("meta")
            add("stream")
        }
        putJsonArray("catalogs") {
            addJsonObject {
                put("type", "movie")
                put("id", "top")
                put("name", "Popular Movies")
                putJsonArray("extra") {
                    addJsonObject {
                        put("name", "search")
                        put("isRequired", false)
                    }
                    addJsonObject {
                        put("name", "skip")
                        put("isRequired", false)
                    }
                    addJsonObject {
                        put("name", "genre")
                        put("isRequired", false)
                        putJsonArray("options") {
                            add("Action")
                            add("Sci-Fi")
                            add("Drama")
                        }
                    }
                }
            }
            addJsonObject {
                put("type", "series")
                put("id", "top")
                put("name", "Popular Series")
                putJsonArray("extra") {
                    addJsonObject {
                        put("name", "search")
                        put("isRequired", false)
                    }
                    addJsonObject {
                        put("name", "skip")
                        put("isRequired", false)
                    }
                }
            }
            addJsonObject {
                put("type", "movie")
                put("id", "year")
                put("name", "New")
                putJsonArray("extraRequired") { add("genre") }
                putJsonArray("extra") {
                    addJsonObject {
                        put("name", "genre")
                        put("isRequired", true)
                        putJsonArray("options") {
                            add("2026")
                            add("2025")
                            add("2024")
                        }
                    }
                    addJsonObject {
                        put("name", "skip")
                        put("isRequired", false)
                    }
                }
            }
            addJsonObject {
                put("type", "series")
                put("id", "year")
                put("name", "New")
                putJsonArray("extraRequired") { add("genre") }
                putJsonArray("extra") {
                    addJsonObject {
                        put("name", "genre")
                        put("isRequired", true)
                        putJsonArray("options") {
                            add("2026")
                            add("2025")
                            add("2024")
                        }
                    }
                    addJsonObject {
                        put("name", "skip")
                        put("isRequired", false)
                    }
                }
            }
        }
    }

    private fun manifestB(): JsonObject = buildJsonObject {
        put("id", "fake.addon.b")
        put("name", "Addon B")
        put("version", "1.0.0")
        put("description", "Fake test mirror stream and subtitles addon")
        putJsonArray("types") {
            add("movie")
            add("series")
        }
        putJsonArray("resources") {
            add("stream")
            add("subtitles")
        }
        putJsonArray("catalogs") {}
    }

    private fun manifestC(): JsonObject = buildJsonObject {
        put("id", "fake.addon.c")
        put("name", "Addon C")
        put("version", "1.0.0")
        put("description", "Fake account-only catalog addon")
        putJsonArray("types") {
            add("movie")
        }
        putJsonArray("resources") {
            add("catalog")
        }
        putJsonArray("catalogs") {
            addJsonObject {
                put("type", "movie")
                put("id", "vip")
                put("name", "Account Picks")
            }
        }
    }

    private fun manifestD(
        version: String = "1.2.3",
        description: String = "Fake custom user-added addon",
    ): JsonObject = buildJsonObject {
        put("id", "fake.addon.d")
        put("name", "Addon D")
        put("version", version)
        put("description", description)
        putJsonArray("types") {
            add("movie")
        }
        putJsonArray("resources") {
            add("catalog")
        }
        putJsonObject("behaviorHints") {
            put("configurable", true)
            put("configurationRequired", false)
        }
        putJsonArray("catalogs") {
            addJsonObject {
                put("type", "movie")
                put("id", "custom")
                put("name", "Custom Addon")
            }
        }
    }

    // ---- Catalogs ----

    private fun handleCatalog(addon: String, type: String, rest: List<String>): MockResponse {
        val catalogId = decodeSegment(rest[0].removeSuffix(".json"))
        val extras = if (rest.size >= 2) {
            parseExtras(rest.drop(1).joinToString("/").removeSuffix(".json"))
        } else {
            emptyMap()
        }
        val search = extras["search"]?.trim()?.takeIf { it.isNotEmpty() }
        val genre = extras["genre"]?.trim()?.takeIf { it.isNotEmpty() }
        val skip = extras["skip"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0

        val allItems: List<JsonObject> = when {
            addon == "a" && type == "movie" && catalogId == "top" -> (1..30).map { n ->
                val id = "tt10000" + n.toString().padStart(2, '0')
                val genres = buildList {
                    add(if (n % 2 == 1) "Action" else "Sci-Fi")
                    if (n <= 5) add("Drama")
                }
                val rating = when (n % 4) {
                    1 -> "8.5"
                    2 -> "6.4"
                    3 -> "7.8"
                    else -> "8.2"
                }
                metaPreviewJson(
                    id = id,
                    type = "movie",
                    name = "Fake Movie $n",
                    poster = "$baseUrl/img/$n.png",
                    releaseInfo = "2026",
                    imdbRating = rating,
                    genres = genres,
                )
            }
            addon == "a" && type == "series" && catalogId == "top" -> (1..5).map { n ->
                val id = "tt20000" + n.toString().padStart(2, '0')
                val name = if (n == 1) "Fake Series" else "Fake Series $n"
                metaPreviewJson(
                    id = id,
                    type = "series",
                    name = name,
                    poster = "$baseUrl/img/${199 + n}.png",
                    releaseInfo = "2026",
                    imdbRating = "8.8",
                    genres = listOf("Drama", "Mystery"),
                )
            }
            addon == "a" && type == "movie" && catalogId == "year" -> {
                val yr = genre ?: "2026"
                (1..10).map { n ->
                    val id = "tt5${yr}" + n.toString().padStart(2, '0')
                    val genres = buildList {
                        add(if (n % 2 == 1) "Action" else "Sci-Fi")
                        if (n <= 4) add("Drama")
                    }
                    val rating = when (n % 4) {
                        1 -> "8.4"
                        2 -> "6.8"
                        3 -> "7.6"
                        else -> "8.7"
                    }
                    metaPreviewJson(
                        id = id,
                        type = "movie",
                        name = "$yr Movie $n",
                        poster = "$baseUrl/img/${(yr.toIntOrNull() ?: 2026) % 10 * 10 + n}.png",
                        releaseInfo = yr,
                        imdbRating = rating,
                        genres = genres,
                    )
                }
            }
            addon == "a" && type == "series" && catalogId == "year" -> {
                val yr = genre ?: "2026"
                (1..6).map { n ->
                    val id = "tt6${yr}" + n.toString().padStart(2, '0')
                    val genres = listOf(if (n % 2 == 0) "Sci-Fi" else "Drama")
                    metaPreviewJson(
                        id = id,
                        type = "series",
                        name = "$yr Series $n",
                        poster = "$baseUrl/img/${200 + n}.png",
                        releaseInfo = yr,
                        imdbRating = "8.6",
                        genres = genres,
                    )
                }
            }
            addon == "c" && type == "movie" && catalogId == "vip" -> (1..3).map { n ->
                metaPreviewJson(
                    id = "tt30000" + n.toString().padStart(2, '0'),
                    type = "movie",
                    name = "Account Pick $n",
                    poster = "$baseUrl/img/${300 + n}.png",
                    releaseInfo = "2026",
                    imdbRating = "9.0",
                )
            }
            addon == "d" && type == "movie" && catalogId == "custom" -> (1..3).map { n ->
                metaPreviewJson(
                    id = "tt40000" + n.toString().padStart(2, '0'),
                    type = "movie",
                    name = "Custom Movie $n",
                    poster = "$baseUrl/img/${400 + n}.png",
                    releaseInfo = "2026",
                    imdbRating = "8.2",
                )
            }
            else -> return MockResponse().setResponseCode(404).setBody("Unknown catalog: $addon/$type/$catalogId")
        }

        val genreFiltered = if (genre != null && addon == "a" && type == "movie" && catalogId == "top") {
            allItems.filterIndexed { index, _ ->
                val num = index + 1
                when (genre.lowercase()) {
                    "action" -> num % 2 == 1
                    "sci-fi" -> num % 2 == 0
                    "drama" -> num <= 5
                    else -> true
                }
            }
        } else {
            allItems
        }

        val filtered = if (search != null) {
            genreFiltered.filter { item ->
                item["name"]?.jsonPrimitive?.contentOrNull?.contains(search, ignoreCase = true) == true
            }
        } else {
            genreFiltered
        }

        val page = filtered.drop(skip).take(PAGE_SIZE)
        return jsonResponse(200, buildJsonObject {
            put("metas", JsonArray(page))
        })
    }

    private fun metaPreviewJson(
        id: String,
        type: String,
        name: String,
        poster: String,
        releaseInfo: String,
        imdbRating: String,
        genres: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("id", id)
        put("type", type)
        put("name", name)
        put("poster", poster)
        put("releaseInfo", releaseInfo)
        put("imdbRating", imdbRating)
        if (genres.isNotEmpty()) {
            putJsonArray("genres") {
                genres.forEach { add(it) }
            }
        }
    }

    // ---- Meta ----

    private fun handleMeta(addon: String, type: String, id: String): MockResponse {
        if (addon != "a") return MockResponse().setResponseCode(404)

        if (type == "movie" && (id.startsWith("tt10000") || id.startsWith("tt30000") || id.startsWith("tt40000") || id.startsWith("tt5"))) {
            val num = id.takeLast(2).toIntOrNull() ?: 1
            val yr = if (id.startsWith("tt5") && id.length >= 7) id.substring(3, 7) else "2026"
            val (title, posterNum, rating) = when {
                id.startsWith("tt30000") -> Triple("Account Pick $num", 300 + num, "9.0")
                id.startsWith("tt40000") -> Triple("Custom Movie $num", 400 + num, "8.2")
                id.startsWith("tt5") -> Triple(
                    "$yr Movie $num",
                    (yr.toIntOrNull() ?: 2026) % 10 * 10 + num,
                    when (num % 4) {
                        1 -> "8.4"
                        2 -> "6.8"
                        3 -> "7.6"
                        else -> "8.7"
                    },
                )
                else -> Triple(
                    "Fake Movie $num",
                    num,
                    when (num % 4) {
                        1 -> "8.5"
                        2 -> "6.4"
                        3 -> "7.8"
                        else -> "8.2"
                    },
                )
            }
            return jsonResponse(200, buildJsonObject {
                putJsonObject("meta") {
                    put("id", id)
                    put("type", "movie")
                    put("name", title)
                    put("poster", "$baseUrl/img/$posterNum.png")
                    put("background", "$baseUrl/img/${posterNum + 100}.png")
                    put("description", "Detailed synopsis for $title used in E2E testing.")
                    put("releaseInfo", yr)
                    put("imdbRating", rating)
                    put("runtime", "105 min")
                    putJsonArray("genres") {
                        add("Action")
                        add("Sci-Fi")
                    }
                    putJsonArray("director") {
                        add("Alex Rivera")
                    }
                    putJsonArray("cast") {
                        add("Morgan Vance")
                        add("Elena Park")
                        add("Samir Patel")
                    }
                }
            })
        }

        if (type == "series" && id.startsWith("tt20000")) {
            val num = id.takeLast(2).toIntOrNull() ?: 1
            val title = if (num == 1) "Fake Series" else "Fake Series $num"
            val posterNum = 199 + num
            return jsonResponse(200, buildJsonObject {
                putJsonObject("meta") {
                    put("id", id)
                    put("type", "series")
                    put("name", title)
                    put("poster", "$baseUrl/img/$posterNum.png")
                    put("background", "$baseUrl/img/${posterNum + 50}.png")
                    put("description", "A multi-season test series with two seasons and a special episode.")
                    put("releaseInfo", "2026")
                    put("imdbRating", "8.8")
                    put("runtime", "45 min")
                    putJsonArray("genres") {
                        add("Drama")
                        add("Mystery")
                    }
                    putJsonArray("videos") {
                        // Place Season 0 special first in payload to verify season-0-last sorting.
                        addJsonObject {
                            put("id", "$id:0:1")
                            put("title", "Special Episode")
                            put("season", 0)
                            put("episode", 1)
                            put("released", "2026-01-01T00:00:00Z")
                            put("thumbnail", "$baseUrl/img/210.png")
                            put("overview", "Season 0 bonus special.")
                        }
                        val episodeTitles = mapOf(
                            (1 to 1) to "Pilot",
                            (1 to 2) to "The Second Chapter",
                            (1 to 3) to "Season One Finale",
                            (2 to 1) to "New Beginnings",
                            (2 to 2) to "Plot Twist",
                            (2 to 3) to "Grand Finale",
                        )
                        for (season in 1..2) {
                            for (episode in 1..3) {
                                addJsonObject {
                                    put("id", "$id:$season:$episode")
                                    put("title", episodeTitles[season to episode] ?: "Episode $episode")
                                    put("season", season)
                                    put("episode", episode)
                                    put("released", "2026-0${season + 1}-0${episode}T00:00:00Z")
                                    put("thumbnail", "$baseUrl/img/${210 + season * 10 + episode}.png")
                                    put("overview", "Overview for S${season}E${episode}.")
                                }
                            }
                        }
                    }
                }
            })
        }

        return MockResponse().setResponseCode(404).setBody("Meta not found: $type/$id")
    }

    // ---- Streams ----

    private fun handleStream(addon: String, type: String, videoId: String): MockResponse {
        if (type == "movie" && (videoId.startsWith("tt10000") || videoId.startsWith("tt30000") || videoId.startsWith("tt40000"))) {
            return when (addon) {
                "a" -> jsonResponse(200, buildJsonObject {
                    putJsonArray("streams") {
                        for (extra in extraMovieStreams) add(extra)
                        addJsonObject {
                            put("name", "Direct MP4 1080p")
                            put("title", "1080p MP4 · Direct")
                            put("url", "$baseUrl/media/long_1080p_lowbitrate.mp4")
                        }
                        addJsonObject {
                            put("name", "MKV with SRT")
                            put("title", "MKV · Embedded SRT")
                            put("url", "$baseUrl/media/sample_with_srt.mkv")
                        }
                        addJsonObject {
                            put("name", "AC3 Audio MP4")
                            put("title", "MP4 · AC3 Audio")
                            put("url", "$baseUrl/media/sample_ac3.mp4")
                        }
                        addJsonObject {
                            put("name", "DTS Audio MKV")
                            put("title", "MKV · DTS Audio")
                            put("url", "$baseUrl/media/sample_with_dts.mkv")
                        }
                        addJsonObject {
                            put("name", "Proxy Header Stream")
                            put("title", "MP4 · Requires X-Test header")
                            put("url", "$baseUrl/media/proxy/sample.mp4")
                            putJsonObject("behaviorHints") {
                                put("notWebReady", true)
                                putJsonObject("proxyHeaders") {
                                    putJsonObject("request") {
                                        put("X-Test", "1")
                                    }
                                }
                            }
                        }
                        addJsonObject {
                            put("name", "Torrent Stream")
                            put("title", "P2P · Streaming Server")
                            put("infoHash", TORRENT_HASH)
                            put("fileIdx", 0)
                            putJsonArray("sources") {
                                add("tracker:udp://tracker.test:80")
                            }
                        }
                    }
                })
                "b" -> jsonResponse(200, buildJsonObject {
                    putJsonArray("streams") {
                        addJsonObject {
                            put("name", "Addon B Mirror")
                            put("title", "Mirror MP4")
                            put("url", "$baseUrl/media/sample.mp4")
                        }
                    }
                })
                else -> jsonResponse(200, buildJsonObject { putJsonArray("streams") {} })
            }
        }

        if (type == "series") {
            val match = SERIES_VIDEO_REGEX.matchEntire(videoId)
            if (match != null) {
                val season = match.groupValues[2]
                val episode = match.groupValues[3]
                return when (addon) {
                    "a" -> jsonResponse(200, buildJsonObject {
                        putJsonArray("streams") {
                            addJsonObject {
                                put("name", "Addon A S${season}E${episode} 1080p")
                                put("title", "1080p · S${season}E${episode}")
                                put("url", "$baseUrl/media/sample.mp4")
                                putJsonObject("behaviorHints") {
                                    put("bingeGroup", "fake-1080")
                                }
                            }
                        }
                    })
                    "b" -> jsonResponse(200, buildJsonObject {
                        putJsonArray("streams") {
                            addJsonObject {
                                put("name", "Addon B S${season}E${episode} 720p")
                                put("title", "720p · S${season}E${episode}")
                                put("url", "$baseUrl/media/sample.mp4")
                                putJsonObject("behaviorHints") {
                                    put("bingeGroup", "fake-720")
                                }
                            }
                        }
                    })
                    else -> jsonResponse(200, buildJsonObject { putJsonArray("streams") {} })
                }
            }
        }

        return jsonResponse(200, buildJsonObject { putJsonArray("streams") {} })
    }

    // ---- Subtitles ----

    private fun handleSubtitles(addon: String, @Suppress("UNUSED_PARAMETER") type: String, @Suppress("UNUSED_PARAMETER") videoId: String): MockResponse {
        if (addon != "b") return jsonResponse(200, buildJsonObject { putJsonArray("subtitles") {} })
        return jsonResponse(200, buildJsonObject {
            putJsonArray("subtitles") {
                addJsonObject {
                    put("id", "en1")
                    put("url", "$baseUrl/media/subs_en.srt")
                    put("lang", "eng")
                }
            }
        })
    }

    // ---- Media & Range serving ----

    private fun serveAssetMedia(fileName: String, method: String, request: RecordedRequest): MockResponse {
        if (fileName.contains("..") || fileName.contains('/')) {
            return MockResponse().setResponseCode(400).setBody("Invalid asset path")
        }
        val bytes = loadMediaAsset(fileName)
            ?: return MockResponse().setResponseCode(404).setBody("Media not found: $fileName")
        val contentType = contentTypeFor(fileName)
        val total = bytes.size
        val rangeHeader = request.getHeader("Range")

        if (rangeHeader.isNullOrBlank()) {
            val resp = MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", contentType)
                .setHeader("Accept-Ranges", "bytes")
            if (method == "HEAD") {
                resp.setHeader("Content-Length", total.toString())
            } else {
                resp.setBody(Buffer().write(bytes))
                resp.setHeader("Content-Length", total.toString())
            }
            return resp
        }

        val range = parseByteRange(rangeHeader, total)
            ?: return MockResponse()
                .setResponseCode(416)
                .setHeader("Content-Range", "bytes */$total")

        val (start, end) = range
        val length = end - start + 1
        val resp = MockResponse()
            .setResponseCode(206)
            .setHeader("Content-Type", contentType)
            .setHeader("Accept-Ranges", "bytes")
            .setHeader("Content-Range", "bytes $start-$end/$total")
        if (method == "HEAD") {
            resp.setHeader("Content-Length", length.toString())
        } else {
            resp.setBody(Buffer().write(bytes, start, length))
            resp.setHeader("Content-Length", length.toString())
        }
        return resp
    }

    private fun loadMediaAsset(fileName: String): ByteArray? = assetCache[fileName] ?: runCatching {
        InstrumentationRegistry.getInstrumentation().context.assets
            .open("media/$fileName")
            .use { it.readBytes() }
    }.getOrNull()?.also { assetCache[fileName] = it }

    private fun contentTypeFor(fileName: String): String = when {
        fileName.endsWith(".mp4", ignoreCase = true) -> "video/mp4"
        fileName.endsWith(".mkv", ignoreCase = true) -> "video/x-matroska"
        fileName.endsWith(".srt", ignoreCase = true) -> "application/x-subrip"
        fileName.endsWith(".vtt", ignoreCase = true) -> "text/vtt"
        fileName.endsWith(".aac", ignoreCase = true) -> "audio/aac"
        else -> "application/octet-stream"
    }

    private fun parseByteRange(header: String, total: Int): Pair<Int, Int>? {
        if (total <= 0) return null
        val spec = header.trim()
        if (!spec.startsWith("bytes=", ignoreCase = true)) return null
        val firstRange = spec.substring(6).substringBefore(',').trim()
        val dash = firstRange.indexOf('-')
        if (dash < 0) return null
        val startPart = firstRange.substring(0, dash).trim()
        val endPart = firstRange.substring(dash + 1).trim()

        val start: Int
        val end: Int
        if (startPart.isEmpty()) {
            val suffix = endPart.toIntOrNull() ?: return null
            if (suffix <= 0) return null
            start = (total - suffix).coerceAtLeast(0)
            end = total - 1
        } else {
            start = startPart.toIntOrNull() ?: return null
            end = if (endPart.isEmpty()) {
                total - 1
            } else {
                (endPart.toIntOrNull() ?: return null).coerceAtMost(total - 1)
            }
        }
        if (start < 0 || start >= total || end < start) return null
        return start to end
    }

    // ---- Generated PNG posters ----

    private fun serveImage(label: String, method: String): MockResponse {
        val bytes = imageCache.getOrPut(label) { generatePosterPng(label) }
        val resp = MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "image/png")
            .setHeader("Cache-Control", "public, max-age=3600")
        if (method == "HEAD") {
            resp.setHeader("Content-Length", bytes.size.toString())
        } else {
            resp.setBody(Buffer().write(bytes))
            resp.setHeader("Content-Length", bytes.size.toString())
        }
        return resp
    }

    private fun generatePosterPng(label: String): ByteArray {
        val seed = label.toIntOrNull() ?: label.hashCode()
        val hue = ((seed * 47) % 360 + 360) % 360
        val bgColor = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.58f, 0.42f))
        val accentColor = Color.HSVToColor(floatArrayOf(((hue + 35) % 360).toFloat(), 0.65f, 0.65f))

        val width = 200
        val height = 300
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(bgColor)

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = accentColor
                style = Paint.Style.STROKE
                strokeWidth = 10f
            }
            canvas.drawRect(12f, 12f, width - 12f, height - 12f, borderPaint)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 72f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val fm = textPaint.fontMetrics
            val centerY = height / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label.take(6), width / 2f, centerY, textPaint)

            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    // ---- Helpers ----

    private fun parseExtras(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val key = decodeSegment(pair.substring(0, eq))
                val value = decodeSegment(pair.substring(eq + 1))
                result[key] = value
            }
        }
        return result
    }

    private fun decodeSegment(segment: String): String =
        runCatching { URLDecoder.decode(segment, "UTF-8") }.getOrDefault(segment)

    private fun jsonResponse(code: Int, body: JsonObject): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json; charset=utf-8")
            .setBody(body.toString())

    private fun <T> runOffMainThread(block: () -> T): T {
        var result: Result<T>? = null
        val thread = Thread {
            result = runCatching(block)
        }
        thread.name = "FakeStremio-IO"
        thread.start()
        thread.join()
        return result!!.getOrThrow()
    }

    companion object {
        const val TEST_EMAIL = "test@example.com"
        const val TEST_PASSWORD = "secret"
        const val AUTH_KEY = "fake-auth-key"
        const val MOVIE_ID = "tt1000001"
        const val SERIES_ID = "tt2000001"
        const val TORRENT_HASH = "deadbeef0123456789abcdef0123456789abcdef"
        private const val PAGE_SIZE = 20
        private val SERIES_VIDEO_REGEX = Regex("""^(tt20000\d+):(\d+):(\d+)$""")
    }
}
