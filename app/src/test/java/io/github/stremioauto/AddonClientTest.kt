package io.github.stremioauto

import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.AddonDescriptor
import io.github.stremioauto.data.stremioJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonClientTest {
    private fun addon(manifestJson: String, url: String = "https://addon.example.com/manifest.json"): AddonDescriptor =
        AddonDescriptor(transportUrl = url, manifest = stremioJson.decodeFromString(manifestJson))

    @Test
    fun buildsUrlsAndEncodesExtras() {
        val a = addon("""{"id":"a","name":"A"}""", "https://v3-cinemeta.strem.io/manifest.json")
        assertEquals("https://v3-cinemeta.strem.io", AddonClient.baseUrl(a.transportUrl))
        assertEquals("https://v3-cinemeta.strem.io/catalog/movie/top.json", AddonClient.catalogUrl(a, "movie", "top"))
        assertEquals(
            "https://v3-cinemeta.strem.io/catalog/movie/top/search=star%20wars&skip=20.json",
            AddonClient.catalogUrl(a, "movie", "top", listOf("search" to "star wars", "skip" to "20")),
        )
        assertEquals(
            "https://v3-cinemeta.strem.io/meta/series/tt0944947.json",
            AddonClient.metaUrl(a, "series", "tt0944947"),
        )
        assertEquals(
            "https://v3-cinemeta.strem.io/stream/series/tt0944947%3A1%3A2.json",
            AddonClient.streamUrl(a, "series", "tt0944947:1:2"),
        )
        assertEquals(
            "https://v3-cinemeta.strem.io/subtitles/movie/tt1234567.json",
            AddonClient.subtitlesUrl(a, "movie", "tt1234567"),
        )
    }

    @Test
    fun resourceSupportMatrixHandlesStringsAndObjects() {
        val a = addon(
            """
            {
              "id": "mixed",
              "name": "Mixed",
              "types": ["movie", "series"],
              "idPrefixes": ["tt"],
              "resources": [
                "meta",
                {"name": "stream", "types": ["movie"], "idPrefixes": ["tt", "kitsu:"]},
                {"name": "subtitles", "types": ["movie", "series"], "idPrefixes": null}
              ]
            }
            """.trimIndent(),
        )
        assertTrue(AddonClient.supports(a, "meta", "movie", "tt123"))
        assertTrue(AddonClient.supports(a, "meta", "series", "tt123:1:1"))
        assertFalse(AddonClient.supports(a, "meta", "movie", "kitsu:1"))
        assertFalse(AddonClient.supports(a, "meta", "anime", "tt123"))

        assertTrue(AddonClient.supports(a, "stream", "movie", "tt123"))
        assertTrue(AddonClient.supports(a, "stream", "movie", "kitsu:42"))
        assertFalse(AddonClient.supports(a, "stream", "series", "tt123:1:1"))

        assertTrue(AddonClient.supports(a, "subtitles", "series", "anything"))
        assertFalse(AddonClient.supports(a, "catalog", "movie", "tt123"))
    }

    @Test
    fun selectsBoardAndSearchCatalogsIncludingLegacyExtras() {
        val a = addon(
            """
            {
              "id": "cat",
              "name": "Catalogs",
              "catalogs": [
                {"type": "movie", "id": "top", "name": "Popular", "extra": [{"name": "search", "isRequired": false}, {"name": "skip"}]},
                {"type": "movie", "id": "searchOnly", "name": "Search", "extra": [{"name": "search", "isRequired": true}]},
                {"type": "series", "id": "legacyReq", "name": "Legacy", "extraRequired": ["search"], "extraSupported": ["search"]},
                {"type": "series", "id": "legacyBoard", "name": "Shows", "extraSupported": ["search", "skip"]}
              ]
            }
            """.trimIndent(),
        )
        val board = AddonClient.boardCatalogs(listOf(a))
        assertEquals(listOf("cat:movie:top", "cat:series:legacyBoard"), board.map { it.key })
        assertEquals("Popular · Movie", board[0].label)

        val search = AddonClient.searchCatalogs(listOf(a))
        assertEquals(
            listOf("cat:movie:top", "cat:movie:searchOnly", "cat:series:legacyReq", "cat:series:legacyBoard"),
            search.map { it.key },
        )
    }

    @Test
    fun includesRequiredGenreYearCatalogsAndResolvesYearAndGenreHelpers() {
        val cinemeta = addon(
            """
            {
              "id": "com.linvo.cinemeta",
              "name": "Cinemeta",
              "catalogs": [
                {"type": "movie", "id": "top", "name": "Popular", "extra": [{"name": "genre", "options": ["Action", "Sci-Fi", "Drama"]}, {"name": "skip"}]},
                {"type": "movie", "id": "year", "name": "New", "extra": [{"name": "genre", "options": ["2026", "2025", "2024"], "isRequired": true}, {"name": "skip"}], "extraRequired": ["genre"]},
                {"type": "series", "id": "year", "name": "New", "extra": [{"name": "genre", "options": ["2026", "2025"], "isRequired": true}], "extraRequired": ["genre"]},
                {"type": "series", "id": "last-videos", "name": "Last videos", "extra": [{"name": "lastVideosIds", "isRequired": true}]}
              ]
            }
            """.trimIndent(),
        )
        val board = AddonClient.boardCatalogs(listOf(cinemeta))
        assertEquals(
            listOf("com.linvo.cinemeta:movie:top", "com.linvo.cinemeta:movie:year", "com.linvo.cinemeta:series:year"),
            board.map { it.key },
        )
        assertEquals("New by Year · Movie", board[1].label)
        assertEquals("New by Year · Series", board[2].label)
        assertTrue(board[1].catalog.isYearCatalog())
        assertFalse(board[0].catalog.isYearCatalog())
        assertEquals(listOf("2026", "2025", "2024"), board[1].catalog.yearOptions())
        assertTrue(board[1].catalog.pureGenreOptions().isEmpty())

        val yearRef = AddonClient.sameAddonYearCatalog(listOf(cinemeta), "com.linvo.cinemeta", "movie")
        assertEquals("com.linvo.cinemeta:movie:year", yearRef?.key)
        assertEquals(listOf("Action", "Sci-Fi", "Drama"), AddonClient.genreOptionsForType(listOf(cinemeta), "com.linvo.cinemeta", "movie"))
    }
}
