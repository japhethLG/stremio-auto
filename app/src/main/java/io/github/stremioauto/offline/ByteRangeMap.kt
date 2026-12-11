package io.github.stremioauto.offline

import io.github.stremioauto.data.stremioJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class ByteSpan(val start: Long, val endExclusive: Long) {
    val length: Long get() = (endExclusive - start).coerceAtLeast(0L)
}

/**
 * Thread-safe merged half-open byte interval set `[start, endExclusive)` used to track
 * progressive HTTP downloads and mid-watch teed byte ranges.
 */
class ByteRangeMap(initial: List<ByteSpan> = emptyList()) {
    private val spans = ArrayList<ByteSpan>()

    init {
        for (s in initial) {
            if (s.endExclusive > s.start && s.start >= 0L) {
                addLocked(s.start, s.endExclusive)
            }
        }
    }

    @Synchronized
    fun add(start: Long, endExclusive: Long) {
        if (endExclusive <= start || start < 0L) return
        addLocked(start, endExclusive)
    }

    private fun addLocked(start: Long, endExclusive: Long) {
        var newStart = start
        var newEnd = endExclusive
        var i = 0
        while (i < spans.size) {
            val cur = spans[i]
            if (cur.endExclusive < newStart) {
                i++
                continue
            }
            if (cur.start > newEnd) {
                break
            }
            newStart = minOf(newStart, cur.start)
            newEnd = maxOf(newEnd, cur.endExclusive)
            spans.removeAt(i)
        }
        spans.add(i, ByteSpan(newStart, newEnd))
    }

    @Synchronized
    fun contains(offset: Long): Boolean {
        if (offset < 0L) return false
        for (s in spans) {
            if (offset < s.start) return false
            if (offset < s.endExclusive) return true
        }
        return false
    }

    /** Number of contiguous bytes available locally starting at [offset]. */
    @Synchronized
    fun availableFrom(offset: Long): Long {
        if (offset < 0L) return 0L
        for (s in spans) {
            if (offset < s.start) return 0L
            if (offset < s.endExclusive) return s.endExclusive - offset
        }
        return 0L
    }

    @Synchronized
    fun totalCoveredBytes(): Long {
        var sum = 0L
        for (s in spans) sum += s.length
        return sum
    }

    /**
     * Returns the first missing contiguous range within `[fromOffset, limitExclusive)`, or null if
     * that entire window is already covered.
     */
    @Synchronized
    fun firstMissingRange(fromOffset: Long, limitExclusive: Long): ByteSpan? {
        val start = fromOffset.coerceAtLeast(0L)
        if (limitExclusive <= start) return null
        var cursor = start
        for (s in spans) {
            if (s.endExclusive <= cursor) continue
            if (s.start >= limitExclusive) break
            if (s.start > cursor) {
                return ByteSpan(cursor, minOf(s.start, limitExclusive))
            }
            cursor = maxOf(cursor, s.endExclusive)
            if (cursor >= limitExclusive) return null
        }
        return if (cursor < limitExclusive) ByteSpan(cursor, limitExclusive) else null
    }

    @Synchronized
    fun isComplete(totalLength: Long): Boolean {
        if (totalLength <= 0L) return false
        return spans.size == 1 && spans[0].start == 0L && spans[0].endExclusive >= totalLength
    }

    @Synchronized
    fun snapshot(): List<ByteSpan> = spans.toList()

    @Synchronized
    fun clear() {
        spans.clear()
    }

    fun toJson(): String = stremioJson.encodeToString(snapshot())

    companion object {
        fun fromJson(raw: String): ByteRangeMap = runCatching {
            val list = stremioJson.decodeFromString<List<ByteSpan>>(raw)
            ByteRangeMap(list)
        }.getOrElse { ByteRangeMap() }
    }
}
