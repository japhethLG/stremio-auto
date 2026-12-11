package io.github.stremioauto

import io.github.stremioauto.data.AddonDescriptor
import io.github.stremioauto.data.AddonStreams
import io.github.stremioauto.data.Manifest
import io.github.stremioauto.data.MetaPreview
import io.github.stremioauto.data.MetaResponse
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamResolver
import io.github.stremioauto.data.formatRatingValue
import io.github.stremioauto.data.parseRatingValue
import io.github.stremioauto.data.stremioJson
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsAndResolverTest {
    @Test
    fun parsesCinemetaSeriesWithSeasonZeroLast() {
        val raw = """
            {
              "meta": {
                "id": "tt2000001",
                "type": "series",
                "name": "Example Show",
                "releaseInfo": "2020-2024",
                "imdbRating": "8.7",
                "genres": ["Sci-Fi", "Drama"],
                "videos": [
                  {"id": "tt2000001:0:1", "title": "Pilot Special", "season": 0, "number": 1},
                  {"id": "tt2000001:2:1", "name": "Season Two Opener", "season": 2, "episode": 1},
                  {"id": "tt2000001:1:2", "title": "Second Ep", "season": 1, "episode": 2},
                  {"id": "tt2000001:1:1", "name": "First Ep", "season": 1, "number": 1}
                ]
              }
            }
        """.trimIndent()
        val meta = stremioJson.decodeFromString<MetaResponse>(raw).meta!!
        assertEquals(listOf(1, 2, 0), meta.seasons())
        assertEquals(listOf("tt2000001:1:1", "tt2000001:1:2"), meta.episodesForSeason(1).map { it.id })
        assertEquals("First Ep", meta.episodesForSeason(1)[0].displayTitle)
        assertEquals("Second Ep", meta.episodesForSeason(1)[1].displayTitle)
        assertEquals("tt2000001:2:1", meta.nextVideoAfter("tt2000001:1:2")?.id)
        assertEquals("tt2000001:0:1", meta.nextVideoAfter("tt2000001:2:1")?.id)
        assertNull(meta.nextVideoAfter("tt2000001:0:1"))
    }

    private fun stream(json: String): StreamItem =
        StreamItem.fromJsonObject(stremioJson.parseToJsonElement(json).jsonObject)

    @Test
    fun resolvesDirectHlsTorrentProxyAndDropsExternal() {
        val direct = StreamResolver.resolve(
            stream("""{"url":"https://cdn.example.com/video.mp4","name":"Direct"}"""),
            "http://127.0.0.1:11470",
        )!!
        assertEquals("https://cdn.example.com/video.mp4", direct.url)
        assertFalse(direct.needsServer)
        assertNull(direct.mimeTypeHint)

        val hls = StreamResolver.resolve(
            stream("""{"url":"https://cdn.example.com/live/master.m3u8?tok=1","behaviorHints":{"proxyHeaders":{"request":{"X-Test":"1","User-Agent":"UA"}}}}"""),
            "http://127.0.0.1:11470",
        )!!
        assertEquals("application/x-mpegURL", hls.mimeTypeHint)
        assertEquals(mapOf("X-Test" to "1", "User-Agent" to "UA"), hls.headers)

        val torrentWithIdx = StreamResolver.resolve(
            stream("""{"infoHash":"abcdef123456","fileIdx":2,"sources":["tracker:udp://t1.org:80","dht:deadbeef","tracker:http://t2.org/ann"]}"""),
            "http://127.0.0.1:11470/",
        )!!
        assertTrue(torrentWithIdx.needsServer)
        assertTrue(torrentWithIdx.url.startsWith("http://127.0.0.1:11470/abcdef123456/2?"))
        assertTrue(torrentWithIdx.url.contains("tr=tracker%3Audp%3A%2F%2Ft1.org%3A80"))
        assertTrue(torrentWithIdx.url.contains("tr=tracker%3Ahttp%3A%2F%2Ft2.org%2Fann"))
        assertFalse(torrentWithIdx.url.contains("dht"))

        val torrentNoIdx = StreamResolver.resolve(
            stream("""{"infoHash":"001122"}"""),
            "http://192.168.1.5:11470",
        )!!
        assertEquals("http://192.168.1.5:11470/001122/-1", torrentNoIdx.url)

        assertNull(StreamResolver.resolve(stream("""{"ytId":"dQw4w9WgXcQ"}"""), "http://127.0.0.1:11470"))
        assertNull(StreamResolver.resolve(stream("""{"externalUrl":"https://netflix.com/watch/1"}"""), "http://127.0.0.1:11470"))
    }

    @Test
    fun picksNextStreamByBingeGroupThenAddonThenFirst() {
        val addonA = AddonDescriptor("https://a/manifest.json", Manifest(id = "a", name = "A"))
        val addonB = AddonDescriptor("https://b/manifest.json", Manifest(id = "b", name = "B"))
        val gA = AddonStreams(
            addonA,
            listOf(
                stream("""{"url":"https://a/1.mp4","name":"A1","behaviorHints":{"bingeGroup":"g-720"}}"""),
                stream("""{"url":"https://a/2.mp4","name":"A2","behaviorHints":{"bingeGroup":"g-1080"}}"""),
            ),
        )
        val gB = AddonStreams(
            addonB,
            listOf(stream("""{"url":"https://b/1.mp4","name":"B1","behaviorHints":{"bingeGroup":"b-4k"}}""")),
        )

        val matched = StreamResolver.pickNextStream(listOf(gA, gB), "g-1080", "b")
        assertNotNull(matched)
        assertEquals("A2", matched!!.second.displayName)

        val sameAddon = StreamResolver.pickNextStream(listOf(gA, gB), "missing", "b")
        assertEquals("B1", sameAddon!!.second.displayName)

        val fallback = StreamResolver.pickNextStream(listOf(gA, gB), "missing", "other")
        assertEquals("A1", fallback!!.second.displayName)
    }

    @Test
    fun metaPreviewParsesGenresReleasedAndMatchesYearsIncludingRanges() {
        val movie = MetaPreview.fromJsonObject(
            stremioJson.parseToJsonElement(
                """{"id":"tt1","type":"movie","name":"Dune","releaseInfo":"2024","genres":["Action","Sci-Fi"],"released":"2024-03-01T00:00:00.000Z"}""",
            ).jsonObject,
        )!!
        assertEquals(listOf("Action", "Sci-Fi"), movie.genres)
        assertEquals(2024, movie.releaseYear())
        assertTrue(movie.matchesYear(2024))
        assertFalse(movie.matchesYear(2025))
        assertTrue(movie.matchesGenre("sci-fi"))
        assertFalse(movie.matchesGenre("Comedy"))

        val rangeSeries = MetaPreview.fromJsonObject(
            stremioJson.parseToJsonElement(
                """{"id":"tt2","type":"series","name":"Show","releaseInfo":"2019-2024","genre":["Drama"]}""",
            ).jsonObject,
        )!!
        assertTrue(rangeSeries.matchesYear(2019))
        assertTrue(rangeSeries.matchesYear(2022))
        assertTrue(rangeSeries.matchesYear(2024))
        assertFalse(rangeSeries.matchesYear(2025))

        val ongoingSeries = MetaPreview.fromJsonObject(
            stremioJson.parseToJsonElement(
                """{"id":"tt3","type":"series","name":"Ongoing","releaseInfo":"2022-"}""",
            ).jsonObject,
        )!!
        assertTrue(ongoingSeries.matchesYear(2022))
        assertTrue(ongoingSeries.matchesYear(2026))
        assertFalse(ongoingSeries.matchesYear(2021))
    }

    @Test
    fun parsesFormatsAndMatchesRatings() {
        assertEquals(8.5, parseRatingValue("8.5")!!, 0.001)
        assertEquals(8.0, parseRatingValue("8")!!, 0.001)
        assertEquals(7.6, parseRatingValue("7.6/10")!!, 0.001)
        assertNull(parseRatingValue(null))
        assertNull(parseRatingValue(""))
        assertNull(parseRatingValue("N/A"))
        assertNull(parseRatingValue("0"))
        assertNull(parseRatingValue("0.0"))
        assertNull(parseRatingValue("11.0"))

        assertEquals("8.5", formatRatingValue("8.5"))
        assertEquals("8.0", formatRatingValue("8"))
        assertEquals("7.6", formatRatingValue("7.64"))
        assertNull(formatRatingValue("N/A"))

        val fallbackRated = MetaPreview.fromJsonObject(
            stremioJson.parseToJsonElement(
                """{"id":"tt9","type":"movie","name":"Rated via rating key","rating":8.3}""",
            ).jsonObject,
        )!!
        assertEquals("8.3", fallbackRated.formattedRating())
        assertTrue(fallbackRated.matchesMinRating(8.0))
        assertTrue(fallbackRated.matchesMinRating(8.3))
        assertFalse(fallbackRated.matchesMinRating(8.5))

        val unrated = MetaPreview(id = "tt0", type = "movie", name = "Unrated", imdbRating = "N/A")
        assertNull(unrated.formattedRating())
        assertFalse(unrated.matchesMinRating(5.0))
    }
}
