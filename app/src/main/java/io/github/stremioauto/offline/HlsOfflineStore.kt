package io.github.stremioauto.offline

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin resumable HLS (`.m3u8`) VOD offline downloader.
 *
 * Downloads Master or Media playlists into `dir/hls/`, handling:
 * - Variant selection respecting [maxResolution] and [preferredAudioLang]
 * - Separate `#EXT-X-MEDIA:TYPE=AUDIO` renditions with local master playlist rewrite
 * - `#EXT-X-MAP` initialization segments (including optional `BYTERANGE`)
 * - `#EXT-X-KEY` with `METHOD=AES-128` (saves raw key locally and rewrites `URI="..."`)
 * - `#EXT-X-BYTERANGE` segment fetches (rewrites standalone local segment files)
 * - Atomic `.tmp` -> rename segment writes for zero-waste pause/resume
 * - HTTP 401/403/410 expiry detection (`onLinkExpired`), live/DRM guards, and thermal throttling
 */
class HlsOfflineStore(
    val dir: File,
    initialUrl: String,
    initialHeaders: Map<String, String>,
    private val http: OkHttpClient,
    private val maxResolution: Int = 1080,
    private val preferredAudioLang: String = "en",
    private val onProgress: (downloadedBytes: Long, estimatedTotalBytes: Long, speedBytesPerSec: Long) -> Unit = { _, _, _ -> },
    private val onCompleted: (playlistFile: File, totalBytes: Long) -> Unit = { _, _ -> },
    private val onLinkExpired: (httpCode: Int) -> Unit = {},
    private val onFailed: (message: String) -> Unit = {},
) {
    private val hlsDir = File(dir, "hls").apply { mkdirs() }
    private val closed = AtomicBoolean(false)
    private val running = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)
    @Volatile private var workerThread: Thread? = null

    @Volatile var currentUrl: String = initialUrl
        private set
    @Volatile var currentHeaders: Map<String, String> = initialHeaders
        private set
    @Volatile var thermalThrottleFactor: Float = 1.0f

    private class LinkExpiredException(val code: Int) : IOException("Link expired (HTTP $code)")
    private class UnsupportedHlsException(message: String) : IOException(message)

    private data class VariantStream(
        val uri: String,
        val bandwidth: Long,
        val width: Int,
        val height: Int,
        val audioGroup: String?,
        val codecs: String?,
        val rawInfLine: String,
    )

    private data class AudioMedia(
        val groupId: String,
        val name: String,
        val language: String?,
        val uri: String,
        val isDefault: Boolean,
        val isAutoSelect: Boolean,
    )

    fun isClosed(): Boolean = closed.get()

    fun updateSource(url: String, headers: Map<String, String>) {
        currentUrl = url
        currentHeaders = headers
    }

    fun startWorker() {
        if (closed.get() || !running.compareAndSet(false, true)) return
        val t = Thread({
            try {
                runDownload()
            } catch (_: InterruptedException) {
                // Paused or cancelled cleanly
            } catch (e: LinkExpiredException) {
                if (!closed.get()) onLinkExpired(e.code)
            } catch (e: UnsupportedHlsException) {
                if (!closed.get()) onFailed(e.message ?: "Unsupported HLS stream")
            } catch (t: Throwable) {
                if (!closed.get()) {
                    onFailed(t.message ?: t.javaClass.simpleName)
                }
            } finally {
                activeCall.set(null)
                running.set(false)
            }
        }, "hls-offline-dl").apply { isDaemon = true }
        workerThread = t
        t.start()
    }

    fun close(deleteFiles: Boolean) {
        if (!closed.compareAndSet(false, true)) {
            if (deleteFiles) runCatching { hlsDir.deleteRecursively() }
            return
        }
        runCatching { activeCall.getAndSet(null)?.cancel() }
        workerThread?.interrupt()
        if (deleteFiles) {
            runCatching { hlsDir.deleteRecursively() }
        }
    }

    private fun runDownload() {
        hlsDir.mkdirs()
        val entryUrl = currentUrl.trim()
        val (entryFinalUrl, entryText) = fetchText(entryUrl)
        val lines = entryText.lineSequence().map { it.trim() }.toList()
        if (lines.none { it.startsWith("#EXTM3U") }) {
            throw UnsupportedHlsException("Invalid HLS playlist (missing #EXTM3U)")
        }

        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:") }
        val speedTracker = SpeedTracker()
        val finalPlaylist: File

        if (isMaster) {
            val (variants, audios) = parseMasterPlaylist(lines)
            if (variants.isEmpty()) {
                throw UnsupportedHlsException("HLS master playlist has no playable variants")
            }
            val chosen = selectBestVariant(variants, maxResolution)
            val videoUrl = resolveUrl(entryFinalUrl, chosen.uri)
            val chosenAudio = chosen.audioGroup?.let { grp ->
                selectBestAudio(audios.filter { it.groupId == grp }, preferredAudioLang)
            }

            if (chosenAudio != null) {
                val videoDir = File(hlsDir, "video").apply { mkdirs() }
                val audioDir = File(hlsDir, "audio").apply { mkdirs() }
                val audioUrl = resolveUrl(entryFinalUrl, chosenAudio.uri)

                val (vidFinalUrl, vidText) = fetchText(videoUrl)
                val (audFinalUrl, audText) = fetchText(audioUrl)
                val vidSegCount = countSegments(vidText)
                val audSegCount = countSegments(audText)
                val totalUnits = (vidSegCount + audSegCount).coerceAtLeast(1)
                val progressCtx = ProgressTracker(totalUnits, speedTracker)

                downloadMediaPlaylist(vidFinalUrl, vidText, videoDir, progressCtx)
                downloadMediaPlaylist(audFinalUrl, audText, audioDir, progressCtx)

                val masterContent = buildString {
                    appendLine("#EXTM3U")
                    appendLine("#EXT-X-VERSION:3")
                    val langAttr = chosenAudio.language?.takeIf { it.isNotBlank() }?.let { """,LANGUAGE="$it"""" }.orEmpty()
                    appendLine(
                        """#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="${escapeQuoted(chosenAudio.name)}"$langAttr,DEFAULT=YES,AUTOSELECT=YES,URI="audio/index.m3u8"""",
                    )
                    val resAttr = if (chosen.width > 0 && chosen.height > 0) ",RESOLUTION=${chosen.width}x${chosen.height}" else ""
                    val codecsAttr = chosen.codecs?.takeIf { it.isNotBlank() }?.let { """,CODECS="$it"""" }.orEmpty()
                    val bw = chosen.bandwidth.coerceAtLeast(128_000L)
                    appendLine("""#EXT-X-STREAM-INF:BANDWIDTH=$bw$resAttr$codecsAttr,AUDIO="aud"""")
                    appendLine("video/index.m3u8")
                }
                finalPlaylist = writeAtomically(File(hlsDir, "index.m3u8"), masterContent)
            } else {
                val (vidFinalUrl, vidText) = fetchText(videoUrl)
                val totalUnits = countSegments(vidText).coerceAtLeast(1)
                val progressCtx = ProgressTracker(totalUnits, speedTracker)
                finalPlaylist = downloadMediaPlaylist(vidFinalUrl, vidText, hlsDir, progressCtx)
            }
        } else {
            val totalUnits = countSegments(entryText).coerceAtLeast(1)
            val progressCtx = ProgressTracker(totalUnits, speedTracker)
            finalPlaylist = downloadMediaPlaylist(entryFinalUrl, entryText, hlsDir, progressCtx)
        }

        if (closed.get()) return
        val totalActualBytes = sumDirectoryBytes(hlsDir)
        onCompleted(finalPlaylist, totalActualBytes)
    }

    private fun downloadMediaPlaylist(
        playlistUrl: HttpUrl,
        playlistText: String,
        targetDir: File,
        progressCtx: ProgressTracker,
    ): File {
        targetDir.mkdirs()
        val lines = playlistText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.none { it == "#EXT-X-ENDLIST" }) {
            throw UnsupportedHlsException("Live HLS streams cannot be downloaded offline")
        }

        val outLines = ArrayList<String>(lines.size + 4)
        var segIdx = 0
        var keyIdx = 0
        var mapIdx = 0
        var pendingRangeLen = -1L
        var pendingRangeOff = -1L
        var runningByteOffset = 0L
        var lastByteRangeUri: String? = null
        val keyCache = LinkedHashMap<String, String>() // remoteKeyUrl -> localFileName

        for (line in lines) {
            checkNotClosed()
            when {
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-KEY:"))
                    val method = attrs["METHOD"]?.uppercase().orEmpty()
                    val keyFormat = attrs["KEYFORMAT"]?.lowercase().orEmpty()
                    when {
                        method == "NONE" || method.isEmpty() -> {
                            outLines.add(line)
                        }
                        method == "AES-128" && !keyFormat.contains("widevine") && !keyFormat.contains("fairplay") && !keyFormat.contains("playready") -> {
                            val rawUri = attrs["URI"]
                                ?: throw UnsupportedHlsException("HLS AES-128 key missing URI")
                            val resolvedKeyUrl = resolveUrl(playlistUrl, rawUri)
                            val localKeyName = keyCache.getOrPut(resolvedKeyUrl) {
                                val name = "key_${keyIdx++}.bin"
                                val dest = File(targetDir, name)
                                if (!dest.isFile || dest.length() == 0L) {
                                    downloadToFile(resolvedKeyUrl, dest, rangeHeader = null, speedTracker = null)
                                }
                                name
                            }
                            outLines.add(replaceUriAttribute(line, localKeyName))
                        }
                        else -> {
                            throw UnsupportedHlsException("DRM-protected HLS streams cannot be downloaded offline")
                        }
                    }
                }

                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttributes(line.removePrefix("#EXT-X-MAP:"))
                    val rawUri = attrs["URI"]
                    if (rawUri.isNullOrBlank()) {
                        outLines.add(line)
                    } else {
                        val resolvedMapUrl = resolveUrl(playlistUrl, rawUri)
                        val ext = guessSegmentExt(resolvedMapUrl, defaultExt = "mp4")
                        val localMapName = "init_${mapIdx++}.$ext"
                        val dest = File(targetDir, localMapName)
                        val rangeHeader = attrs["BYTERANGE"]?.let { br ->
                            parseByteRange(br, 0L)?.let { (len, off) -> "bytes=$off-${off + len - 1}" }
                        }
                        if (!dest.isFile || dest.length() == 0L) {
                            downloadToFile(resolvedMapUrl, dest, rangeHeader = rangeHeader, speedTracker = progressCtx.speed)
                        }
                        outLines.add("""#EXT-X-MAP:URI="$localMapName"""")
                    }
                }

                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val br = parseByteRange(line.removePrefix("#EXT-X-BYTERANGE:"), runningByteOffset)
                    if (br != null) {
                        pendingRangeLen = br.first
                        pendingRangeOff = br.second
                    }
                    // Omitted from rewritten local playlist because each segment is saved as a standalone file
                }

                line.startsWith("#") -> {
                    outLines.add(line)
                }

                else -> {
                    // Media segment URI line
                    val resolvedSegUrl = resolveUrl(playlistUrl, line)
                    val ext = guessSegmentExt(resolvedSegUrl, defaultExt = "ts")
                    val localName = String.format("seg_%05d.%s", segIdx++, ext)
                    val dest = File(targetDir, localName)

                    val rangeHeader = if (pendingRangeLen > 0L) {
                        val start = if (pendingRangeOff >= 0L) {
                            pendingRangeOff
                        } else if (lastByteRangeUri == resolvedSegUrl) {
                            runningByteOffset
                        } else {
                            0L
                        }
                        val end = start + pendingRangeLen - 1L
                        runningByteOffset = end + 1L
                        lastByteRangeUri = resolvedSegUrl
                        pendingRangeLen = -1L
                        pendingRangeOff = -1L
                        "bytes=$start-$end"
                    } else {
                        pendingRangeLen = -1L
                        pendingRangeOff = -1L
                        lastByteRangeUri = null
                        null
                    }

                    val segBytes = if (dest.isFile && dest.length() > 0L) {
                        dest.length()
                    } else {
                        downloadToFile(resolvedSegUrl, dest, rangeHeader = rangeHeader, speedTracker = progressCtx.speed)
                    }
                    progressCtx.onSegmentDone(segBytes)
                    outLines.add(localName)

                    if (thermalThrottleFactor < 0.99f && !closed.get()) {
                        val delay = ((1.0f - thermalThrottleFactor) * 240L).toLong().coerceIn(50L, 400L)
                        Thread.sleep(delay)
                    }
                }
            }
        }

        if (segIdx == 0) {
            throw UnsupportedHlsException("HLS playlist contains no media segments")
        }
        return writeAtomically(File(targetDir, "index.m3u8"), outLines.joinToString("\n") + "\n")
    }

    private fun fetchText(url: String): Pair<HttpUrl, String> {
        checkNotClosed()
        val req = buildRequest(url, rangeHeader = null)
        val call = http.newCall(req)
        activeCall.set(call)
        try {
            call.execute().use { resp ->
                if (resp.code in EXPIRED_HTTP_CODES) throw LinkExpiredException(resp.code)
                if (!resp.isSuccessful) throw IOException("HLS playlist fetch failed (HTTP ${resp.code})")
                val text = resp.body?.string() ?: throw IOException("Empty HLS playlist body")
                return resp.request.url to text
            }
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun downloadToFile(
        url: String,
        dest: File,
        rangeHeader: String?,
        speedTracker: SpeedTracker?,
    ): Long {
        checkNotClosed()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        val req = buildRequest(url, rangeHeader)
        val call = http.newCall(req)
        activeCall.set(call)
        try {
            call.execute().use { resp ->
                if (resp.code in EXPIRED_HTTP_CODES) throw LinkExpiredException(resp.code)
                if (!resp.isSuccessful) throw IOException("HLS segment fetch failed (HTTP ${resp.code})")
                val body = resp.body ?: throw IOException("Empty HLS segment body")
                var written = 0L
                val buf = ByteArray(32 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out ->
                        while (true) {
                            checkNotClosed()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                out.write(buf, 0, n)
                                written += n
                                speedTracker?.recordBytes(n.toLong())
                            }
                        }
                        out.flush()
                    }
                }
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                return written
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun buildRequest(url: String, rangeHeader: String?): Request {
        val b = Request.Builder().url(url).get()
        for ((k, v) in currentHeaders) {
            if (!k.equals("Range", ignoreCase = true)) {
                b.header(k, v)
            }
        }
        if (!rangeHeader.isNullOrBlank()) {
            b.header("Range", rangeHeader)
        }
        return b.build()
    }

    private fun checkNotClosed() {
        if (closed.get() || Thread.currentThread().isInterrupted) {
            throw InterruptedException("HLS download stopped")
        }
    }

    private inner class ProgressTracker(
        private val totalSegments: Int,
        val speed: SpeedTracker,
    ) {
        private var doneSegments = 0
        private var downloadedBytes = 0L

        fun onSegmentDone(bytes: Long) {
            doneSegments++
            downloadedBytes += bytes
            val avgPerSeg = if (doneSegments > 0) downloadedBytes / doneSegments else 0L
            val estTotal = if (doneSegments >= totalSegments) {
                downloadedBytes
            } else {
                maxOf(downloadedBytes, avgPerSeg * totalSegments)
            }
            onProgress(downloadedBytes, estTotal, speed.bytesPerSec())
        }
    }

    private class SpeedTracker {
        private val samples = ArrayDeque<Pair<Long, Long>>() // (uptimeMs, bytes)
        private var windowBytes = 0L

        @Synchronized
        fun recordBytes(n: Long) {
            val now = System.currentTimeMillis()
            samples.addLast(now to n)
            windowBytes += n
            val cutoff = now - 3_000L
            while (samples.isNotEmpty() && samples.first().first < cutoff) {
                windowBytes -= samples.removeFirst().second
            }
        }

        @Synchronized
        fun bytesPerSec(): Long {
            val now = System.currentTimeMillis()
            val cutoff = now - 3_000L
            while (samples.isNotEmpty() && samples.first().first < cutoff) {
                windowBytes -= samples.removeFirst().second
            }
            if (samples.isEmpty() || windowBytes <= 0L) return 0L
            val spanMs = (now - samples.first().first).coerceAtLeast(500L)
            return (windowBytes * 1000L) / spanMs
        }
    }

    companion object {
        private val EXPIRED_HTTP_CODES = setOf(401, 403, 410)
        private val ATTR_REGEX = Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,]*)""")

        fun sumDirectoryBytes(root: File): Long {
            if (!root.exists()) return 0L
            if (root.isFile) return root.length()
            var total = 0L
            root.walkTopDown().forEach { f ->
                if (f.isFile && !f.name.endsWith(".tmp")) {
                    total += f.length()
                }
            }
            return total
        }

        private fun writeAtomically(dest: File, content: String): File {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            tmp.writeText(content)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                dest.writeText(content)
                tmp.delete()
            }
            return dest
        }

        private fun resolveUrl(base: HttpUrl, ref: String): String {
            return base.resolve(ref.trim())?.toString()
                ?: throw IOException("Cannot resolve HLS URI '$ref' against '$base'")
        }

        private fun countSegments(playlistText: String): Int =
            playlistText.lineSequence()
                .map { it.trim() }
                .count { it.isNotEmpty() && !it.startsWith("#") }

        private fun parseMasterPlaylist(lines: List<String>): Pair<List<VariantStream>, List<AudioMedia>> {
            val variants = mutableListOf<VariantStream>()
            val audios = mutableListOf<AudioMedia>()
            var pendingInf: Map<String, String>? = null
            var pendingInfRaw: String? = null

            for (line in lines) {
                if (line.isEmpty()) continue
                when {
                    line.startsWith("#EXT-X-MEDIA:") -> {
                        val attrs = parseAttributes(line.removePrefix("#EXT-X-MEDIA:"))
                        if (attrs["TYPE"]?.equals("AUDIO", ignoreCase = true) == true) {
                            val groupId = attrs["GROUP-ID"].orEmpty()
                            val uri = attrs["URI"].orEmpty()
                            if (groupId.isNotBlank() && uri.isNotBlank()) {
                                audios.add(
                                    AudioMedia(
                                        groupId = groupId,
                                        name = attrs["NAME"].orEmpty().ifBlank { attrs["LANGUAGE"].orEmpty().ifBlank { "Audio" } },
                                        language = attrs["LANGUAGE"]?.lowercase(),
                                        uri = uri,
                                        isDefault = attrs["DEFAULT"]?.equals("YES", ignoreCase = true) == true,
                                        isAutoSelect = attrs["AUTOSELECT"]?.equals("YES", ignoreCase = true) == true,
                                    ),
                                )
                            }
                        }
                    }

                    line.startsWith("#EXT-X-STREAM-INF:") -> {
                        pendingInf = parseAttributes(line.removePrefix("#EXT-X-STREAM-INF:"))
                        pendingInfRaw = line
                    }

                    line.startsWith("#") -> Unit

                    pendingInf != null -> {
                        val attrs = pendingInf
                        val res = attrs["RESOLUTION"].orEmpty()
                        val parts = res.lowercase().split('x')
                        val w = parts.getOrNull(0)?.toIntOrNull() ?: 0
                        val h = parts.getOrNull(1)?.toIntOrNull() ?: 0
                        val bw = attrs["BANDWIDTH"]?.toLongOrNull()
                            ?: attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                            ?: 0L
                        variants.add(
                            VariantStream(
                                uri = line,
                                bandwidth = bw,
                                width = w,
                                height = h,
                                audioGroup = attrs["AUDIO"]?.takeIf { it.isNotBlank() },
                                codecs = attrs["CODECS"]?.takeIf { it.isNotBlank() },
                                rawInfLine = pendingInfRaw.orEmpty(),
                            ),
                        )
                        pendingInf = null
                        pendingInfRaw = null
                    }
                }
            }
            return variants to audios
        }

        private fun selectBestVariant(variants: List<VariantStream>, maxResolution: Int): VariantStream {
            if (maxResolution > 0) {
                val within = variants.filter { it.height in 1..maxResolution }
                if (within.isNotEmpty()) {
                    return within.sortedWith(
                        compareByDescending<VariantStream> { it.height }
                            .thenByDescending { it.bandwidth },
                    ).first()
                }
                val above = variants.filter { it.height > maxResolution }
                if (above.isNotEmpty()) {
                    return above.sortedWith(
                        compareBy<VariantStream> { it.height }
                            .thenByDescending { it.bandwidth },
                    ).first()
                }
            }
            return variants.sortedWith(
                compareByDescending<VariantStream> { it.height }
                    .thenByDescending { it.bandwidth },
            ).first()
        }

        private fun selectBestAudio(candidates: List<AudioMedia>, preferredLang: String): AudioMedia? {
            if (candidates.isEmpty()) return null
            val pref = preferredLang.trim().lowercase()
            if (pref.isNotBlank()) {
                candidates.firstOrNull { a ->
                    val l = a.language.orEmpty()
                    l == pref || l.startsWith("$pref-") || (pref.length >= 2 && l.startsWith(pref.take(2)))
                }?.let { return it }
            }
            return candidates.firstOrNull { it.isDefault }
                ?: candidates.firstOrNull { it.isAutoSelect }
                ?: candidates.first()
        }

        internal fun parseAttributes(raw: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (m in ATTR_REGEX.findAll(raw)) {
                val key = m.groupValues[1].uppercase()
                val quoted = m.groups[3]?.value
                val unquoted = m.groupValues[2]
                out[key] = quoted ?: unquoted
            }
            return out
        }

        private fun replaceUriAttribute(line: String, localUri: String): String {
            return line.replace(Regex("""URI="[^"]*""""), """URI="$localUri"""")
        }

        private fun parseByteRange(spec: String, currentOffset: Long): Pair<Long, Long>? {
            val cleaned = spec.trim().trim('"')
            val parts = cleaned.split('@')
            val len = parts.getOrNull(0)?.toLongOrNull() ?: return null
            if (len <= 0L) return null
            val off = parts.getOrNull(1)?.toLongOrNull() ?: currentOffset
            return len to off
        }

        private fun guessSegmentExt(url: String, defaultExt: String): String {
            val path = url.substringBefore('?').substringBefore('#')
            val ext = path.substringAfterLast('.', "").lowercase()
            return if (ext in setOf("ts", "m4s", "mp4", "aac", "mp3", "vtt", "fmp4", "cmfv", "cmfa")) ext else defaultExt
        }

        private fun escapeQuoted(s: String): String = s.replace("\"", "")
    }
}
