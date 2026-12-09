package io.github.stremioauto

import io.github.stremioauto.data.Account
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.InMemoryProgressStorage
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Repository
import io.github.stremioauto.data.Settings
import io.github.stremioauto.data.StremioApi
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class LiveApiJvmTest {
    @Test
    fun realStremioApiAndCinemetaBoardAndMetaWork() = runBlocking {
        assumeTrue("Skipped unless -Dlive=1 is passed", System.getProperty("live") == "1")

        val prefs = FakeSharedPreferences()
        val settings = Settings(prefs)
        val account = Account(prefs)
        val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val api = StremioApi(http) { Settings.DEFAULT_API_BASE }
        val repo = Repository(http, api, settings, account, ProgressStore(InMemoryProgressStorage()))

        val addons = repo.addons()
        assertTrue("Expected Cinemeta in default addons: ${addons.map { it.manifest.id }}", addons.any { it.manifest.id == "com.linvo.cinemeta" })

        val movieTop = AddonClient.boardCatalogs(addons).first {
            it.addon.manifest.id == "com.linvo.cinemeta" && it.catalog.type == "movie" && it.catalog.id == "top"
        }
        val metas = repo.catalogPage(movieTop, skip = 0)
        assertTrue("Expected >= 10 movies in Cinemeta top, got ${metas.size}", metas.size >= 10)
        assertTrue(metas.all { it.id.isNotBlank() && it.name.isNotBlank() })

        val movieDetail = repo.meta("movie", metas.first().id)
        assertTrue("Expected non-blank movie name", movieDetail.name.isNotBlank())

        val seriesDetail = repo.meta("series", "tt0944947")
        assertTrue("Expected >= 50 episodes for tt0944947, got ${seriesDetail.videos.size}", seriesDetail.videos.size >= 50)
        val seasons = seriesDetail.seasons()
        assertTrue("Expected multiple seasons", seasons.size >= 8)
        if (0 in seasons) {
            assertEquals("Expected season 0 (Specials) last", 0, seasons.last())
        }
    }
}
