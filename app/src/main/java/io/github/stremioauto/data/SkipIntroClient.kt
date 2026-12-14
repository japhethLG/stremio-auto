package io.github.stremioauto.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class SkipSegment(
    val type: String,
    val label: String,
    val startMs: Long,
    val endMs: Long,
) {
    /** Only verified intro/recap segments auto-skip hands-free; credits stay manual so post-credits scenes aren't missed. */
    val isAutoSkippable: Boolean
        get() = type.lowercase() in AUTO_SKIP_TYPES

    companion object {
        private val AUTO_SKIP_TYPES = setOf("intro", "recap", "op", "mixed-op")
    }
}

/**
 * Zero-account intro/recap/credits timestamp lookup using public IntroDB (IMDb TV series)
 * and AniSkip (MAL anime) APIs. Always fails silently to `emptyList()` so playback is never delayed.
 */
class SkipIntroClient(
    http: OkHttpClient,
    private val introDbBase: String = "https://api.introdb.app",
    private val aniSkipBase: String = "https://api.aniskip.com",
) {
    private val fastHttp: OkHttpClient = http.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    suspend fun fetchSegments(metaId: String, videoId: String): List<SkipSegment> = withContext(Dispatchers.IO) {
        val parts = videoId.split(':')
        if (parts.size < 2) return@withContext emptyList()

        // Anime MAL format: mal:<id>:<ep>
        if (parts[0].equals("mal", ignoreCase = true) && parts.size >= 3) {
            val malId = parts[1].toLongOrNull() ?: return@withContext emptyList()
            val ep = parts[2].toIntOrNull() ?: return@withContext emptyList()
            return@withContext fetchAniSkip(malId, ep)
        }

        // IMDb series format: tt1234567:<season>:<episode>
        val imdbId = parts[0].takeIf { it.startsWith("tt") }
            ?: metaId.takeIf { it.startsWith("tt") }
            ?: return@withContext emptyList()
        if (parts.size < 3) return@withContext emptyList()
        val season = parts[1].toIntOrNull() ?: return@withContext emptyList()
        val episode = parts[2].toIntOrNull() ?: return@withContext emptyList()
        if (season <= 0 || episode <= 0) return@withContext emptyList()

        fetchIntroDb(imdbId, season, episode)
    }

    private fun fetchIntroDb(imdbId: String, season: Int, episode: Int): List<SkipSegment> {
        val url = "${introDbBase.trimEnd('/')}/segments?imdb_id=$imdbId&season=$season&episode=$episode"
        return runCatching {
            val req = Request.Builder().url(url).get().build()
            fastHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) return emptyList()
                parseIntroDbJson(text)
            }
        }.getOrDefault(emptyList())
    }

    private fun fetchAniSkip(malId: Long, episode: Int): List<SkipSegment> {
        val url = "${aniSkipBase.trimEnd('/')}/v2/skip-times/$malId/$episode?types[]=op&types[]=ed&types[]=recap"
        return runCatching {
            val req = Request.Builder().url(url).get().build()
            fastHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) return emptyList()
                parseAniSkipJson(text)
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        internal fun parseIntroDbJson(raw: String): List<SkipSegment> {
            val root = runCatching { stremioJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
            val out = mutableListOf<SkipSegment>()
            fun parseOne(key: String, label: String) {
                val obj = root[key] as? JsonObject ?: return
                val startMs = obj["start_ms"]?.jsonPrimitive?.longOrNull
                    ?: obj["start_sec"]?.jsonPrimitive?.doubleOrNull?.let { (it * 1000.0).toLong() }
                    ?: return
                val endMs = obj["end_ms"]?.jsonPrimitive?.longOrNull
                    ?: obj["end_sec"]?.jsonPrimitive?.doubleOrNull?.let { (it * 1000.0).toLong() }
                    ?: return
                if (endMs > startMs + 2_000L) {
                    out.add(SkipSegment(type = key, label = label, startMs = startMs.coerceAtLeast(0L), endMs = endMs))
                }
            }
            parseOne("recap", "Recap")
            parseOne("intro", "Intro")
            parseOne("outro", "Credits")
            return out.sortedBy { it.startMs }
        }

        internal fun parseAniSkipJson(raw: String): List<SkipSegment> {
            val root = runCatching { stremioJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyList()
            val results = root["results"] as? JsonArray ?: return emptyList()
            val out = mutableListOf<SkipSegment>()
            for (el in results) {
                val obj = el as? JsonObject ?: continue
                val type = obj["skipType"]?.jsonPrimitive?.content?.lowercase() ?: continue
                val interval = obj["interval"] as? JsonObject ?: continue
                val startSec = interval["startTime"]?.jsonPrimitive?.doubleOrNull ?: continue
                val endSec = interval["endTime"]?.jsonPrimitive?.doubleOrNull ?: continue
                val startMs = (startSec * 1000.0).toLong().coerceAtLeast(0L)
                val endMs = (endSec * 1000.0).toLong()
                if (endMs <= startMs + 2_000L) continue
                val label = when (type) {
                    "op", "mixed-op" -> "Intro"
                    "ed", "mixed-ed" -> "Credits"
                    "recap" -> "Recap"
                    else -> "Segment"
                }
                out.add(SkipSegment(type = type, label = label, startMs = startMs, endMs = endMs))
            }
            return out.sortedBy { it.startMs }
        }
    }
}
