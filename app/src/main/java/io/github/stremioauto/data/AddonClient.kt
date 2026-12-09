package io.github.stremioauto.data

import java.net.URLEncoder

object AddonClient {
    fun baseUrl(transportUrl: String): String {
        val trimmed = transportUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/manifest.json", ignoreCase = true)) {
            trimmed.dropLast("/manifest.json".length)
        } else {
            trimmed
        }
    }

    fun encodeSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    fun catalogUrl(
        addon: AddonDescriptor,
        type: String,
        id: String,
        extras: List<Pair<String, String>> = emptyList(),
    ): String {
        val base = baseUrl(addon.transportUrl)
        val t = encodeSegment(type)
        val cid = encodeSegment(id)
        if (extras.isEmpty()) return "$base/catalog/$t/$cid.json"
        val extraPart = extras.joinToString("&") { (k, v) ->
            "${encodeSegment(k)}=${encodeSegment(v)}"
        }
        return "$base/catalog/$t/$cid/$extraPart.json"
    }

    fun metaUrl(addon: AddonDescriptor, type: String, id: String): String {
        val base = baseUrl(addon.transportUrl)
        return "$base/meta/${encodeSegment(type)}/${encodeSegment(id)}.json"
    }

    fun streamUrl(addon: AddonDescriptor, type: String, videoId: String): String {
        val base = baseUrl(addon.transportUrl)
        return "$base/stream/${encodeSegment(type)}/${encodeSegment(videoId)}.json"
    }

    fun subtitlesUrl(addon: AddonDescriptor, type: String, videoId: String): String {
        val base = baseUrl(addon.transportUrl)
        return "$base/subtitles/${encodeSegment(type)}/${encodeSegment(videoId)}.json"
    }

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
            if (id == null || prefixes == null) return@any true
            if (prefixes.isEmpty()) return@any false
            prefixes.any { prefix -> id.startsWith(prefix) }
        }
    }

    fun boardCatalogs(addons: List<AddonDescriptor>): List<CatalogRef> =
        addons.flatMap { addon ->
            addon.manifest.catalogs
                .filter { !it.hasRequiredExtras() }
                .map { CatalogRef(addon, it) }
        }

    fun searchCatalogs(addons: List<AddonDescriptor>): List<CatalogRef> =
        addons.flatMap { addon ->
            addon.manifest.catalogs
                .filter { it.supportsSearch() }
                .map { CatalogRef(addon, it) }
        }
}
