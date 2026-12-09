package io.github.stremioauto.server

sealed class ByteRangeResult {
    data object None : ByteRangeResult()
    data class Satisfiable(val start: Long, val end: Long) : ByteRangeResult() {
        val length: Long get() = end - start + 1L
    }
    data object Unsatisfiable : ByteRangeResult()
}

object EngineHelpers {
    val INFO_HASH_REGEX = Regex("^[0-9a-fA-F]{40}$")
    private val MEDIA_FILE_EXTENSIONS = Regex(
        "\\.(mkv|avi|mp4|wmv|vp8|mov|mpg|ts|m3u8|webm|flac|mp3|wav|wma|aac|ogg)$",
        RegexOption.IGNORE_CASE,
    )
    private val SLASH_REGEX = Regex("^/(.*)/([gimsuy]*)$")
    private val SERIES_PATTERNS = listOf(
        Regex("[Ss](\\d{1,2})[Ee](\\d{1,3})"),
        Regex("\\b(\\d{1,2})x(\\d{1,3})\\b"),
    )

    /** Exact port of Stremio EngineFS GuessFileIdx. */
    fun guessFileIdx(
        files: List<TorrentFileEntry>,
        season: Int? = null,
        episode: Int? = null,
    ): Int {
        if (files.isEmpty()) return -1
        val mediaFiles = files.filter { MEDIA_FILE_EXTENSIONS.containsMatchIn(it.path) }
        if (mediaFiles.isEmpty()) return -1

        val episodeMatches = if (season != null && episode != null && season >= 0 && episode > 0) {
            mediaFiles.filter { f -> matchesSeasonEpisode(f.path, season, episode) }
        } else {
            emptyList()
        }
        val pool = if (episodeMatches.isNotEmpty()) episodeMatches else mediaFiles
        val largest = pool.maxByOrNull { it.length } ?: return -1
        return files.indexOf(largest)
    }

    private fun matchesSeasonEpisode(path: String, season: Int, episode: Int): Boolean {
        for (rx in SERIES_PATTERNS) {
            val m = rx.find(path) ?: continue
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s == season && e == episode) return true
        }
        return false
    }

    /** Matches fileMustInclude patterns (supporting both `/pattern/flags` and plain regex strings). */
    fun matchFileMustInclude(files: List<TorrentFileEntry>, patterns: List<String>): Int? {
        if (patterns.isEmpty()) return null
        val compiled = patterns.mapNotNull { raw ->
            if (raw.isEmpty()) return@mapNotNull null
            val m = SLASH_REGEX.matchEntire(raw)
            runCatching {
                if (m != null) {
                    val body = m.groupValues[1]
                    val flags = m.groupValues[2]
                    val opts = mutableSetOf<RegexOption>()
                    if ('i' in flags) opts.add(RegexOption.IGNORE_CASE)
                    if ('m' in flags) opts.add(RegexOption.MULTILINE)
                    if ('s' in flags) opts.add(RegexOption.DOT_MATCHES_ALL)
                    Regex(body, opts)
                } else {
                    Regex(raw)
                }
            }.getOrNull()
        }
        if (compiled.isEmpty()) return null
        for ((idx, file) in files.withIndex()) {
            if (compiled.any { it.containsMatchIn(file.name) || it.containsMatchIn(file.path) }) {
                return idx
            }
        }
        return null
    }

    /** Exact MIME lookup matching Node `mime.lookup` used by server.js. */
    fun mimeTypeFor(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "wmv" -> "video/x-ms-wmv"
            "mpg", "mpeg" -> "video/mpeg"
            "ts" -> "video/mp2t"
            "m3u8" -> "application/vnd.apple.mpegurl"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "txt" -> "text/plain"
            "json" -> "application/json"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
    }

    /** Exact parity with `range-parser(size, header)[0]`. */
    fun parseByteRange(header: String?, totalLength: Long): ByteRangeResult {
        if (header.isNullOrBlank()) return ByteRangeResult.None
        if (totalLength <= 0L) return ByteRangeResult.Unsatisfiable
        val trimmed = header.trim()
        val eq = trimmed.indexOf('=')
        if (eq <= 0 || !trimmed.substring(0, eq).trim().equals("bytes", ignoreCase = true)) {
            return ByteRangeResult.None
        }
        val firstRange = trimmed.substring(eq + 1).substringBefore(',').trim()
        val dash = firstRange.indexOf('-')
        if (dash < 0) return ByteRangeResult.None

        val startStr = firstRange.substring(0, dash).trim()
        val endStr = firstRange.substring(dash + 1).trim()

        val start: Long
        val end: Long
        if (startStr.isEmpty()) {
            // Suffix range: bytes=-N
            val suffix = endStr.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
            if (suffix <= 0L) return ByteRangeResult.Unsatisfiable
            start = (totalLength - suffix).coerceAtLeast(0L)
            end = totalLength - 1L
        } else {
            start = startStr.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable
            end = if (endStr.isEmpty()) {
                totalLength - 1L
            } else {
                (endStr.toLongOrNull() ?: return ByteRangeResult.Unsatisfiable).coerceAtMost(totalLength - 1L)
            }
        }
        if (start < 0L || start > end || start >= totalLength) {
            return ByteRangeResult.Unsatisfiable
        }
        return ByteRangeResult.Satisfiable(start, end)
    }

    /** Raw-byte percent-encoding for BEP-3 tracker `info_hash` and `peer_id`. */
    fun urlEncodeRawBytes(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            val isUnreserved = (v in 'a'.code..'z'.code) ||
                (v in 'A'.code..'Z'.code) ||
                (v in '0'.code..'9'.code) ||
                v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code
            if (isUnreserved) {
                sb.append(v.toChar())
            } else {
                sb.append("%%%02X".format(v))
            }
        }
        return sb.toString()
    }
}
