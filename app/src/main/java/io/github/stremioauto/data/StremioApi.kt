package io.github.stremioauto.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

class ApiException(message: String, val code: Int = 0) : IOException(message)

data class LoginResult(
    val authKey: String,
    val email: String,
)

class StremioApi(
    private val http: OkHttpClient,
    private val apiBaseProvider: () -> String,
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun base(): String = apiBaseProvider().trim().trimEnd('/')

    private suspend fun postApi(endpoint: String, body: JsonObject): JsonElement =
        withContext(Dispatchers.IO) {
            val req = Request.Builder()
                .url("${base()}/api/$endpoint")
                .post(body.toString().toRequestBody(jsonMediaType))
                .build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (text.isBlank()) {
                    if (!resp.isSuccessful) throw ApiException("HTTP ${resp.code}", resp.code)
                    throw ApiException("Empty response from server")
                }
                val root = runCatching { stremioJson.parseToJsonElement(text).jsonObject }
                    .getOrElse {
                        throw ApiException("HTTP ${resp.code}: invalid JSON", resp.code)
                    }
                val error = root["error"] as? JsonObject
                if (error != null) {
                    val msg = (error["message"] as? JsonPrimitive)?.contentOrNull ?: "Request failed"
                    val code = (error["code"] as? JsonPrimitive)?.intOrNull ?: resp.code
                    throw ApiException(msg, code)
                }
                if (!resp.isSuccessful) {
                    throw ApiException("HTTP ${resp.code}", resp.code)
                }
                root["result"] ?: throw ApiException("Missing result in response")
            }
        }

    suspend fun login(email: String, password: String): LoginResult {
        val body = buildJsonObject {
            put("type", "Login")
            put("email", email)
            put("password", password)
            put("facebook", false)
        }
        val result = postApi("login", body) as? JsonObject ?: throw ApiException("Invalid login response")
        val authKey = (result["authKey"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: throw ApiException("Missing authKey")
        val userEmail = (result["user"] as? JsonObject)
            ?.let { it["email"] as? JsonPrimitive }?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: email
        return LoginResult(authKey = authKey, email = userEmail)
    }

    suspend fun logout(authKey: String) {
        val body = buildJsonObject {
            put("type", "Logout")
            put("authKey", authKey)
        }
        runCatching { postApi("logout", body) }
    }

    suspend fun addonCollectionGet(authKey: String?): List<AddonDescriptor> {
        val body = buildJsonObject {
            put("type", "AddonCollectionGet")
            put("authKey", authKey?.let { JsonPrimitive(it) } ?: JsonPrimitive(null as String?))
            put("update", true)
        }
        val result = postApi("addonCollectionGet", body) as? JsonObject ?: return emptyList()
        val addonsEl = result["addons"] as? JsonArray ?: return emptyList()
        return addonsEl.mapNotNull { el ->
            (el as? JsonObject)?.let(AddonDescriptor::fromJsonObject)
                ?: runCatching { stremioJson.decodeFromJsonElement<AddonDescriptor>(el) }.getOrNull()
        }
    }

    suspend fun datastoreGetLibrary(authKey: String): List<LibraryItem> {
        val body = buildJsonObject {
            put("authKey", authKey)
            put("collection", "libraryItem")
            put("ids", JsonArray(emptyList()))
            put("all", true)
        }
        val result = postApi("datastoreGet", body)
        val arr = result as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            runCatching { stremioJson.decodeFromJsonElement<LibraryItem>(el) }.getOrNull()
        }
    }

    suspend fun datastorePutLibraryItem(authKey: String, item: LibraryItem) {
        val body = buildJsonObject {
            put("authKey", authKey)
            put("collection", "libraryItem")
            put("changes", JsonArray(listOf(stremioJson.encodeToJsonElement(item))))
        }
        postApi("datastorePut", body)
    }

    suspend fun fetchManifest(manifestUrl: String, callTimeoutMs: Long? = null): AddonDescriptor = withContext(Dispatchers.IO) {
        val normalized = normalizeManifestUrl(manifestUrl)
        val req = Request.Builder().url(normalized).get().build()
        val client = callTimeoutMs?.let { http.newBuilder().callTimeout(it, TimeUnit.MILLISECONDS).build() } ?: http
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ApiException("HTTP ${resp.code} loading manifest", resp.code)
            val text = resp.body?.string().orEmpty()
            val contentType = resp.header("Content-Type").orEmpty()
            if (contentType.contains("html", ignoreCase = true) || text.trimStart().startsWith("<")) {
                throw ApiException("Addon returned HTML instead of JSON (possibly blocked by Cloudflare or ISP)", resp.code)
            }
            val manifest = runCatching {
                val obj = stremioJson.parseToJsonElement(text).jsonObject
                Manifest.fromJsonObject(obj) ?: throw ApiException("Addon manifest is missing id or name")
            }.getOrElse {
                if (it is ApiException) throw it
                throw ApiException("Invalid addon manifest: ${it.message}")
            }
            if (manifest.id.isBlank() || manifest.name.isBlank()) {
                throw ApiException("Addon manifest is missing id or name")
            }
            AddonDescriptor(transportUrl = normalized, manifest = manifest)
        }
    }

    suspend fun checkStreamingServer(serverUrl: String): Boolean = withContext(Dispatchers.IO) {
        val base = serverUrl.trim().trimEnd('/')
        if (base.isEmpty()) return@withContext false
        runCatching {
            val req = Request.Builder().url("$base/settings").get().build()
            http.newCall(req).execute().use { it.code == 200 }
        }.getOrDefault(false)
    }

    companion object {
        internal fun defaultSchemeForHost(hostAndPath: String): String {
            val hostPort = hostAndPath.substringBefore('/').substringBefore('?').substringBefore('#')
            val host = hostPort.substringBefore(':').lowercase()
            return if (
                host == "localhost" ||
                host == "127.0.0.1" ||
                host == "::1" ||
                host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
            ) {
                "http://"
            } else {
                "https://"
            }
        }

        fun normalizeManifestUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) throw ApiException("Addon URL is empty")
            val withScheme = when {
                trimmed.startsWith("stremio://", ignoreCase = true) -> {
                    val rest = trimmed.substring("stremio://".length).trimStart('/')
                    when {
                        rest.startsWith("http://", ignoreCase = true) || rest.startsWith("https://", ignoreCase = true) -> rest
                        else -> defaultSchemeForHost(rest) + rest
                    }
                }
                trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                else -> defaultSchemeForHost(trimmed) + trimmed
            }
            val withoutFrag = withScheme.substringBefore('#')
            val qIdx = withoutFrag.indexOf('?')
            val rawPath = (if (qIdx >= 0) withoutFrag.substring(0, qIdx) else withoutFrag).trimEnd('/')
            val querySuffix = if (qIdx >= 0 && qIdx + 1 < withoutFrag.length) "?" + withoutFrag.substring(qIdx + 1) else ""
            val cleanPath = when {
                rawPath.endsWith("/manifest.json", ignoreCase = true) -> rawPath
                rawPath.endsWith("/configure", ignoreCase = true) -> rawPath.dropLast("/configure".length) + "/manifest.json"
                else -> "$rawPath/manifest.json"
            }
            return cleanPath + querySuffix
        }
    }
}
