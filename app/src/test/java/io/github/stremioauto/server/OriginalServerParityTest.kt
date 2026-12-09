package io.github.stremioauto.server

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Comprehensive differential parity test suite comparing our pure-Kotlin [StremioServer] port
 * side-by-side against the real original Stremio streaming server (`reference/stremio-server/server.js` v4.20.8)
 * running under Node.
 *
 * Covers:
 * 1. Settings, network-info, favicon 404, and CORS preflight/headers
 * 2. Engine lifecycle (`/create`, `/:ih/create`, `/stats.json`, `/:ih/stats.json`, `/:ih/:idx/stats.json`, `/:ih/remove`, `/removeAll`)
 * 3. HTTP streaming (`200`, `HEAD`, `206` ranges, `-1` auto-selection, filename route, `?f=`, `?external=1`, `?download=1`, `?subtitles=`, DLNA headers, `500` errors)
 * 4. Magnet-only BEP-9 `ut_metadata` fetch over loopback tracker
 * 5. Subtitles `/subtitles.vtt` & `/subtitles.srt` conversion, offset, `&` escaping, and `500` error parity
 * 6. `/proxy/:opts/:pathname` forwarding, header injection (`h=` / `r=`), and HLS `.m3u8` playlist rewriting
 * 7. Bidirectional BitTorrent wire interop (Kotlin seeds -> Original leeches AND Original seeds -> Kotlin leeches)
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class OriginalServerParityTest {

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        private lateinit var workDir: File
        private lateinit var origProcess: Process
        private lateinit var origUrl: String
        private lateinit var portServer: StremioServer
        private lateinit var portUrl: String
        private lateinit var tracker: LocalHttpTracker
        private lateinit var seeder: TorrentEngine

        private lateinit var readmeBytes: ByteArray
        private lateinit var sampleMp4Bytes: ByteArray
        private lateinit var longMp4Bytes: ByteArray
        private lateinit var fixtureTorrentBytes: ByteArray
        private lateinit var fixtureMeta: TorrentMetainfo

        @BeforeClass
        @JvmStatic
        fun setUpSuite() {
            val origServerPath = System.getProperty("origServer")
                ?: File("../reference/stremio-server/server.js").canonicalPath
            val nodeBin = System.getProperty("nodeBin") ?: "node"
            val origFile = File(origServerPath)
            assertTrue(
                "Original Stremio server.js not found at $origServerPath. Run tools/fetch-orig-server.sh first.",
                origFile.isFile,
            )

            workDir = Files.createTempDirectory("stremio-parity-").toFile()

            // Load real media assets from androidTest/assets/media
            val mediaDir = locateMediaAssetsDir()
            readmeBytes = "Stremio Auto differential parity test fixture\n".toByteArray(Charsets.UTF_8)
            sampleMp4Bytes = File(mediaDir, "sample.mp4").readBytes()
            longMp4Bytes = File(mediaDir, "long_1080p_lowbitrate.mp4").readBytes()

            // Start local HTTP tracker + Kotlin seeder
            tracker = LocalHttpTracker()
            val (tBytes, tMeta) = TorrentMetainfo.createTorrentBytes(
                name = "parity-pack",
                files = listOf(
                    "readme.txt" to readmeBytes,
                    "sample.mp4" to sampleMp4Bytes,
                    "long_1080p_lowbitrate.mp4" to longMp4Bytes,
                ),
                pieceLength = 32_768,
                trackers = listOf(tracker.announceUrl),
            )
            fixtureTorrentBytes = tBytes
            fixtureMeta = tMeta
            seeder = TorrentEngine(
                infoHashHex = fixtureMeta.infoHashHex,
                cacheDir = File(workDir, "seeder-cache"),
                http = http,
                initialMetainfo = fixtureMeta,
            )
            seeder.seedLocal(fixtureMeta, readmeBytes + sampleMp4Bytes + longMp4Bytes)
            tracker.registerPeer(fixtureMeta.infoHashHex, seeder.listenPort)

            // Boot original server.js under Node
            val origAppDir = File(workDir, "orig-app").apply { mkdirs() }
            val pb = ProcessBuilder(nodeBin, origFile.absolutePath)
            pb.environment()["APP_PATH"] = origAppDir.absolutePath
            pb.environment()["CASTING_DISABLED"] = "1"
            pb.environment()["HLS_V2_DISABLED"] = "1"
            pb.redirectErrorStream(true)
            origProcess = pb.start()

            val startedLatch = CountDownLatch(1)
            val urlRef = AtomicReference<String?>(null)
            val bootLogs = StringBuilder()
            Thread {
                runCatching {
                    BufferedReader(InputStreamReader(origProcess.inputStream)).use { br ->
                        val rx = Regex("""EngineFS server started at (http://[^\s]+)""")
                        while (true) {
                            val line = br.readLine() ?: break
                            synchronized(bootLogs) {
                                if (bootLogs.length < 8192) bootLogs.appendLine(line)
                            }
                            val m = rx.find(line)
                            if (m != null && urlRef.compareAndSet(null, m.groupValues[1].trimEnd('/'))) {
                                startedLatch.countDown()
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; name = "orig-server-log" }.start()

            assertTrue(
                "Original server.js did not start within 15s. Output:\n$bootLogs",
                startedLatch.await(15, TimeUnit.SECONDS) && urlRef.get() != null,
            )
            origUrl = urlRef.get()!!

            // Boot our Kotlin port on an ephemeral port (no default external trackers/DHT so tests stay 100% local)
            portServer = StremioServer(
                cacheRoot = File(workDir, "port-cache"),
                preferredPorts = listOf(0),
                http = http,
                defaultTrackers = emptyList(),
                enableDhtFallback = false,
                proxyAllowInsecureTls = true,
            )
            portUrl = portServer.start()
        }

        @AfterClass
        @JvmStatic
        fun tearDownSuite() {
            runCatching { portServer.close() }
            runCatching {
                origProcess.destroy()
                if (!origProcess.waitFor(3, TimeUnit.SECONDS)) {
                    origProcess.destroyForcibly()
                    origProcess.waitFor(2, TimeUnit.SECONDS)
                }
            }
            runCatching { seeder.destroy(deleteCache = true) }
            runCatching { tracker.close() }
            runCatching { workDir.deleteRecursively() }
        }

        private fun locateMediaAssetsDir(): File {
            val candidates = listOf(
                File("src/androidTest/assets/media"),
                File("app/src/androidTest/assets/media"),
            )
            return candidates.firstOrNull { it.isDirectory && File(it, "sample.mp4").isFile }
                ?: error("Could not locate androidTest/assets/media from ${File(".").absolutePath}")
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private fun toHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        private data class Resp(
            val code: Int,
            val headers: Map<String, String>,
            val body: ByteArray,
        ) {
            fun header(name: String): String? =
                headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
            fun bodyText(): String = body.toString(Charsets.UTF_8)
        }

        private fun req(
            base: String,
            path: String,
            method: String = "GET",
            headers: Map<String, String> = emptyMap(),
            jsonBody: String? = null,
        ): Resp {
            val b = Request.Builder().url(base + path)
            for ((k, v) in headers) b.header(k, v)
            val body = jsonBody?.toRequestBody("application/json; charset=utf-8".toMediaType())
            when (method) {
                "GET" -> b.get()
                "HEAD" -> b.head()
                "POST" -> b.post(body ?: ByteArray(0).toRequestBody("application/json".toMediaType()))
                else -> b.method(method, body)
            }
            http.newCall(b.build()).execute().use { r ->
                val h = LinkedHashMap<String, String>()
                for (i in 0 until r.headers.size) {
                    h[r.headers.name(i)] = r.headers.value(i)
                }
                val bytes = if (method == "HEAD") ByteArray(0) else r.body?.bytes() ?: ByteArray(0)
                return Resp(r.code, h, bytes)
            }
        }

        private fun waitUntilEmptyStats(base: String, timeoutMs: Long = 3_000L) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (req(base, "/stats.json").bodyText() == "{}") return
                Thread.sleep(50)
            }
        }

        private fun resetBothServers() {
            assertEquals(200, req(origUrl, "/removeAll").code)
            assertEquals(200, req(portUrl, "/removeAll").code)
            waitUntilEmptyStats(origUrl)
            waitUntilEmptyStats(portUrl)
        }
    }

    @Test
    fun parity1_settingsNetworkFaviconAndCors() {
        // GET /settings
        val oSet = req(origUrl, "/settings")
        val pSet = req(portUrl, "/settings")
        assertEquals(200, oSet.code)
        assertEquals(200, pSet.code)
        val oJson = json.parseToJsonElement(oSet.bodyText()).jsonObject
        val pJson = json.parseToJsonElement(pSet.bodyText()).jsonObject
        assertTrue(oJson["options"] is JsonArray)
        assertTrue(pJson["options"] is JsonArray)
        assertTrue(oJson["values"] is JsonObject)
        assertTrue(pJson["values"] is JsonObject)
        val oBase = URI(oJson["baseUrl"]!!.jsonPrimitive.content.trimEnd('/'))
        val pBase = URI(pJson["baseUrl"]!!.jsonPrimitive.content.trimEnd('/'))
        assertEquals("http", oBase.scheme)
        assertEquals("http", pBase.scheme)
        assertEquals(oBase.host, pBase.host)
        assertEquals(URI(origUrl).port, oBase.port)
        assertEquals(portServer.port, pBase.port)
        assertNotNull(oJson["values"]!!.jsonObject["cacheSize"])
        assertNotNull(pJson["values"]!!.jsonObject["cacheSize"])
        assertNotNull(oJson["values"]!!.jsonObject["btMaxConnections"])
        assertNotNull(pJson["values"]!!.jsonObject["btMaxConnections"])

        // POST /settings
        val oPost = req(origUrl, "/settings", method = "POST", jsonBody = """{"btMaxConnections":77}""")
        val pPost = req(portUrl, "/settings", method = "POST", jsonBody = """{"btMaxConnections":77}""")
        assertEquals(200, oPost.code)
        assertEquals(200, pPost.code)
        assertTrue(json.parseToJsonElement(oPost.bodyText()).jsonObject["success"]!!.jsonPrimitive.boolean)
        assertTrue(json.parseToJsonElement(pPost.bodyText()).jsonObject["success"]!!.jsonPrimitive.boolean)

        val oSet2 = json.parseToJsonElement(req(origUrl, "/settings").bodyText()).jsonObject
        val pSet2 = json.parseToJsonElement(req(portUrl, "/settings").bodyText()).jsonObject
        assertEquals(77, oSet2["values"]!!.jsonObject["btMaxConnections"]!!.jsonPrimitive.int)
        assertEquals(77, pSet2["values"]!!.jsonObject["btMaxConnections"]!!.jsonPrimitive.int)

        // GET /network-info
        val oNet = req(origUrl, "/network-info")
        val pNet = req(portUrl, "/network-info")
        assertEquals(200, oNet.code)
        assertEquals(200, pNet.code)
        val oIfaces = json.parseToJsonElement(oNet.bodyText()).jsonObject["availableInterfaces"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        val pIfaces = json.parseToJsonElement(pNet.bodyText()).jsonObject["availableInterfaces"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(oIfaces, pIfaces)

        // GET /favicon.ico -> 404
        assertEquals(404, req(origUrl, "/favicon.ico").code)
        assertEquals(404, req(portUrl, "/favicon.ico").code)

        // CORS preflight OPTIONS + Origin
        val corsReqHeaders = mapOf(
            "Origin" to "http://stremio.local",
            "Access-Control-Request-Headers" to "X-Test-Hdr",
        )
        val oOpt = req(origUrl, "/settings", method = "OPTIONS", headers = corsReqHeaders)
        val pOpt = req(portUrl, "/settings", method = "OPTIONS", headers = corsReqHeaders)
        assertEquals(oOpt.code, pOpt.code)
        assertEquals(oOpt.header("Access-Control-Allow-Origin"), pOpt.header("Access-Control-Allow-Origin"))
        assertEquals(oOpt.header("Access-Control-Allow-Methods"), pOpt.header("Access-Control-Allow-Methods"))
        assertEquals(oOpt.header("Access-Control-Allow-Headers"), pOpt.header("Access-Control-Allow-Headers"))
        assertEquals(oOpt.header("Access-Control-Max-Age"), pOpt.header("Access-Control-Max-Age"))

        // CORS on normal GET with Origin
        val oGetOrigin = req(origUrl, "/settings", headers = mapOf("Origin" to "http://stremio.local"))
        val pGetOrigin = req(portUrl, "/settings", headers = mapOf("Origin" to "http://stremio.local"))
        assertEquals("*", oGetOrigin.header("Access-Control-Allow-Origin"))
        assertEquals("*", pGetOrigin.header("Access-Control-Allow-Origin"))
    }

    @Test
    fun parity2_createStatsAndRemoveLifecycle() {
        resetBothServers()
        val ih = fixtureMeta.infoHashHex
        val createPayload = """{"blob":"${toHex(fixtureTorrentBytes)}"}"""

        // POST /create
        val oCreate = req(origUrl, "/create", method = "POST", jsonBody = createPayload)
        val pCreate = req(portUrl, "/create", method = "POST", jsonBody = createPayload)
        assertEquals(200, oCreate.code)
        assertEquals(200, pCreate.code)

        val oObj = json.parseToJsonElement(oCreate.bodyText()).jsonObject
        val pObj = json.parseToJsonElement(pCreate.bodyText()).jsonObject
        assertEquals(oObj["infoHash"], pObj["infoHash"])
        assertEquals(oObj["name"], pObj["name"])
        assertEquals(oObj["files"]!!.jsonArray.size, pObj["files"]!!.jsonArray.size)
        for (i in 0 until oObj["files"]!!.jsonArray.size) {
            val of = oObj["files"]!!.jsonArray[i].jsonObject
            val pf = pObj["files"]!!.jsonArray[i].jsonObject
            assertEquals(of["name"], pf["name"])
            assertEquals(of["length"], pf["length"])
            assertEquals(of["offset"], pf["offset"])
        }

        // GET /stats.json and /stats.json?sys=1
        val oAll = json.parseToJsonElement(req(origUrl, "/stats.json?sys=1").bodyText()).jsonObject
        val pAll = json.parseToJsonElement(req(portUrl, "/stats.json?sys=1").bodyText()).jsonObject
        assertTrue(ih in oAll && ih in pAll)
        assertTrue("sys" in oAll && "sys" in pAll)

        // GET /:ih/stats.json schema parity
        val oStats = json.parseToJsonElement(req(origUrl, "/$ih/stats.json").bodyText()).jsonObject
        val pStats = json.parseToJsonElement(req(portUrl, "/$ih/stats.json").bodyText()).jsonObject
        val requiredKeys = listOf(
            "infoHash", "name", "peers", "unchoked", "queued", "unique",
            "connectionTries", "swarmPaused", "swarmConnections", "swarmSize",
            "wires", "files", "downloaded", "uploaded", "downloadSpeed",
            "uploadSpeed", "sources", "peerSearchRunning",
        )
        for (k in requiredKeys) {
            assertTrue("Original stats missing $k", k in oStats)
            assertTrue("Port stats missing $k", k in pStats)
        }

        // GET /:ih/:idx/stats.json
        val oIdxStats = json.parseToJsonElement(req(origUrl, "/$ih/1/stats.json").bodyText()).jsonObject
        val pIdxStats = json.parseToJsonElement(req(portUrl, "/$ih/1/stats.json").bodyText()).jsonObject
        assertEquals(oIdxStats["streamLen"]!!.jsonPrimitive.long, pIdxStats["streamLen"]!!.jsonPrimitive.long)
        assertEquals(oIdxStats["streamName"]!!.jsonPrimitive.content, pIdxStats["streamName"]!!.jsonPrimitive.content)
        assertNotNull(oIdxStats["streamProgress"])
        assertNotNull(pIdxStats["streamProgress"])
        assertTrue(oIdxStats["wires"] is JsonNull)
        assertTrue(pIdxStats["wires"] is JsonNull)

        // POST /:ih/create with fileMustInclude
        val oFmi = json.parseToJsonElement(
            req(origUrl, "/$ih/create", method = "POST", jsonBody = """{"fileMustInclude":["/sample\\.mp4$/i"]}""").bodyText(),
        ).jsonObject
        val pFmi = json.parseToJsonElement(
            req(portUrl, "/$ih/create", method = "POST", jsonBody = """{"fileMustInclude":["/sample\\.mp4$/i"]}""").bodyText(),
        ).jsonObject
        assertEquals(1, oFmi["guessedFileIdx"]!!.jsonPrimitive.int)
        assertEquals(oFmi["guessedFileIdx"], pFmi["guessedFileIdx"])

        // POST /:ih/create with guessFileIdx
        val oGuess = json.parseToJsonElement(
            req(origUrl, "/$ih/create", method = "POST", jsonBody = """{"guessFileIdx":{}}""").bodyText(),
        ).jsonObject
        val pGuess = json.parseToJsonElement(
            req(portUrl, "/$ih/create", method = "POST", jsonBody = """{"guessFileIdx":{}}""").bodyText(),
        ).jsonObject
        assertEquals(2, oGuess["guessedFileIdx"]!!.jsonPrimitive.int)
        assertEquals(oGuess["guessedFileIdx"], pGuess["guessedFileIdx"])

        // GET /:ih/remove -> stats becomes null
        assertEquals("{}", req(origUrl, "/$ih/remove").bodyText())
        assertEquals("{}", req(portUrl, "/$ih/remove").bodyText())
        assertEquals("null", req(origUrl, "/$ih/stats.json").bodyText())
        assertEquals("null", req(portUrl, "/$ih/stats.json").bodyText())

        // Re-create & /removeAll -> stats.json is {} (original server.js destroys asynchronously)
        assertEquals(200, req(origUrl, "/create", method = "POST", jsonBody = createPayload).code)
        assertEquals(200, req(portUrl, "/create", method = "POST", jsonBody = createPayload).code)
        assertEquals("{}", req(origUrl, "/removeAll").bodyText())
        assertEquals("{}", req(portUrl, "/removeAll").bodyText())
        waitUntilEmptyStats(origUrl)
        waitUntilEmptyStats(portUrl)
        assertEquals("{}", req(origUrl, "/stats.json").bodyText())
        assertEquals("{}", req(portUrl, "/stats.json").bodyText())
    }

    @Test
    fun parity3_httpStreamingRangesHeadersAndSelectors() {
        resetBothServers()
        val ih = fixtureMeta.infoHashHex
        val createPayload = """{"blob":"${toHex(fixtureTorrentBytes)}"}"""
        assertEquals(200, req(origUrl, "/create", method = "POST", jsonBody = createPayload).code)
        assertEquals(200, req(portUrl, "/create", method = "POST", jsonBody = createPayload).code)

        // 1. Full GET /:ih/1 (sample.mp4)
        val oFull = req(origUrl, "/$ih/1")
        val pFull = req(portUrl, "/$ih/1")
        assertEquals(200, oFull.code)
        assertEquals(200, pFull.code)
        assertEquals(sha256(sampleMp4Bytes), sha256(oFull.body))
        assertEquals(sha256(sampleMp4Bytes), sha256(pFull.body))
        assertEquals(oFull.header("Content-Type"), pFull.header("Content-Type"))
        assertEquals(oFull.header("Accept-Ranges"), pFull.header("Accept-Ranges"))
        assertEquals(oFull.header("Cache-Control"), pFull.header("Cache-Control"))
        assertEquals(oFull.header("transferMode.dlna.org"), pFull.header("transferMode.dlna.org"))
        assertEquals(oFull.header("contentFeatures.dlna.org"), pFull.header("contentFeatures.dlna.org"))

        // 2. HEAD /:ih/1
        val oHead = req(origUrl, "/$ih/1", method = "HEAD")
        val pHead = req(portUrl, "/$ih/1", method = "HEAD")
        assertEquals(200, oHead.code)
        assertEquals(200, pHead.code)
        assertEquals(oHead.header("Content-Length"), pHead.header("Content-Length"))
        assertEquals(0, oHead.body.size)
        assertEquals(0, pHead.body.size)

        // 3. Range 206: start, cross-piece, open-tail, suffix
        val ranges = listOf(
            "bytes=0-1023",
            "bytes=30000-70000",
            "bytes=${sampleMp4Bytes.size - 4096}-",
            "bytes=-2048",
        )
        for (rng in ranges) {
            val oR = req(origUrl, "/$ih/1", headers = mapOf("Range" to rng))
            val pR = req(portUrl, "/$ih/1", headers = mapOf("Range" to rng))
            assertEquals("Range $rng status", 206, oR.code)
            assertEquals("Range $rng status", 206, pR.code)
            assertEquals("Range $rng Content-Range", oR.header("Content-Range"), pR.header("Content-Range"))
            assertEquals("Range $rng Content-Length", oR.header("Content-Length"), pR.header("Content-Length"))
            assertArrayEquals("Range $rng bytes", oR.body, pR.body)
        }

        // 4. idx=-1 auto-selection (picks largest video: long_1080p_lowbitrate.mp4)
        val oAuto = req(origUrl, "/$ih/-1")
        val pAuto = req(portUrl, "/$ih/-1")
        assertEquals(200, oAuto.code)
        assertEquals(200, pAuto.code)
        assertEquals(sha256(longMp4Bytes), sha256(oAuto.body))
        assertEquals(sha256(longMp4Bytes), sha256(pAuto.body))

        // 5. Filename route /:ih/sample.mp4
        val oName = req(origUrl, "/$ih/sample.mp4")
        val pName = req(portUrl, "/$ih/sample.mp4")
        assertEquals(200, oName.code)
        assertEquals(200, pName.code)
        assertEquals(sha256(sampleMp4Bytes), sha256(oName.body))
        assertEquals(sha256(sampleMp4Bytes), sha256(pName.body))

        // 6. ?f= regex override
        val fEnc = URLEncoder.encode("/sample/i", "UTF-8")
        val oF = req(origUrl, "/$ih/0?f=$fEnc", method = "HEAD")
        val pF = req(portUrl, "/$ih/0?f=$fEnc", method = "HEAD")
        assertEquals(200, oF.code)
        assertEquals(200, pF.code)
        assertEquals(sampleMp4Bytes.size.toString(), oF.header("Content-Length"))
        assertEquals(oF.header("Content-Length"), pF.header("Content-Length"))

        // 7. ?external=1 -> 307 Location
        val oExt = req(origUrl, "/$ih/1?external=1")
        val pExt = req(portUrl, "/$ih/1?external=1")
        assertEquals(307, oExt.code)
        assertEquals(307, pExt.code)
        assertEquals(oExt.header("Location"), pExt.header("Location"))

        val oExtDl = req(origUrl, "/$ih/1?external=1&download=1")
        val pExtDl = req(portUrl, "/$ih/1?external=1&download=1")
        assertEquals(307, oExtDl.code)
        assertEquals(307, pExtDl.code)
        assertEquals(oExtDl.header("Location"), pExtDl.header("Location"))

        // 8. ?download=1 & ?subtitles=
        val subUrl = "http://127.0.0.1/en.srt"
        val oDlSub = req(origUrl, "/$ih/1?download=1&subtitles=${URLEncoder.encode(subUrl, "UTF-8")}", method = "HEAD")
        val pDlSub = req(portUrl, "/$ih/1?download=1&subtitles=${URLEncoder.encode(subUrl, "UTF-8")}", method = "HEAD")
        assertEquals(oDlSub.header("Content-Disposition"), pDlSub.header("Content-Disposition"))
        assertEquals(oDlSub.header("CaptionInfo.sec"), pDlSub.header("CaptionInfo.sec"))

        // 9. Error codes: invalid hash and out-of-range index -> 500
        assertEquals(500, req(origUrl, "/not-an-infohash/0").code)
        assertEquals(500, req(portUrl, "/not-an-infohash/0").code)
        assertEquals(500, req(origUrl, "/$ih/99").code)
        assertEquals(500, req(portUrl, "/$ih/99").code)
    }

    @Test
    fun parity4_magnetOnlyMetadataExchange() {
        resetBothServers()
        val ih = fixtureMeta.infoHashHex
        val trParam = URLEncoder.encode("tracker:${tracker.announceUrl}", "UTF-8")

        // Neither server has the .torrent file — both must fetch BEP-9 ut_metadata from our seeder via tracker!
        val oRes = req(origUrl, "/$ih/1?tr=$trParam")
        val pRes = req(portUrl, "/$ih/1?tr=$trParam")
        assertEquals(200, oRes.code)
        assertEquals(200, pRes.code)
        assertEquals(sha256(sampleMp4Bytes), sha256(oRes.body))
        assertEquals(sha256(sampleMp4Bytes), sha256(pRes.body))
    }

    @Test
    fun parity5_subtitlesVttAndSrt() {
        val mock = MockWebServer()
        val sampleSrt = """
            1
            00:00:01,250 --> 00:00:03,500
            Salt & Pepper

            2
            00:00:05,000 --> 00:00:07,250
            Hello World
            Second line
        """.trimIndent()
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/ok.srt" -> MockResponse().setResponseCode(200).setBody(sampleSrt)
                else -> MockResponse().setResponseCode(404).setBody("missing")
            }
        }
        mock.start()
        try {
            val okUrl = URLEncoder.encode(mock.url("/ok.srt").toString(), "UTF-8")
            val badUrl = URLEncoder.encode(mock.url("/missing.srt").toString(), "UTF-8")

            for (path in listOf(
                "/subtitles.vtt?from=$okUrl",
                "/subtitles.srt?from=$okUrl",
                "/subtitles.vtt?from=$okUrl&offset=1500",
                "/subtitles.srt?from=$okUrl&offset=1500",
            )) {
                val oR = req(origUrl, path)
                val pR = req(portUrl, path)
                assertEquals("status for $path", 200, oR.code)
                assertEquals("status for $path", 200, pR.code)
                assertEquals("body for $path", oR.bodyText(), pR.bodyText())
            }

            assertEquals(500, req(origUrl, "/subtitles.vtt?from=$badUrl").code)
            assertEquals(500, req(portUrl, "/subtitles.vtt?from=$badUrl").code)
        } finally {
            mock.shutdown()
        }
    }

    private fun createLoopbackSslContext(): SSLContext {
        val ksFile = File(workDir, "echo-https.p12")
        val pass = "changeit".toCharArray()
        if (!ksFile.isFile) {
            val keytool = File(System.getProperty("java.home"), "bin/keytool").absolutePath
            val proc = ProcessBuilder(
                keytool, "-genkeypair",
                "-alias", "echo",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-keystore", ksFile.absolutePath,
                "-storetype", "PKCS12",
                "-storepass", String(pass),
                "-keypass", String(pass),
                "-dname", "CN=127.0.0.1",
                "-ext", "SAN=IP:127.0.0.1",
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals("keytool failed: $out", 0, proc.waitFor())
        }
        val ks = KeyStore.getInstance("PKCS12").apply {
            FileInputStream(ksFile).use { load(it, pass) }
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, pass)
        }
        return SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }
    }

    @Test
    fun parity6_proxyForwardingAndHeaders() {
        val echo = MockWebServer()
        echo.useHttps(createLoopbackSslContext().socketFactory, false)
        echo.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path ?: "/"
                if (p.startsWith("/live/master.m3u8")) {
                    val m3u8 = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1280000\n/live/seg0.ts\n"
                    return MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
                        .setBody(m3u8)
                }
                val body = """{"path":"$p","in":"${request.getHeader("X-Test-In") ?: ""}"}"""
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(body)
            }
        }
        echo.start()
        try {
            val destBase = "https://127.0.0.1:${echo.port}"
            val optsRaw = "d=${URLEncoder.encode(destBase, "UTF-8")}" +
                "&h=${URLEncoder.encode("X-Test-In:hello", "UTF-8")}" +
                "&r=${URLEncoder.encode("X-Test-Out:world", "UTF-8")}"
            val optsSeg = URLEncoder.encode(optsRaw, "UTF-8")

            val oR = req(origUrl, "/proxy/$optsSeg/echo?foo=bar")
            val pR = req(portUrl, "/proxy/$optsSeg/echo?foo=bar")
            assertEquals(200, oR.code)
            assertEquals(200, pR.code)
            assertEquals("world", oR.header("X-Test-Out"))
            assertEquals("world", pR.header("X-Test-Out"))
            assertEquals(oR.bodyText(), pR.bodyText())

            // HLS playlist rewriting parity
            val oHls = req(origUrl, "/proxy/$optsSeg/live/master.m3u8")
            val pHls = req(portUrl, "/proxy/$optsSeg/live/master.m3u8")
            assertEquals(200, oHls.code)
            assertEquals(200, pHls.code)
            assertTrue("Original HLS should rewrite /live/seg0.ts: ${oHls.bodyText()}", oHls.bodyText().contains("/proxy/"))
            assertTrue("Port HLS should rewrite /live/seg0.ts: ${pHls.bodyText()}", pHls.bodyText().contains("/proxy/"))
            assertTrue(pHls.bodyText().contains("/live/seg0.ts"))
        } finally {
            echo.shutdown()
        }
    }

    @Test
    fun parity7_bidirectionalBitTorrentWireInterop() {
        resetBothServers()

        // Create a fresh unique torrent specifically for bidirectional wire interop
        val interopPayload = ByteArray(140_000) { ((it * 29 + 11) and 0xFF).toByte() }
        val (interopTorrentBytes, interopMeta) = TorrentMetainfo.createTorrentBytes(
            name = "interop.mp4",
            files = listOf("interop.mp4" to interopPayload),
            pieceLength = 32_768,
            trackers = listOf(tracker.announceUrl),
        )
        val ih = interopMeta.infoHashHex
        val trParam = URLEncoder.encode("tracker:${tracker.announceUrl}", "UTF-8")

        // Direction A: Kotlin StremioServer seeds -> Original server.js leeches (magnet-only!)
        val ktSeedEngine = portServer.seedTorrent(interopMeta, interopPayload)
        tracker.clearPeers(ih)
        tracker.registerPeer(ih, ktSeedEngine.listenPort)

        val origFetched = req(origUrl, "/$ih/0?tr=$trParam")
        assertEquals(200, origFetched.code)
        assertEquals(
            "Direction A (Kotlin seeds -> Original server.js leeches) SHA-256 mismatch",
            sha256(interopPayload),
            sha256(origFetched.body),
        )

        // Direction B: Original server.js now has BOTH engine.metadata (from BEP-9 in Direction A)
        // and 100% of pieces verified, and its tracker client re-announces every 2 seconds.
        // Remove the Kotlin seeder and clear the tracker so ONLY Original server.js has the data.
        assertEquals(200, req(portUrl, "/$ih/remove").code)
        tracker.clearPeers(ih)

        // Spin up a brand-new Kotlin StremioServer with an empty cache.
        // freshKotlin announces its real TCP listenPort to the tracker; original server.js
        // discovers freshKotlin on its next tracker announce, connects outbound, and seeds
        // BEP-9 ut_metadata + all pieces directly to freshKotlin.
        val freshPortDir = File(workDir, "fresh-port-cache").apply { mkdirs() }
        val freshKotlin = StremioServer(
            cacheRoot = freshPortDir,
            preferredPorts = listOf(0),
            http = http,
            defaultTrackers = emptyList(),
            enableDhtFallback = false,
        )
        try {
            val freshUrl = freshKotlin.start()
            val ktFetched = req(freshUrl, "/$ih/0?tr=$trParam")
            assertEquals(200, ktFetched.code)
            assertEquals(
                "Direction B (Original server.js seeds -> Kotlin StremioServer leeches) SHA-256 mismatch",
                sha256(interopPayload),
                sha256(ktFetched.body),
            )
        } finally {
            freshKotlin.close()
        }
    }
}
