package io.github.stremioauto.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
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

internal fun JsonElement?.asCleanString(): String? {
    val prim = this as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    return prim.contentOrNull?.takeIf { it.isNotBlank() }
}

internal fun JsonElement?.asCleanInt(): Int? {
    val prim = this as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    prim.intOrNull?.let { return it }
    prim.doubleOrNull?.let { d ->
        if (d.isFinite() && d == d.toInt().toDouble()) return d.toInt()
    }
    val text = prim.contentOrNull?.trim() ?: return null
    return text.toIntOrNull()
}

internal fun JsonElement?.asCleanBoolean(default: Boolean = false): Boolean {
    val prim = this as? JsonPrimitive ?: return default
    if (prim is JsonNull) return default
    prim.booleanOrNull?.let { return it }
    return when (prim.contentOrNull?.trim()?.lowercase()) {
        "true", "1", "yes" -> true
        "false", "0", "no" -> false
        else -> default
    }
}

internal fun JsonElement?.asStringList(): List<String> = when (this) {
    is JsonArray -> mapNotNull { it.asCleanString() }
    is JsonPrimitive -> listOfNotNull(this.asCleanString())
    else -> emptyList()
}

@Serializable
data class AddonDescriptor(
    val transportUrl: String,
    val manifest: Manifest,
    val flags: JsonObject? = null,
) {
    companion object {
        fun fromJsonObject(obj: JsonObject): AddonDescriptor? {
            val url = obj["transportUrl"].asCleanString() ?: return null
            val manifestObj = obj["manifest"] as? JsonObject ?: return null
            val manifest = Manifest.fromJsonObject(manifestObj) ?: return null
            val flags = obj["flags"] as? JsonObject
            return AddonDescriptor(transportUrl = url, manifest = manifest, flags = flags)
        }
    }
}

