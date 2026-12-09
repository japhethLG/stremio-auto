package io.github.stremioauto.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

val stremioJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
}

@Serializable
data class AddonDescriptor(
    val transportUrl: String,
    val manifest: Manifest,
    val flags: JsonObject? = null,
)

@Serializable
data class Manifest(
    val id: String,
    val version: String = "",
    val name: String,
    val description: String = "",
    val resources: List<JsonElement> = emptyList(),
    val types: List<String> = emptyList(),
    val catalogs: List<CatalogDescriptor> = emptyList(),
    val idPrefixes: List<String>? = null,
) {
    fun parsedResources(): List<ResourceDescriptor> = resources.mapNotNull { el ->
        when (el) {
            is JsonPrimitive -> el.contentOrNull?.let { name ->
                ResourceDescriptor(name = name, types = types.ifEmpty { null }, idPrefixes = idPrefixes)
            }
            is JsonObject -> {
                val name = (el["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val resTypes = el["types"]?.let { t ->
                    (t as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                } ?: types.ifEmpty { null }
                val resPrefixes = if (el.containsKey("idPrefixes")) {
                    (el["idPrefixes"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                } else {
                    idPrefixes
                }
                ResourceDescriptor(name = name, types = resTypes, idPrefixes = resPrefixes)
            }
            else -> null
        }
    }
}

data class ResourceDescriptor(
    val name: String,
    val types: List<String>?,
    val idPrefixes: List<String>?,
)

@Serializable
data class CatalogExtra(
    val name: String,
    val isRequired: Boolean = false,
    val options: List<String>? = null,
)

@Serializable
data class CatalogDescriptor(
    val type: String,
    val id: String,
    val name: String? = null,
    val extra: List<CatalogExtra>? = null,
    val extraRequired: List<String>? = null,
    val extraSupported: List<String>? = null,
) {
    fun requiredExtras(): Set<String> {
        val fromExtra = extra?.filter { it.isRequired }?.map { it.name }.orEmpty()
        val fromLegacy = extraRequired.orEmpty()
        return (fromExtra + fromLegacy).toSet()
    }

    fun supportedExtras(): Set<String> {
        val fromExtra = extra?.map { it.name }.orEmpty()
        val fromLegacy = extraSupported.orEmpty() + extraRequired.orEmpty()
        return (fromExtra + fromLegacy).toSet()
    }

    fun hasRequiredExtras(): Boolean = requiredExtras().isNotEmpty()

    fun supportsSearch(): Boolean = "search" in supportedExtras()

    fun genreOptions(): List<String> =
        extra?.firstOrNull { it.name.equals("genre", ignoreCase = true) }?.options.orEmpty()

    fun displayTitle(): String {
        val base = name?.takeIf { it.isNotBlank() } ?: id
        val prettyType = type.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        return "$base · $prettyType"
    }
}

data class CatalogRef(
    val addon: AddonDescriptor,
    val catalog: CatalogDescriptor,
) {
    val key: String get() = "${addon.manifest.id}:${catalog.type}:${catalog.id}"
    val label: String get() = catalog.displayTitle()
}

@Serializable
data class CatalogResponse(
    val metas: List<JsonElement> = emptyList(),
) {
    fun parsedMetas(): List<MetaPreview> = metas.mapNotNull { el ->
        runCatching { stremioJson.decodeFromJsonElement<MetaPreview>(el) }.getOrNull()
    }
}

@Serializable
data class MetaPreview(
    val id: String,
    val type: String,
    val name: String = "",
    val poster: String? = null,
    val posterShape: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
)

@Serializable
data class MetaResponse(
    val meta: MetaDetail? = null,
)

@Serializable
data class MetaDetail(
    val id: String,
    val type: String,
    val name: String = "",
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val description: String? = null,
    val releaseInfo: String? = null,
    val year: String? = null,
    val imdbRating: String? = null,
    val runtime: String? = null,
    val genres: List<String> = emptyList(),
    val genre: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val director: List<String> = emptyList(),
    val writer: List<String> = emptyList(),
    val country: String? = null,
    val awards: String? = null,
    val videos: List<Video> = emptyList(),
) {
    val allGenres: List<String> get() = genres.ifEmpty { genre }
    val displayReleaseInfo: String?
        get() = releaseInfo?.takeIf { it.isNotBlank() } ?: year?.takeIf { it.isNotBlank() }
    /** Distinct season numbers sorted ascending, with season 0 (Specials) always last. */
    fun seasons(): List<Int> = videos
        .map { it.seasonNumber }
        .distinct()
        .sortedWith(compareBy<Int> { it == 0 }.thenBy { it })

    fun episodesForSeason(season: Int): List<Video> = videos
        .filter { it.seasonNumber == season }
        .sortedBy { it.episodeNumber }

    fun orderedVideos(): List<Video> = seasons().flatMap { episodesForSeason(it) }

    fun nextVideoAfter(videoId: String): Video? {
        val ordered = orderedVideos()
        val idx = ordered.indexOfFirst { it.id == videoId }
        if (idx < 0 || idx + 1 >= ordered.size) return null
        return ordered[idx + 1]
    }
}

@Serializable
data class Video(
    val id: String,
    val name: String? = null,
    val title: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    val number: Int? = null,
    val released: String? = null,
    val thumbnail: String? = null,
    val overview: String? = null,
    val description: String? = null,
) {
    val displayTitle: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: title?.takeIf { it.isNotBlank() }
            ?: id

    val displayOverview: String?
        get() = overview?.takeIf { it.isNotBlank() } ?: description?.takeIf { it.isNotBlank() }

    val displayAirDate: String?
        get() = released?.take(10)?.takeIf { it.length == 10 }

    val episodeNumber: Int get() = episode ?: number ?: 0

    val seasonNumber: Int get() = season ?: 1

    fun shortCode(): String = if (seasonNumber == 0) "S0E$episodeNumber" else "S${seasonNumber}E$episodeNumber"

    fun fullLabel(): String {
        val code = shortCode()
        return if (displayTitle != id && displayTitle.isNotBlank()) "$code · $displayTitle" else code
    }
}

@Serializable
data class ProxyHeaders(
    val request: Map<String, String>? = null,
    val response: Map<String, String>? = null,
)

@Serializable
data class BehaviorHints(
    val bingeGroup: String? = null,
    val notWebReady: Boolean = false,
    val filename: String? = null,
    val proxyHeaders: ProxyHeaders? = null,
)

data class StreamItem(
    val raw: JsonObject,
    val url: String? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String> = emptyList(),
    val ytId: String? = null,
    val externalUrl: String? = null,
    val name: String? = null,
    val title: String? = null,
    val description: String? = null,
    val behaviorHints: BehaviorHints? = null,
) {
    val displayName: String get() = name?.takeIf { it.isNotBlank() } ?: "Stream"
    val displayDetail: String
        get() = title?.takeIf { it.isNotBlank() }
            ?: description?.takeIf { it.isNotBlank() }
            ?: behaviorHints?.filename
            ?: ""

    val isTorrent: Boolean get() = url.isNullOrBlank() && !infoHash.isNullOrBlank()
    val isUnsupportedExternal: Boolean get() = url.isNullOrBlank() && infoHash.isNullOrBlank() && (!ytId.isNullOrBlank() || !externalUrl.isNullOrBlank())

    fun rawJsonString(): String = raw.toString()

    companion object {
        fun fromJsonObject(obj: JsonObject): StreamItem {
            fun str(key: String): String? = (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val hints = obj["behaviorHints"]?.let {
                runCatching { stremioJson.decodeFromJsonElement<BehaviorHints>(it) }.getOrNull()
            }
            val srcs = (obj["sources"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull
            }.orEmpty()
            return StreamItem(
                raw = obj,
                url = str("url"),
                infoHash = str("infoHash"),
                fileIdx = (obj["fileIdx"] as? JsonPrimitive)?.intOrNull,
                sources = srcs,
                ytId = str("ytId"),
                externalUrl = str("externalUrl"),
                name = str("name"),
                title = str("title"),
                description = str("description"),
                behaviorHints = hints,
            )
        }

        fun fromRawJson(raw: String): StreamItem? = runCatching {
            fromJsonObject(stremioJson.parseToJsonElement(raw).jsonObject)
        }.getOrNull()
    }
}

@Serializable
data class StreamResponseRaw(
    val streams: List<JsonElement> = emptyList(),
) {
    fun parsedObjects(): List<JsonObject> = streams.mapNotNull { it as? JsonObject }
}

data class AddonStreams(
    val addon: AddonDescriptor,
    val streams: List<StreamItem>,
)

@Serializable
data class SubtitleItem(
    val id: String = "",
    val url: String = "",
    val lang: String = "",
    val addonName: String = "",
)

@Serializable
data class SubtitlesResponse(
    val subtitles: List<JsonElement> = emptyList(),
) {
    fun parsedSubtitles(): List<SubtitleItem> = subtitles.mapNotNull { el ->
        runCatching { stremioJson.decodeFromJsonElement<SubtitleItem>(el) }.getOrNull()
    }
}

@Serializable
data class LibraryState(
    val timeOffset: Long = 0L,
    val duration: Long = 0L,
    @SerialName("video_id") val videoId: String? = null,
    val lastWatched: String? = null,
)

@Serializable
data class LibraryItem(
    @SerialName("_id") val id: String,
    val name: String = "",
    val type: String = "",
    val poster: String? = null,
    val removed: Boolean = false,
    val temp: Boolean = false,
    @SerialName("_mtime") val mtime: String? = null,
    val state: LibraryState? = null,
)

@Serializable
data class ContinueWatchingEntry(
    val videoId: String,
    val metaId: String,
    val type: String,
    val name: String,
    val poster: String? = null,
    val episodeLabel: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val updatedAt: Long = 0L,
    val streamJson: String? = null,
    val addonName: String? = null,
    val fromAccount: Boolean = false,
)
