package io.github.stremioauto.server

import java.io.ByteArrayOutputStream

sealed class BValue {
    data class BInt(val value: Long) : BValue()
    class BBytes(val bytes: ByteArray) : BValue() {
        fun asString(): String = bytes.toString(Charsets.UTF_8)
        override fun equals(other: Any?): Boolean = other is BBytes && bytes.contentEquals(other.bytes)
        override fun hashCode(): Int = bytes.contentHashCode()
        override fun toString(): String = "BBytes(${bytes.size})"
    }
    data class BList(val items: List<BValue>) : BValue()
    data class BDict(val entries: LinkedHashMap<String, BValue>) : BValue() {
        operator fun get(key: String): BValue? = entries[key]
        fun getString(key: String): String? = (entries[key] as? BBytes)?.asString()
        fun getBytes(key: String): ByteArray? = (entries[key] as? BBytes)?.bytes
        fun getLong(key: String): Long? = (entries[key] as? BInt)?.value
        fun getList(key: String): List<BValue>? = (entries[key] as? BList)?.items
        fun getDict(key: String): BDict? = entries[key] as? BDict
    }
}

data class DecodedBencode(
    val value: BValue,
    val consumedBytes: Int,
    val rawInfoSlice: ByteArray? = null,
)

object Bencode {
    fun decode(data: ByteArray, offset: Int = 0): BValue = decodeDetailed(data, offset).value

    fun decodeDetailed(data: ByteArray, offset: Int = 0): DecodedBencode {
        var pos = offset
        var infoSlice: ByteArray? = null

        fun readValue(captureInfo: Boolean): BValue {
            if (pos >= data.size) throw IllegalArgumentException("Unexpected EOF in bencode at $pos")
            return when (val b = data[pos].toInt().toChar()) {
                'i' -> {
                    pos++
                    val end = indexOf(data, pos, 'e'.code.toByte())
                    if (end < 0) throw IllegalArgumentException("Unterminated bencode int at $pos")
                    val numStr = String(data, pos, end - pos, Charsets.US_ASCII)
                    pos = end + 1
                    BValue.BInt(numStr.toLong())
                }
                'l' -> {
                    pos++
                    val list = mutableListOf<BValue>()
                    while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                        list.add(readValue(false))
                    }
                    if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode list")
                    pos++
                    BValue.BList(list)
                }
                'd' -> {
                    pos++
                    val map = LinkedHashMap<String, BValue>()
                    while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                        val keyVal = readValue(false) as? BValue.BBytes
                            ?: throw IllegalArgumentException("Bencode dict key must be bytes")
                        val key = keyVal.asString()
                        val valStart = pos
                        val value = readValue(false)
                        val valEnd = pos
                        if (captureInfo && key == "info" && infoSlice == null) {
                            infoSlice = data.copyOfRange(valStart, valEnd)
                        }
                        map[key] = value
                    }
                    if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode dict")
                    pos++
                    BValue.BDict(map)
                }
                in '0'..'9' -> {
                    val colon = indexOf(data, pos, ':'.code.toByte())
                    if (colon < 0) throw IllegalArgumentException("Unterminated bencode string length at $pos")
                    val len = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
                    val start = colon + 1
                    if (len < 0 || start + len > data.size) {
                        throw IllegalArgumentException("Bencode string length out of bounds: $len at $start")
                    }
                    val bytes = data.copyOfRange(start, start + len)
                    pos = start + len
                    BValue.BBytes(bytes)
                }
                else -> throw IllegalArgumentException("Invalid bencode token '$b' at $pos")
            }
        }

        val root = readValue(captureInfo = true)
        return DecodedBencode(root, pos - offset, infoSlice)
    }

    fun encode(value: BValue): ByteArray {
        val out = ByteArrayOutputStream()
        writeValue(value, out)
        return out.toByteArray()
    }

    fun dictOf(vararg pairs: Pair<String, BValue>): BValue.BDict {
        val map = LinkedHashMap<String, BValue>()
        for ((k, v) in pairs) map[k] = v
        return BValue.BDict(map)
    }

    fun bytes(str: String): BValue.BBytes = BValue.BBytes(str.toByteArray(Charsets.UTF_8))
    fun bytes(raw: ByteArray): BValue.BBytes = BValue.BBytes(raw)
    fun int(v: Long): BValue.BInt = BValue.BInt(v)
    fun int(v: Int): BValue.BInt = BValue.BInt(v.toLong())
    fun list(items: List<BValue>): BValue.BList = BValue.BList(items)

    private fun writeValue(v: BValue, out: ByteArrayOutputStream) {
        when (v) {
            is BValue.BInt -> {
                out.write('i'.code)
                out.write(v.value.toString().toByteArray(Charsets.US_ASCII))
                out.write('e'.code)
            }
            is BValue.BBytes -> {
                out.write(v.bytes.size.toString().toByteArray(Charsets.US_ASCII))
                out.write(':'.code)
                out.write(v.bytes)
            }
            is BValue.BList -> {
                out.write('l'.code)
                for (item in v.items) writeValue(item, out)
                out.write('e'.code)
            }
            is BValue.BDict -> {
                out.write('d'.code)
                // BEP-3 requires dictionary keys sorted as raw byte strings
                val sortedKeys = v.entries.keys.sortedWith { a, b ->
                    compareUnsignedBytes(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
                }
                for (k in sortedKeys) {
                    val kb = k.toByteArray(Charsets.UTF_8)
                    out.write(kb.size.toString().toByteArray(Charsets.US_ASCII))
                    out.write(':'.code)
                    out.write(kb)
                    writeValue(v.entries.getValue(k), out)
                }
                out.write('e'.code)
            }
        }
    }

    private fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val min = minOf(a.size, b.size)
        for (i in 0 until min) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private fun indexOf(data: ByteArray, from: Int, target: Byte): Int {
        for (i in from until data.size) {
            if (data[i] == target) return i
        }
        return -1
    }
}
