package io.github.stremioauto

import io.github.stremioauto.data.Account
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.AddonDescriptor
import io.github.stremioauto.data.InMemoryProgressStorage
import io.github.stremioauto.data.MetaBehaviorHints
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Repository
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StremioApi
import io.github.stremioauto.data.Video
import io.github.stremioauto.data.stremioJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class AddonResilienceTest {
    @Test
    fun normalizesStremioConfigureAndQueryUrls() {
        val torrentioRaw = "stremio://torrentio.strem.fun/providers=yts,eztv|sort=qualitysize/manifest.json"
        val torrentioAddon = AddonDescriptor(
            transportUrl = torrentioRaw,
            manifest = stremioJson.decodeFromString("""{"id":"com.stremio.torrentio.addon","name":"Torrentio","resources":["stream"],"types":["movie","series"],"idPrefixes":["tt","kitsu"]}"""),
        )
        assertEquals(
            "https://torrentio.strem.fun/providers=yts,eztv|sort=qualitysize/stream/movie/tt0133093.json",
            AddonClient.streamUrl(torrentioAddon, "movie", "tt0133093"),
        )

        val queryAddon = AddonDescriptor(
            transportUrl = "https://addon.example.com/manifest.json?key=abc",
            manifest = stremioJson.decodeFromString("""{"id":"q","name":"Q","resources":["stream"],"types":["movie"]}"""),
        )
        assertEquals(
            "https://addon.example.com/stream/movie/tt0133093.json?key=abc",
            AddonClient.streamUrl(queryAddon, "movie", "tt0133093"),
        )

        assertEquals(
            "https://torrentio.strem.fun/providers=yts|sort=seeders/manifest.json",
            StremioApi.normalizeManifestUrl("https://torrentio.strem.fun/providers=yts|sort=seeders/configure"),
        )
        assertEquals(
            "https://torrentio.strem.fun/providers=yts/manifest.json?foo=1",
            StremioApi.normalizeManifestUrl("stremio://torrentio.strem.fun/providers=yts/configure/?foo=1"),
        )
    }

    @Test
    fun supportsEmptyIdPrefixesAndFiltersLocalAndLegacyTransports() {
        val emptyPrefixes = AddonDescriptor(
            transportUrl = "https://stream.example.com/manifest.json",
            manifest = stremioJson.decodeFromString(
                """{"id":"s","name":"S","types":["movie","series"],"idPrefixes":[],"resources":[{"name":"stream","types":[],"idPrefixes":[]}]}""",
            ),
        )
        assertTrue(AddonClient.supports(emptyPrefixes, "stream", "movie", "tt0133093"))
        assertTrue(AddonClient.isHttpRestAddon(emptyPrefixes))

        val localAddon = AddonDescriptor(
            transportUrl = "http://127.0.0.1:11470/local-addon/manifest.json",
            manifest = stremioJson.decodeFromString("""{"id":"org.stremio.local","name":"Local Files","resources":["stream"],"types":["movie"]}"""),
        )
        assertFalse(AddonClient.isHttpRestAddon(localAddon))

        val legacyV1 = AddonDescriptor(
            transportUrl = "https://opensubtitles.strem.io/stremio/v1",
            manifest = stremioJson.decodeFromString("""{"id":"org.stremio.opensubtitles","name":"OpenSubtitles","resources":["subtitles"],"types":["movie"]}"""),
        )
        assertFalse(AddonClient.isHttpRestAddon(legacyV1))
    }

    @Test
    fun tolerantlyParsesMalformedAddonManifestMetaAndTorrentioStreams() {
        val messyAddonJson = """
            {
              "transportUrl": "https://community.example.com/manifest.json",
              "flags": [],
              "manifest": {
                "id": "community.addon",
                "version": null,
                "name": "Community",
                "description": null,
                "resources": ["catalog", "stream"],
                "types": ["movie", null, "series"],
                "idPrefixes": [null, "tt"],
                "catalogs": [
                  {
                    "type": "movie",
                    "id": "top",
                    "name": "Top",
                    "extra": [
                      {"name": "genre", "isRequired": "false", "options": [null, 2025, "Action"]}
                    ]
                  }
                ]
              }
            }
        """.trimIndent()
        val parsedAddon = AddonDescriptor.fromJsonObject(stremioJson.parseToJsonElement(messyAddonJson).jsonObject)
        assertNotNull(parsedAddon)
        assertEquals(listOf("movie", "series"), parsedAddon!!.manifest.types)
        assertEquals(listOf("2025", "Action"), parsedAddon.manifest.catalogs[0].genreOptions())

        val messyMetaJson = """
            {
              "meta": {
                "id": "tmdb:603",
                "imdb_id": "tt0133093",
                "type": "movie",
                "name": "The Matrix",
                "year": 1999,
                "imdbRating": 8.7,
                "director": "Lana Wachowski",
                "cast": ["Keanu Reeves", null],
                "writer": null,
                "genres": ["Sci-Fi", null],
                "behaviorHints": {"defaultVideoId": "tt0133093"},
                "videos": [
                  {"id": "tt0133093", "title": "Full Movie", "season": "1", "episode": "01"}
                ]
              }
            }
        """.trimIndent()
        val detail = MetaDetail.parseResponse(messyMetaJson)
        assertNotNull(detail)
        assertEquals("1999", detail!!.year)
        assertEquals("8.7", detail.imdbRating)
        assertEquals(listOf("Lana Wachowski"), detail.director)
        assertEquals(listOf("Keanu Reeves"), detail.cast)
        assertEquals(emptyList<String>(), detail.writer)
        assertFalse("Single-video movie should use Watch button, not episode list", detail.hasSeriesEpisodes())
        assertEquals("tt0133093", detail.streamVideoId())

        val tmdbSeries = MetaDetail(
            id = "tmdb:1396",
            imdbId = "tt0903747",
            type = "series",
            name = "Breaking Bad",
            videos = listOf(Video(id = "tmdb:1396:1:2", season = 1, episode = 2)),
        )
        assertTrue(tmdbSeries.hasSeriesEpisodes())
        assertEquals(listOf("tt0903747:1:2"), tmdbSeries.fallbackStreamVideoIds("tmdb:1396:1:2"))

        val tmdbMovie = MetaDetail(
            id = "tmdb:603",
            imdbId = "tt0133093",
            type = "movie",
            name = "The Matrix",
            behaviorHints = MetaBehaviorHints(defaultVideoId = null),
        )
        assertEquals("tt0133093", tmdbMovie.streamVideoId())
        assertEquals(listOf("tt0133093"), tmdbMovie.fallbackStreamVideoIds("tmdb:603"))

        val torrentioStream = StreamItem.fromJsonObject(
            stremioJson.parseToJsonElement(
                """{"name":"Torrentio\n1080p","title":"The.Matrix.1999.1080p\n👤 45 💾 4.2 GB","infoHash":"415597a0213d8d5e167f4007f30a9962f37c35d9","fileIdx":"2","sources":["tracker:udp://tracker.opentrackr.org:1337/announce"],"behaviorHints":{"bingeGroup":"torrentio|1080p"}}""",
            ).jsonObject,
        )
        assertTrue(torrentioStream.isTorrent)
        assertEquals(2, torrentioStream.fileIdx)
        assertEquals("torrentio|1080p", torrentioStream.behaviorHints?.bingeGroup)
    }

    @Test
    fun injectsBrowserHeadersAndLoadsMetaInParallelAndStreamsProgressivelyWithDiagnostics() = runBlocking {
        val server = MockWebServer()
        val seenHeaders = CopyOnWriteArrayList<Pair<String, String?>>()
        var failAddonCollection = false

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seenHeaders.add(path to request.getHeader("User-Agent"))
                val base = server.url("").toString().trimEnd('/')
                return when {
                    path == "/api/addonCollectionGet" -> {
                        if (failAddonCollection) {
                            MockResponse().setResponseCode(500).setBody("""{"error":{"message":"Down","code":500}}""")
                        } else {
                            MockResponse().setBody(
                                """
                                {
                                  "result": {
                                    "addons": [
                                      {
                                        "transportUrl": "$base/slow-meta/manifest.json",
                                        "manifest": {"id": "slow.meta", "name": "SlowMeta", "resources": ["meta"], "types": ["movie"], "idPrefixes": ["tt"]}
                                      },
                                      {
                                        "transportUrl": "$base/fast-meta/manifest.json",
                                        "manifest": {"id": "fast.meta", "name": "FastMeta", "resources": ["meta"], "types": ["movie"], "idPrefixes": ["tt"]}
                                      },
                                      {
                                        "transportUrl": "$base/blocked/manifest.json",
                                        "manifest": {"id": "blocked.addon", "name": "BlockedAddon", "resources": ["stream"], "types": ["movie"], "idPrefixes": ["tt"]}
                                      },
                                      {
                                        "transportUrl": "$base/torrentio/manifest.json",
                                        "manifest": {"id": "com.stremio.torrentio.addon", "name": "Torrentio", "resources": ["stream"], "types": ["movie", "series"], "idPrefixes": ["tt", "kitsu"]}
                                      },
                                      {
                                        "transportUrl": "$base/html-block/manifest.json",
                                        "manifest": {"id": "html.addon", "name": "HtmlBlocked", "resources": ["stream"], "types": ["movie"], "idPrefixes": ["tt"]}
                                      },
                                      {
                                        "transportUrl": "$base/slow-stream/manifest.json",
                                        "manifest": {"id": "slow.stream", "name": "SlowStream", "resources": ["stream"], "types": ["movie"], "idPrefixes": ["tt"]}
                                      }
                                    ]
                                  }
                                }
                                """.trimIndent(),
                            )
                        }
                    }
                    path == "/slow-meta/meta/movie/tt0133093.json" ->
                        MockResponse().setHeadersDelay(4, TimeUnit.SECONDS).setResponseCode(500).setBody("err")
                    path == "/fast-meta/meta/movie/tt0133093.json" ->
                        MockResponse().setBody("""{"meta":{"id":"tt0133093","type":"movie","name":"The Matrix","director":null,"year":1999}}""")
                    path == "/blocked/stream/movie/tt0133093.json" ->
                        MockResponse().setResponseCode(403).setBody("Forbidden")
                    path == "/torrentio/stream/movie/tt0133093.json" ->
                        MockResponse().setBody("""{"streams":[{"name":"Torrentio 1080p","title":"Matrix.1080p","infoHash":"415597a0213d8d5e167f4007f30a9962f37c35d9","fileIdx":0}]}""")
                    path == "/html-block/stream/movie/tt0133093.json" ->
                        MockResponse().setHeader("Content-Type", "text/html; charset=utf-8").setBody("<!DOCTYPE html><html>Blocked</html>")
                    path == "/slow-stream/stream/movie/tt0133093.json" ->
                        MockResponse().setHeadersDelay(4, TimeUnit.SECONDS).setBody("""{"streams":[]}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = AppGraph.createApiHttpClient(connectTimeoutSec = 5L, readTimeoutSec = 5L)
            // Verify custom User-Agent is preserved while default requests get browser UA
            http.newCall(Request.Builder().url(server.url("/custom-ua-check")).header("User-Agent", "CustomUA/1.0").build()).execute().close()
            assertEquals("CustomUA/1.0", seenHeaders.first { it.first == "/custom-ua-check" }.second)

            val prefs = FakeSharedPreferences()
            val settings = Settings(prefs).apply { apiBase = server.url("").toString().trimEnd('/') }
            val account = Account(prefs)
            val api = StremioApi(http) { settings.apiBase }
            val repo = Repository(http, api, settings, account, ProgressStore(InMemoryProgressStorage()), streamTimeoutSec = 1L)

            // 1. Parallel meta finishes fast via FastMeta without waiting 4s for SlowMeta
            val t0 = System.nanoTime()
            val meta = repo.meta("movie", "tt0133093")
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertEquals("The Matrix", meta.name)
            assertTrue("Parallel meta took too long (${elapsedMs}ms), expected < 2000ms", elapsedMs < 2_000L)
            assertEquals(AppGraph.BROWSER_USER_AGENT, seenHeaders.first { it.first == "/fast-meta/meta/movie/tt0133093.json" }.second)

            // 2. Progressive streams delivers Torrentio via alternate IMDb ID before SlowStream times out,
            //    and records clear diagnostics for 403, HTML block, and timeout.
            val progressSnapshots = mutableListOf<Int>()
            val firstStreamAt = CopyOnWriteArrayList<Long>()
            val s0 = System.nanoTime()
            val result = repo.streamsProgressive(
                type = "movie",
                videoId = "tmdb:603",
                alternateVideoIds = listOf("tt0133093"),
            ) { partial ->
                progressSnapshots.add(partial.pendingAddonCount)
                if (partial.groups.isNotEmpty() && firstStreamAt.isEmpty()) {
                    firstStreamAt.add((System.nanoTime() - s0) / 1_000_000L)
                }
            }
            assertEquals(4, result.queriedAddonCount)
            assertEquals(1, result.groups.size)
            assertEquals("Torrentio", result.groups[0].addon.manifest.name)
            assertTrue("Expected Torrentio stream delivered before SlowStream timed out", firstStreamAt.isNotEmpty() && firstStreamAt[0] < 900L)
            assertTrue("Expected progressive callbacks", progressSnapshots.size == 4)
            val errMap = result.errors.toMap()
            assertTrue("Expected 403 diagnostic: $errMap", errMap["BlockedAddon"]?.contains("403") == true)
            assertTrue("Expected HTML block diagnostic: $errMap", errMap["HtmlBlocked"]?.contains("Blocked / non-JSON") == true)
            assertTrue("Expected timeout diagnostic: $errMap", errMap["SlowStream"]?.contains("Timed out") == true)

            // 3. Cached account addons survive api.strem.io outage
            failAddonCollection = true
            val cachedFallback = repo.addons(forceRefresh = true)
            assertEquals(6, cachedFallback.size)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun parsesConfigurableHintsConfigureUrlsDeepLinksAndReplacesSameAddonId() = runBlocking {
        // 1. behaviorHints parsing
        val configurableJson = """
            {
              "id": "com.stremio.torrentio.addon",
              "version": "0.0.14",
              "name": "Torrentio",
              "resources": ["stream"],
              "types": ["movie", "series"],
              "behaviorHints": {"configurable": true, "configurationRequired": false}
            }
        """.trimIndent()
        val manifest = io.github.stremioauto.data.Manifest.fromJsonObject(
            stremioJson.parseToJsonElement(configurableJson).jsonObject,
        )!!
        assertTrue(manifest.isConfigurable)
        assertFalse(manifest.isConfigurationRequired)

        // 2. configureUrl preserves Torrentio configuration path & query string
        assertEquals(
            "https://torrentio.strem.fun/providers=yts|sort=seeders/configure",
            AddonClient.configureUrl("https://torrentio.strem.fun/providers=yts|sort=seeders/manifest.json"),
        )
        assertEquals(
            "https://addon.example.com/configure?token=xyz",
            AddonClient.configureUrl("stremio://addon.example.com/manifest.json?token=xyz"),
        )
        assertEquals(
            "http://127.0.0.1:8080/d/configure",
            AddonClient.configureUrl("stremio://127.0.0.1:8080/d/manifest.json"),
        )

        // 3. parseInstallDeepLink handles all stremio:// install & reconfigure variants and ignores non-addon routes
        assertEquals(
            "https://torrentio.strem.fun/providers=yts/manifest.json",
            AddonClient.parseInstallDeepLink("stremio://torrentio.strem.fun/providers=yts/manifest.json"),
        )
        assertEquals(
            "https://torrentio.strem.fun/providers=yts/manifest.json",
            AddonClient.parseInstallDeepLink("stremio://torrentio.strem.fun/providers=yts/configure"),
        )
        assertEquals(
            "http://127.0.0.1:45678/d/manifest.json",
            AddonClient.parseInstallDeepLink("stremio://127.0.0.1:45678/d/manifest.json"),
        )
        assertEquals(
            "https://torrentio.strem.fun/manifest.json",
            AddonClient.parseInstallDeepLink("stremio:///addon-install/https%3A%2F%2Ftorrentio.strem.fun%2Fmanifest.json"),
        )
        assertEquals(
            "https://torrentio.strem.fun/manifest.json",
            AddonClient.parseInstallDeepLink("https://web.stremio.com/#/addons?addon=https%3A%2F%2Ftorrentio.strem.fun%2Fmanifest.json"),
        )
        assertEquals(null, AddonClient.parseInstallDeepLink("stremio:///search?search=Matrix"))
        assertEquals(null, AddonClient.parseInstallDeepLink("stremio:///detail/movie/tt0133093"))
        assertEquals(null, AddonClient.parseInstallDeepLink("https://example.com/page"))

        // 4. parseSearchBarAddonUrl distinguishes pasted addon URLs from regular search queries
        assertEquals(
            "https://torrentio.strem.fun/manifest.json",
            AddonClient.parseSearchBarAddonUrl("https://torrentio.strem.fun/configure"),
        )
        assertEquals(
            "https://torrentio.strem.fun/manifest.json",
            AddonClient.parseSearchBarAddonUrl("stremio://torrentio.strem.fun/manifest.json"),
        )
        assertEquals(null, AddonClient.parseSearchBarAddonUrl("The Matrix"))

        // 5. Reconfiguring an already-installed (account-synced) addon replaces its old URL instead of duplicating
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("").toString().trimEnd('/')
                return when (request.path) {
                    "/api/addonCollectionGet" -> MockResponse().setBody(
                        """{"result":{"addons":[{"transportUrl":"$base/old/manifest.json","manifest":{"id":"com.test.tor","version":"1.0.0","name":"Tor","resources":["stream"],"types":["movie"],"behaviorHints":{"configurable":true}}}]}}""",
                    )
                    "/old/manifest.json" -> MockResponse().setBody(
                        """{"id":"com.test.tor","version":"1.0.0","name":"Tor","resources":["stream"],"types":["movie"],"behaviorHints":{"configurable":true}}""",
                    )
                    "/newcfg/manifest.json" -> MockResponse().setBody(
                        """{"id":"com.test.tor","version":"1.1.0","name":"Tor","resources":["stream"],"types":["movie"],"behaviorHints":{"configurable":true}}""",
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = AppGraph.createApiHttpClient(connectTimeoutSec = 5L, readTimeoutSec = 5L)
            val prefs = FakeSharedPreferences()
            val base = server.url("").toString().trimEnd('/')
            val settings = Settings(prefs).apply { apiBase = base }
            val repo = Repository(http, StremioApi(http) { settings.apiBase }, settings, Account(prefs), ProgressStore(InMemoryProgressStorage()))

            val before = repo.addons(forceRefresh = true)
            assertEquals(1, before.size)
            assertEquals("$base/old/manifest.json", before[0].transportUrl)

            repo.addAddonByUrl("$base/newcfg/manifest.json")
            val after = repo.addons(forceRefresh = true)
            assertEquals("Reconfigured addon should replace previous URL with same id", 1, after.size)
            assertEquals("$base/newcfg/manifest.json", after[0].transportUrl)
            assertEquals("1.1.0", after[0].manifest.version)
        } finally {
            server.shutdown()
        }
    }
}
