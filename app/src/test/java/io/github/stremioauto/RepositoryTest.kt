package io.github.stremioauto

import android.content.SharedPreferences
import io.github.stremioauto.data.Account
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.ApiException
import io.github.stremioauto.data.InMemoryProgressStorage
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Repository
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StremioApi
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class RepositoryTest {
    private lateinit var server: MockWebServer
    private lateinit var repo: Repository
    private lateinit var prefs: FakeSharedPreferences
    private val datastorePutBodies = mutableListOf<String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val base = server.url("/").toString().trimEnd('/')
                val path = request.path.orEmpty()
                return when {
                    path == "/api/login" -> {
                        val body = request.body.readUtf8()
                        if ("\"secret\"" in body) {
                            MockResponse().setBody("""{"result":{"authKey":"tok123","user":{"email":"u@test.com"}}}""")
                        } else {
                            MockResponse().setResponseCode(401).setBody("""{"error":{"message":"Wrong password","code":2}}""")
                        }
                    }
                    path == "/api/addonCollectionGet" -> MockResponse().setBody(
                        """
                        {"result":{"addons":[
                          {"transportUrl":"$base/fast/manifest.json","manifest":{"id":"fast","name":"Fast","types":["movie"],"resources":["catalog","meta","stream"],"catalogs":[
                            {"type":"movie","id":"top","name":"Top","extra":[{"name":"genre","options":["Action","Sci-Fi"]},{"name":"skip"}]},
                            {"type":"movie","id":"year","name":"New","extra":[{"name":"genre","options":["2026","2025","2024"],"isRequired":true},{"name":"skip"}],"extraRequired":["genre"]}
                          ]}},
                          {"transportUrl":"$base/custom/manifest.json","manifest":{"id":"custom","name":"Custom","types":["movie"],"resources":["catalog"],"catalogs":[
                            {"type":"movie","id":"picks","name":"Picks","extra":[{"name":"genre","options":["Action","Sci-Fi"]},{"name":"skip"}]}
                          ]}},
                          {"transportUrl":"$base/slow/manifest.json","manifest":{"id":"slow","name":"Slow","types":["movie"],"resources":["stream"],"catalogs":[]}},
                          {"transportUrl":"$base/broken/manifest.json","manifest":{"id":"broken","name":"Broken","types":["movie"],"resources":["stream"],"catalogs":[]}}
                        ]}}
                        """.trimIndent(),
                    )
                    // Live manifests: Custom has moved on since it was installed; Broken's URL now serves another addon
                    path == "/custom/manifest.json" -> MockResponse().setBody(
                        """{"id":"custom","version":"2.0.0","name":"Custom Live","types":["movie"],"resources":["catalog"],"catalogs":[
                            {"type":"movie","id":"picks","name":"Picks","extra":[{"name":"genre","options":["Action","Sci-Fi"]},{"name":"skip"}]}
                        ]}""",
                    )
                    path == "/broken/manifest.json" -> MockResponse().setBody(
                        """{"id":"someone.else","name":"Impostor","types":["movie"],"resources":["stream"],"catalogs":[]}""",
                    )
                    path == "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    path == "/api/datastorePut" -> {
                        datastorePutBodies.add(request.body.readUtf8())
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    path == "/fast/catalog/movie/top.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt_top1","type":"movie","name":"Low Rated","imdbRating":"6.2","releaseInfo":"2026","genres":["Action"]},
                            {"id":"tt_top2","type":"movie","name":"Unrated","imdbRating":"N/A","releaseInfo":"2026","genres":["Action"]}
                        ]}""",
                    )
                    path == "/fast/catalog/movie/top/skip=2.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt_top3","type":"movie","name":"Top Rated","imdbRating":"8.6","releaseInfo":"2026","genres":["Sci-Fi"]}
                        ]}""",
                    )
                    path == "/fast/catalog/movie/top/skip=3.json" -> MockResponse().setBody("""{"metas":[]}""")
                    path == "/fast/catalog/movie/top/genre=Sci-Fi.json" -> MockResponse().setBody(
                        """{"metas":[{"id":"tt_scifi","type":"movie","name":"Sci-Fi Hit","imdbRating":"8.9","releaseInfo":"2026","genres":["Sci-Fi"]}]}""",
                    )
                    path == "/fast/catalog/movie/year/genre=2025.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt_2025_a","type":"movie","name":"Action 2025","imdbRating":"8.1","releaseInfo":"2025","genres":["Action"]},
                            {"id":"tt_2025_s1","type":"movie","name":"Sci-Fi 2025 #1","imdbRating":"6.8","releaseInfo":"2025","genres":["Sci-Fi"]}
                        ]}""",
                    )
                    path == "/fast/catalog/movie/year/genre=2025&skip=2.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt_2025_s2","type":"movie","name":"Sci-Fi 2025 #2","imdbRating":"8.7","releaseInfo":"2025","genres":["Sci-Fi"]}
                        ]}""",
                    )
                    path == "/fast/catalog/movie/year/genre=2025&skip=3.json" -> MockResponse().setBody("""{"metas":[]}""")
                    path == "/custom/catalog/movie/picks/genre=Sci-Fi.json" -> MockResponse().setBody(
                        """{"metas":[
                            {"id":"tt_c1","type":"movie","name":"Custom 2026","releaseInfo":"2026","genres":["Sci-Fi"]},
                            {"id":"tt_c2","type":"movie","name":"Custom 2024","releaseInfo":"2024","genres":["Sci-Fi"]}
                        ]}""",
                    )
                    path == "/custom/catalog/movie/picks/genre=Sci-Fi&skip=2.json" -> MockResponse().setBody("""{"metas":[]}""")
                    path == "/fast/stream/movie/tt1.json" -> MockResponse().setBody(
                        """{"streams":[{"url":"$base/v.mp4","name":"Fast 1080p"}]}""",
                    )
                    path == "/slow/stream/movie/tt1.json" -> MockResponse()
                        .setBodyDelay(3, TimeUnit.SECONDS)
                        .setBody("""{"streams":[{"url":"$base/slow.mp4","name":"Slow"}]}""")
                    path == "/broken/stream/movie/tt1.json" -> MockResponse().setResponseCode(500).setBody("boom")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        prefs = FakeSharedPreferences()
        val settings = Settings(prefs)
        val account = Account(prefs)
        val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
        val api = StremioApi(http) { server.url("/").toString().trimEnd('/') }
        repo = Repository(http, api, settings, account, ProgressStore(InMemoryProgressStorage()), streamTimeoutSec = 1L)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun loadsDefaultAddonsAndStreamsWhenOneAddonTimesOutOrFails() = runBlocking {
        val addons = repo.addons()
        assertEquals(4, addons.size)
        val groups = repo.streams("movie", "tt1")
        assertEquals(1, groups.size)
        assertEquals("Fast", groups[0].addon.manifest.name)
        assertEquals("Fast 1080p", groups[0].streams[0].displayName)
    }

    @Test
    fun refreshesStoredManifestsFromTheirTransportUrls() = runBlocking {
        val byId = repo.addons().associateBy { it.manifest.id }
        assertEquals("Custom Live", byId.getValue("custom").manifest.name)
        assertEquals("Fast", byId.getValue("fast").manifest.name) // 404: stored copy kept
        assertEquals("Broken", byId.getValue("broken").manifest.name) // different id: stored copy kept
        assertTrue(byId.getValue("custom").transportUrl.endsWith("/custom/manifest.json"))
    }

    @Test
    fun mapsLoginErrorAndSavesSessionOnSuccess() = runBlocking {
        try {
            repo.login("u@test.com", "wrong")
            fail("Expected ApiException")
        } catch (e: ApiException) {
            assertEquals("Wrong password", e.message)
            assertEquals(2, e.code)
        }
        val ok = repo.login("u@test.com", "secret")
        assertEquals("tok123", ok.authKey)
        assertTrue(Account(prefs).isSignedIn)
    }

    @Test
    fun filtersCatalogByGenreAndTogglesLocalAndSyncedLibrary() = runBlocking {
        val cat = AddonClient.boardCatalogs(repo.addons()).first()
        assertEquals(listOf("Action", "Sci-Fi"), cat.catalog.genreOptions())

        val scifi = repo.catalogPage(cat, skip = 0, genre = "Sci-Fi")
        assertEquals(1, scifi.size)
        assertEquals("tt_scifi", scifi[0].id)

        val meta = MetaDetail(id = "tt_scifi", type = "movie", name = "Sci-Fi Hit")
        assertFalse(repo.isInLibrary(meta.id))
        assertTrue(repo.toggleLibrary(meta))
        assertTrue(repo.isInLibrary(meta.id))
        assertTrue(repo.hasLibraryItems())
        assertEquals(1, repo.library().size)

        // Signed-in toggle syncs via /api/datastorePut
        repo.login("u@test.com", "secret")
        assertFalse(repo.toggleLibrary(meta))
        assertFalse(repo.isInLibrary(meta.id))
        assertTrue(datastorePutBodies.any { "\"tt_scifi\"" in it && "\"removed\":true" in it })
    }

    @Test
    fun filteredCatalogPageHandlesYearCatalogYearPlusGenreAutoPagingAndClientFallback() = runBlocking {
        val cats = AddonClient.boardCatalogs(repo.addons())
        val topCat = cats.first { it.key == "fast:movie:top" }
        val yearCat = cats.first { it.key == "fast:movie:year" }
        val customCat = cats.first { it.key == "custom:movie:picks" }

        // 1. Per-year catalog: year only returns first raw page
        val yearOnly = repo.filteredCatalogPage(yearCat, genre = null, year = "2025", rawSkip = 0)
        assertEquals(listOf("tt_2025_a", "tt_2025_s1"), yearOnly.items.map { it.id })
        assertEquals(2, yearOnly.nextRawSkip)

        // 2. Per-year catalog: Year + Genre auto-pages across raw skips to gather Sci-Fi matches
        val yearPlusGenre = repo.filteredCatalogPage(yearCat, genre = "Sci-Fi", year = "2025", rawSkip = 0, targetCount = 5)
        assertEquals(listOf("tt_2025_s1", "tt_2025_s2"), yearPlusGenre.items.map { it.id })
        assertEquals(3, yearPlusGenre.nextRawSkip)
        assertFalse(yearPlusGenre.hasMore)

        // 3. Standard catalog with sibling year catalog delegates Year + Genre cleanly
        val topYearGenre = repo.filteredCatalogPage(topCat, genre = "Sci-Fi", year = "2025", rawSkip = 0, targetCount = 5)
        assertEquals(listOf("tt_2025_s1", "tt_2025_s2"), topYearGenre.items.map { it.id })

        // 4. Custom addon without sibling year catalog filters client-side by year
        val customYearGenre = repo.filteredCatalogPage(customCat, genre = "Sci-Fi", year = "2024", rawSkip = 0, targetCount = 5)
        assertEquals(listOf("tt_c2"), customYearGenre.items.map { it.id })
        assertFalse(customYearGenre.hasMore)
    }

    @Test
    fun filteredCatalogPageFiltersByMinRatingAndCombinesWithGenreAndYear() = runBlocking {
        val cats = AddonClient.boardCatalogs(repo.addons())
        val topCat = cats.first { it.key == "fast:movie:top" }
        val yearCat = cats.first { it.key == "fast:movie:year" }

        // Rating alone auto-pages past low-rated / N/A items to gather 8.0+ matches
        val topRated = repo.filteredCatalogPage(topCat, minRating = 8.0, rawSkip = 0, targetCount = 5)
        assertEquals(listOf("tt_top3"), topRated.items.map { it.id })
        assertFalse(topRated.hasMore)
        assertEquals("8.6", repo.cachedRating("tt_top3"))
        assertNull(repo.cachedRating("tt_top2"))

        // Year + Genre + Rating filters out 6.8 Sci-Fi item and keeps 8.7 Sci-Fi item
        val yearGenreRating = repo.filteredCatalogPage(
            catalog = yearCat,
            genre = "Sci-Fi",
            year = "2025",
            minRating = 8.0,
            rawSkip = 0,
            targetCount = 5,
        )
        assertEquals(listOf("tt_2025_s2"), yearGenreRating.items.map { it.id })

        // Standard catalog with Year + Genre + Rating delegates cleanly to sibling year catalog
        val topYearGenreRating = repo.filteredCatalogPage(
            catalog = topCat,
            genre = "Sci-Fi",
            year = "2025",
            minRating = 8.0,
            rawSkip = 0,
            targetCount = 5,
        )
        assertEquals(listOf("tt_2025_s2"), topYearGenreRating.items.map { it.id })
    }
}

class FakeSharedPreferences : SharedPreferences {
    private val map = linkedMapOf<String, Any?>()
    private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = map.toMutableMap()
    override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (map[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
    override fun contains(key: String?): Boolean = map.containsKey(key)
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.add(l) }
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) { listeners.remove(l) }

    inner class Editor : SharedPreferences.Editor {
        private val pending = linkedMapOf<String, Any?>()
        private val removed = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }
        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
        override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) removed.add(key) }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean { apply(); return true }
        override fun apply() {
            if (clearAll) map.clear()
            removed.forEach { map.remove(it) }
            pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            (removed + pending.keys).forEach { k -> listeners.forEach { it.onSharedPreferenceChanged(this@FakeSharedPreferences, k) } }
        }
    }
}