@Serializable
data class ManifestBehaviorHints(
    val configurable: Boolean = false,
    val configurationRequired: Boolean = false,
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
    val logo: String? = null,
    val behaviorHints: ManifestBehaviorHints? = null,
) {
    val isConfigurable: Boolean get() = behaviorHints?.configurable == true
    val isConfigurationRequired: Boolean get() = behaviorHints?.configurationRequired == true

    fun parsedResources(): List<ResourceDescriptor> {
        val manifestTypes = types.filter { it.isNotBlank() }.ifEmpty { null }
        val manifestPrefixes = idPrefixes?.filter { it.isNotBlank() }?.ifEmpty { null }
        return resources.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.asCleanString()?.let { name ->
                    ResourceDescriptor(name = name, types = manifestTypes, idPrefixes = manifestPrefixes)
                }
                is JsonObject -> {
                    val name = el["name"].asCleanString() ?: return@mapNotNull null
                    val resTypes = el["types"].asStringList().ifEmpty { null } ?: manifestTypes
                    val resPrefixes = if (el.containsKey("idPrefixes")) {
                        val raw = el["idPrefixes"]
                        if (raw is JsonNull) null else raw.asStringList().ifEmpty { null }
                    } else {
                        manifestPrefixes
                    }
                    ResourceDescriptor(name = name, types = resTypes, idPrefixes = resPrefixes)
                }
                else -> null
            }
        }
    }

    companion object {
        fun fromJsonObject(obj: JsonObject): Manifest? {
            val id = obj["id"].asCleanString() ?: return null
            val name = obj["name"].asCleanString() ?: return null
            val version = obj["version"].asCleanString().orEmpty()
            val description = obj["description"].asCleanString().orEmpty()
            val resources = (obj["resources"] as? JsonArray)?.toList().orEmpty()
            val types = obj["types"].asStringList()
            val catalogs = (obj["catalogs"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(CatalogDescriptor::fromJsonObject) }
                .orEmpty()
            val idPrefixes = if (obj.containsKey("idPrefixes")) {
                val raw = obj["idPrefixes"]
                if (raw is JsonNull) null else raw.asStringList().ifEmpty { null }
            } else {
                null
            }
            val hints = (obj["behaviorHints"] as? JsonObject)?.let { bh ->
                ManifestBehaviorHints(
                    configurable = bh["configurable"].asCleanBoolean(false),
                    configurationRequired = bh["configurationRequired"].asCleanBoolean(false),
                )
            }
            return Manifest(
                logo = obj["logo"].asCleanString()?.takeIf { it.startsWith("http") },
                id = id,
                version = version,
                name = name,
                description = description,
                resources = resources,
                types = types,
                catalogs = catalogs,
                idPrefixes = idPrefixes,
                behaviorHints = hints,
            )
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
) {
    companion object {
        fun fromJsonObject(obj: JsonObject): CatalogExtra? {
            val name = obj["name"].asCleanString() ?: return null
            val required = obj["isRequired"].asCleanBoolean(false)
            val opts = obj["options"].asStringList().ifEmpty { null }
            return CatalogExtra(name = name, isRequired = required, options = opts)
        }
    }
}

@Serializable
data class CatalogDescriptor(
    val type: String,
    val id: String,
    val name: String? = null,
    val extra: List<CatalogExtra>? = null,
    val extraRequired: List<String>? = null,
    val extraSupported: List<String>? = null,
    val genres: List<String>? = null,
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

    fun requiresGenre(): Boolean = requiredExtras().any { it.equals("genre", ignoreCase = true) }

    fun supportsSearch(): Boolean = "search" in supportedExtras()

    fun genreOptions(): List<String> =
        extra?.firstOrNull { it.name.equals("genre", ignoreCase = true) }?.options.orEmpty()
            .ifEmpty { genres.orEmpty() }

    /** True for Cinemeta-style per-year catalogs (id="year" or genre options consisting of 4-digit years). */
    fun isYearCatalog(): Boolean {
        if (id.equals("year", ignoreCase = true)) return true
        val opts = genreOptions()
        return opts.size >= 3 && opts.take(5).all { FOUR_DIGIT_YEAR_RE.matches(it.trim()) }
    }

    /** True when browsable in Board/Discover: no required extras, or only required extra is selectable genre options. */
    fun isBrowsableCatalog(): Boolean {
        val req = requiredExtras()
        if (req.isEmpty()) return true
        return req.size == 1 && requiresGenre() && genreOptions().isNotEmpty()
    }

    fun yearOptions(): List<String> = if (isYearCatalog()) {
        genreOptions()
    } else {
        extra?.firstOrNull { it.name.equals("year", ignoreCase = true) }?.options.orEmpty()
    }

    fun pureGenreOptions(): List<String> = if (isYearCatalog()) emptyList() else genreOptions()

    fun displayTitle(): String {
        val base = name?.takeIf { it.isNotBlank() } ?: id
        val prettyType = type.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        if (isYearCatalog()) {
            return when {
                base.equals("New", ignoreCase = true) -> "New by Year - $prettyType"
                !base.contains("year", ignoreCase = true) -> "$base (Year) - $prettyType"
                else -> "$base - $prettyType"
            }
        }
        return "$base - $prettyType"
    }

    companion object {
        private val FOUR_DIGIT_YEAR_RE = Regex("^\\d{4}$")

        fun fromJsonObject(obj: JsonObject): CatalogDescriptor? {
            val type = obj["type"].asCleanString() ?: return null
            val id = obj["id"].asCleanString() ?: return null
            val name = obj["name"].asCleanString()
            val extra = (obj["extra"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(CatalogExtra::fromJsonObject) }
                ?.ifEmpty { null }
            val extraRequired = obj["extraRequired"].asStringList().ifEmpty { null }
            val extraSupported = obj["extraSupported"].asStringList().ifEmpty { null }
            val genres = obj["genres"].asStringList().ifEmpty { null }
            return CatalogDescriptor(
                type = type,
                id = id,
                name = name,
                extra = extra,
                extraRequired = extraRequired,
                extraSupported = extraSupported,
                genres = genres,
            )
        }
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
        (el as? JsonObject)?.let(MetaPreview::fromJsonObject)
            ?: runCatching { stremioJson.decodeFromJsonElement<MetaPreview>(el) }.getOrNull()
    }
}

private val LEADING_RATING_RE = Regex("^(\\d+(?:\\.\\d+)?)")

fun parseRatingValue(raw: String?): Double? {
    val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (s.equals("n/a", ignoreCase = true) || s.equals("null", ignoreCase = true) || s.equals("none", ignoreCase = true)) {
        return null
    }
    val num = LEADING_RATING_RE.find(s)?.groupValues?.get(1)?.toDoubleOrNull() ?: return null
    return if (num > 0.0 && num <= 10.0) num else null
}

fun formatRatingValue(raw: String?): String? {
    val v = parseRatingValue(raw) ?: return null
    return String.format(java.util.Locale.US, "%.1f", v)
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
    val genres: List<String> = emptyList(),
    val released: String? = null,
) {
    fun releaseYear(): Int? {
        releaseInfo?.let { ri ->
            EXTRACT_YEAR_RE.find(ri)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return released?.take(4)?.toIntOrNull()
    }

    fun matchesYear(year: Int): Boolean {
        val ri = releaseInfo?.trim()
        if (!ri.isNullOrEmpty()) {
            val years = EXTRACT_YEAR_RE.findAll(ri).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            if (years.size >= 2) {
                val start = minOf(years.first(), years.last())
                val end = maxOf(years.first(), years.last())
                return year in start..end
            }
            if (years.size == 1) {
                val start = years.first()
                if (ri.endsWith("-") || ri.endsWith("–")) {
                    return year >= start
                }
                return start == year
            }
        }
        return released?.take(4)?.toIntOrNull() == year
    }

    fun matchesGenre(genre: String): Boolean {
        val target = genre.trim()
        if (target.isEmpty()) return true
        return genres.any { it.equals(target, ignoreCase = true) }
    }

    fun parsedRating(): Double? = parseRatingValue(imdbRating)

    fun formattedRating(): String? = formatRatingValue(imdbRating)

    fun matchesMinRating(minRating: Double): Boolean = (parsedRating() ?: -1.0) + 1e-6 >= minRating

    companion object {
        private val EXTRACT_YEAR_RE = Regex("\\b(19\\d{2}|20\\d{2})\\b")

        fun fromJsonObject(obj: JsonObject): MetaPreview? {
            val id = obj["id"].asCleanString() ?: return null
            val type = obj["type"].asCleanString() ?: return null
            return MetaPreview(
                id = id,
                type = type,
                name = obj["name"].asCleanString().orEmpty(),
                poster = obj["poster"].asCleanString(),
                posterShape = obj["posterShape"].asCleanString(),
                releaseInfo = obj["releaseInfo"].asCleanString() ?: obj["year"].asCleanString(),
                imdbRating = obj["imdbRating"].asCleanString() ?: obj["rating"].asCleanString(),
                genres = obj["genres"].asStringList().ifEmpty { obj["genre"].asStringList() },
                released = obj["released"].asCleanString(),
            )
        }
    }
}

@Serializable
data class MetaBehaviorHints(
    val defaultVideoId: String? = null,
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
    @SerialName("imdb_id") val imdbId: String? = null,
    val behaviorHints: MetaBehaviorHints? = null,
) {
    val allGenres: List<String> get() = genres.ifEmpty { genre }
    val displayReleaseInfo: String?
        get() = releaseInfo?.takeIf { it.isNotBlank() } ?: year?.takeIf { it.isNotBlank() }

    fun parsedRating(): Double? = parseRatingValue(imdbRating)

    fun formattedRating(): String? = formatRatingValue(imdbRating)

    /** Movies with 0 or 1 video entry open directly via Watch; series/multi-video titles show Seasons/Episodes. */
    fun hasSeriesEpisodes(): Boolean =
        videos.size > 1 || (videos.size == 1 && !type.equals("movie", ignoreCase = true))

    /** Primary videoId used for stream lookup (resolving defaultVideoId / imdb_id for movies when available). */
    fun streamVideoId(selectedVideo: Video? = null): String {
        if (selectedVideo != null) return selectedVideo.id
        behaviorHints?.defaultVideoId?.takeIf { it.isNotBlank() }?.let { return it }
        imdbId?.takeIf { it.isNotBlank() && !id.startsWith("tt") }?.let { return it }
        return id
    }

    /** Alternate IMDb-prefixed video IDs when primaryVideoId uses a non-IMDb prefix (e.g. tmdb:603 -> tt0133093). */
    fun fallbackStreamVideoIds(primaryVideoId: String): List<String> {
        if (primaryVideoId.startsWith("tt")) return emptyList()
        val alts = mutableListOf<String>()
        val imdb = imdbId?.takeIf { it.startsWith("tt") }
        if (imdb != null) {
            if (primaryVideoId == id) {
                alts.add(imdb)
            } else if (primaryVideoId.startsWith("$id:")) {
                alts.add(imdb + primaryVideoId.removePrefix(id))
            }
        }
        behaviorHints?.defaultVideoId?.takeIf { it.isNotBlank() && it != primaryVideoId }?.let { alts.add(it) }
        return alts.distinct()
    }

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

    companion object {
        fun fromJsonObject(obj: JsonObject): MetaDetail? {
            val id = obj["id"].asCleanString() ?: return null
            val type = obj["type"].asCleanString() ?: return null
            val videos = (obj["videos"] as? JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.let(Video::fromJsonObject) }
                .orEmpty()
            val hints = (obj["behaviorHints"] as? JsonObject)?.let { bh ->
                MetaBehaviorHints(defaultVideoId = bh["defaultVideoId"].asCleanString())
            }
            return MetaDetail(
                id = id,
                type = type,
                name = obj["name"].asCleanString().orEmpty(),
                poster = obj["poster"].asCleanString(),
                background = obj["background"].asCleanString(),
                logo = obj["logo"].asCleanString(),
                description = obj["description"].asCleanString(),
                releaseInfo = obj["releaseInfo"].asCleanString(),
                year = obj["year"].asCleanString(),
                imdbRating = obj["imdbRating"].asCleanString() ?: obj["rating"].asCleanString(),
                runtime = obj["runtime"].asCleanString(),
                genres = obj["genres"].asStringList(),
                genre = obj["genre"].asStringList(),
                cast = obj["cast"].asStringList(),
                director = obj["director"].asStringList(),
                writer = obj["writer"].asStringList(),
                country = obj["country"].asCleanString(),
                awards = obj["awards"].asCleanString(),
                videos = videos,
                imdbId = obj["imdb_id"].asCleanString(),
                behaviorHints = hints,
            )
        }

        fun parseResponse(body: String): MetaDetail? {
            val root = stremioJson.parseToJsonElement(body) as? JsonObject ?: return null
            val metaObj = root["meta"] as? JsonObject ?: return null
            return fromJsonObject(metaObj)
        }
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

    companion object {
        fun fromJsonObject(obj: JsonObject): Video? {
            val id = obj["id"].asCleanString() ?: return null
            return Video(
                id = id,
                name = obj["name"].asCleanString(),
                title = obj["title"].asCleanString(),
                season = obj["season"].asCleanInt(),
                episode = obj["episode"].asCleanInt(),
                number = obj["number"].asCleanInt(),
                released = obj["released"].asCleanString(),
                thumbnail = obj["thumbnail"].asCleanString(),
                overview = obj["overview"].asCleanString(),
                description = obj["description"].asCleanString(),
            )
        }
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
        private fun parseBehaviorHints(el: JsonElement?): BehaviorHints? {
            val obj = el as? JsonObject ?: return null
            val proxy = (obj["proxyHeaders"] as? JsonObject)?.let { ph ->
                val reqMap = (ph["request"] as? JsonObject)?.entries
                    ?.mapNotNull { (k, v) -> v.asCleanString()?.let { k to it } }
                    ?.toMap()
                    ?.ifEmpty { null }
                val respMap = (ph["response"] as? JsonObject)?.entries
                    ?.mapNotNull { (k, v) -> v.asCleanString()?.let { k to it } }
                    ?.toMap()
                    ?.ifEmpty { null }
                if (reqMap != null || respMap != null) ProxyHeaders(request = reqMap, response = respMap) else null
            }
            return BehaviorHints(
                bingeGroup = obj["bingeGroup"].asCleanString(),
                notWebReady = obj["notWebReady"].asCleanBoolean(false),
                filename = obj["filename"].asCleanString(),
                proxyHeaders = proxy,
            )
        }

        fun fromJsonObject(obj: JsonObject): StreamItem {
            fun str(key: String): String? = obj[key].asCleanString()
            val hints = parseBehaviorHints(obj["behaviorHints"])
            val srcs = obj["sources"].asStringList()
            return StreamItem(
                raw = obj,
                url = str("url"),
                infoHash = str("infoHash"),
                fileIdx = obj["fileIdx"].asCleanInt(),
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
) {
    companion object {
        fun fromJsonObject(obj: JsonObject): SubtitleItem? {
            val url = obj["url"].asCleanString() ?: return null
            return SubtitleItem(
                id = obj["id"].asCleanString().orEmpty(),
                url = url,
                lang = obj["lang"].asCleanString().orEmpty(),
                addonName = obj["addonName"].asCleanString().orEmpty(),
            )
        }
    }
}

@Serializable
data class SubtitlesResponse(
    val subtitles: List<JsonElement> = emptyList(),
) {
    fun parsedSubtitles(): List<SubtitleItem> = subtitles.mapNotNull { el ->
        (el as? JsonObject)?.let(SubtitleItem::fromJsonObject)
            ?: runCatching { stremioJson.decodeFromJsonElement<SubtitleItem>(el) }.getOrNull()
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
