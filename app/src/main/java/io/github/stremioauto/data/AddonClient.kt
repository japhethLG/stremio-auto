package io.github.stremioauto.data

import java.net.URLEncoder

object AddonClient {
    private fun normalizeScheme(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("stremio://", ignoreCase = true)) {
            "https://" + trimmed.substring("stremio://".length)
        } else {
            trimmed
        }
    }

    fun baseUrl(transportUrl: String): String {
        val normalized = normalizeScheme(transportUrl)
        val withoutFrag = normalized.substringBefore('#')
        val pathPart = withoutFrag.substringBefore('?').trimEnd('/')
        return if (pathPart.endsWith("/manifest.json", ignoreCase = true)) {
            pathPart.dropLast("/manifest.json".length)
        } else {
            pathPart
        }
    }

    private fun querySuffix(transportUrl: String): String {
        val withoutFrag = transportUrl.trim().substringBefore('#')
        val qIdx = withoutFrag.indexOf('?')
        if (qIdx < 0) return ""
        val q = withoutFrag.substring(qIdx + 1)
        return if (q.isNotBlank()) "?$q" else ""
    }

    private fun buildResourceUrl(transportUrl: String, resourcePath: String): String =
        "${baseUrl(transportUrl)}/$resourcePath${querySuffix(transportUrl)}"

    fun isHttpRestAddon(addon: AddonDescriptor): Boolean {
        if (addon.manifest.id == "org.stremio.local") return false
        val base = baseUrl(addon.transportUrl)
        if (base.isBlank()) return false
        if (base.endsWith("/stremio/v1", ignoreCase = true)) return false
        return true
    }

    fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun catalogUrl(
        addon: AddonDescriptor,
        type: String,
        id: String,
        extras: List<Pair<String, String>> = emptyList(),
    ): String {
        val t = encodeSegment(type)
        val cid = encodeSegment(id)
        if (extras.isEmpty()) return buildResourceUrl(addon.transportUrl, "catalog/$t/$cid.json")
        val extraPart = extras.joinToString("&") { (k, v) ->
            "${encodeSegment(k)}=${encodeSegment(v)}"
        }
        return buildResourceUrl(addon.transportUrl, "catalog/$t/$cid/$extraPart.json")
    }

    fun metaUrl(addon: AddonDescriptor, type: String, id: String): String =
        buildResourceUrl(addon.transportUrl, "meta/${encodeSegment(type)}/${encodeSegment(id)}.json")

    fun streamUrl(addon: AddonDescriptor, type: String, videoId: String): String =
        buildResourceUrl(addon.transportUrl, "stream/${encodeSegment(type)}/${encodeSegment(videoId)}.json")

    fun subtitlesUrl(addon: AddonDescriptor, type: String, videoId: String): String =
        buildResourceUrl(addon.transportUrl, "subtitles/${encodeSegment(type)}/${encodeSegment(videoId)}.json")

    fun supports(
        addon: AddonDescriptor,
        resource: String,
        type: String,
        id: String? = null,
    ): Boolean {
        val matching = addon.manifest.parsedResources().filter { it.name == resource }
        if (matching.isEmpty()) return false
        return matching.any { res ->
            val typesOk = res.types == null || type in res.types
            if (!typesOk) return@any false
            val prefixes = res.idPrefixes
            if (id == null || prefixes == null || prefixes.isEmpty()) return@any true
            prefixes.any { prefix -> id.startsWith(prefix) }
        }
    }

    val DEFAULT_GENRES: List<String> = listOf(
        "Action",
        "Adventure",
        "Animation",
        "Comedy",
        "Crime",
        "Documentary",
        "Drama",
        "Family",
        "Fantasy",
        "Horror",
        "Mystery",
        "Romance",
        "Sci-Fi",
        "Thriller",
    )

    fun defaultYearOptions(currentYear: Int = java.time.Year.now().value): List<String> =
        (currentYear downTo 1970).map { it.toString() }

    fun boardCatalogs(addons: List<AddonDescriptor>): List<CatalogRef> =
        addons.flatMap { addon ->
            addon.manifest.catalogs
                .filter { it.isBrowsableCatalog() }
                .map { CatalogRef(addon, it) }
        }

    fun sameAddonYearCatalog(
        addons: List<AddonDescriptor>,
        addonId: String,
        type: String,
    ): CatalogRef? = boardCatalogs(addons).firstOrNull { ref ->
        ref.addon.manifest.id == addonId &&
            ref.catalog.type.equals(type, ignoreCase = true) &&
            ref.catalog.isYearCatalog()
    }

    fun yearCatalogFor(
        addons: List<AddonDescriptor>,
        preferredAddonId: String,
        type: String,
    ): CatalogRef? {
        sameAddonYearCatalog(addons, preferredAddonId, type)?.let { return it }
        return boardCatalogs(addons).firstOrNull { ref ->
            ref.catalog.type.equals(type, ignoreCase = true) && ref.catalog.isYearCatalog()
        }
    }

    fun genreOptionsForType(
        addons: List<AddonDescriptor>,
        preferredAddonId: String,
        type: String,
    ): List<String> {
        val all = boardCatalogs(addons).filter {
            it.catalog.type.equals(type, ignoreCase = true) && !it.catalog.isYearCatalog()
        }
        all.firstOrNull { it.addon.manifest.id == preferredAddonId && it.catalog.pureGenreOptions().isNotEmpty() }
            ?.catalog?.pureGenreOptions()?.let { return it }
        all.firstOrNull { it.catalog.pureGenreOptions().isNotEmpty() }
            ?.catalog?.pureGenreOptions()?.let { return it }
        return DEFAULT_GENRES
    }

    fun searchCatalogs(addons: List<AddonDescriptor>): List<CatalogRef> =
        addons.flatMap { addon ->
            addon.manifest.catalogs
                .filter { it.supportsSearch() }
                .map { CatalogRef(addon, it) }
        }
}
