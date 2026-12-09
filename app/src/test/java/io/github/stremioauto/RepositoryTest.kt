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
                          {"transportUrl":"$base/fast/manifest.json","manifest":{"id":"fast","name":"Fast","types":["movie"],"resources":["catalog","meta","stream"],"catalogs":[{"type":"movie","id":"top","name":"Top","extra":[{"name":"genre","options":["Action","Sci-Fi"]}]}]}},
                          {"transportUrl":"$base/slow/manifest.json","manifest":{"id":"slow","name":"Slow","types":["movie"],"resources":["stream"],"catalogs":[]}},
                          {"transportUrl":"$base/broken/manifest.json","manifest":{"id":"broken","name":"Broken","types":["movie"],"resources":["stream"],"catalogs":[]}}
                        ]}}
                        """.trimIndent(),
                    )
                    path == "/api/datastoreGet" -> MockResponse().setBody("""{"result":[]}""")
                    path == "/api/datastorePut" -> {
                        datastorePutBodies.add(request.body.readUtf8())
                        MockResponse().setBody("""{"result":{"success":true}}""")
                    }
                    path == "/fast/catalog/movie/top/genre=Sci-Fi.json" -> MockResponse().setBody(
                        """{"metas":[{"id":"tt_scifi","type":"movie","name":"Sci-Fi Hit","imdbRating":"8.9"}]}""",
                    )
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
        assertEquals(3, addons.size)
        val groups = repo.streams("movie", "tt1")
        assertEquals(1, groups.size)
        assertEquals("Fast", groups[0].addon.manifest.name)
        assertEquals("Fast 1080p", groups[0].streams[0].displayName)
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
