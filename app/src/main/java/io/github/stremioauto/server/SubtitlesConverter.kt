package io.github.stremioauto.server

import java.util.Locale

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * Exact port of Stremio server.js `/subtitles.vtt` and `/subtitles.srt` converter.
 * Parses SRT and WebVTT cues, applies optional millisecond offset, escapes `&` -> `&amp;`,
 * and formats 0-based cues matching `server.js`.
 */
object SubtitlesConverter {
    private val TIME_LINE = Regex(
        """^\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[,.](\d{1,3})\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})[,.](\d{1,3})(?:\s.*)?$"""
    )

    fun parse(raw: String): List<SubtitleCue> {
        val cleaned = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        val lines = cleaned.split('\n')
        val cues = mutableListOf<SubtitleCue>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            val m = TIME_LINE.matchEntire(line)
            if (m == null) {
                i++
                continue
            }
            val startMs = toMillis(
                m.groupValues[1],
                m.groupValues[2],
                m.groupValues[3],
                m.groupValues[4],
            )
            val endMs = toMillis(
                m.groupValues[5],
                m.groupValues[6],
                m.groupValues[7],
                m.groupValues[8],
            )
            i++
            val textLines = mutableListOf<String>()
            while (i < lines.size) {
                val t = lines[i]
                if (t.isBlank()) {
                    i++
                    break
                }
                textLines.add(t)
                i++
            }
            val text = textLines.joinToString("\n").trim()
            if (text.isNotEmpty()) {
                cues.add(SubtitleCue(startMs, endMs, text))
            }
        }
        return cues
    }

    fun convert(raw: String, toVtt: Boolean, offsetMs: Long? = null): String? {
        val cues = parse(raw)
        if (cues.isEmpty()) return null
        val delta = offsetMs ?: 0L
        val sb = StringBuilder()
        if (toVtt) {
            sb.append("WEBVTT\n\n")
        }
        for ((idx, cue) in cues.withIndex()) {
            val s = (cue.startMs + delta).coerceAtLeast(0L)
            val e = (cue.endMs + delta).coerceAtLeast(0L)
            sb.append(idx).append('\n')
            sb.append(formatTime(s, toVtt)).append(" --> ").append(formatTime(e, toVtt)).append('\n')
            sb.append(cue.text.replace("&", "&amp;")).append("\n\n")
        }
        return sb.toString()
    }

    private fun toMillis(hStr: String, mStr: String, sStr: String, msStr: String): Long {
        val h = hStr.toLongOrNull() ?: 0L
        val m = mStr.toLongOrNull() ?: 0L
        val s = sStr.toLongOrNull() ?: 0L
        val msPadded = when (msStr.length) {
            1 -> msStr + "00"
            2 -> msStr + "0"
            else -> msStr.take(3)
        }
        val ms = msPadded.toLongOrNull() ?: 0L
        return ((h * 3600L) + (m * 60L) + s) * 1000L + ms
    }

    fun formatTime(ms: Long, vtt: Boolean): String {
        val clamped = ms.coerceAtLeast(0L)
        val hours = (clamped / 3_600_000L) % 24L
        val mins = (clamped / 60_000L) % 60L
        val secs = (clamped / 1_000L) % 60L
        val millis = clamped % 1_000L
        val sep = if (vtt) '.' else ','
        return String.format(Locale.US, "%02d:%02d:%02d%c%03d", hours, mins, secs, sep, millis)
    }
}
