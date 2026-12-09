package io.github.stremioauto.server

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

data class TorrentFileEntry(
    val index: Int,
    val name: String,
    val path: String,
    val length: Long,
    val offset: Long,
)

class TorrentMetainfo(
    val infoHashHex: String,
    val infoHashBytes: ByteArray,
    val rawInfoBytes: ByteArray,
    val name: String,
    val pieceLength: Int,
    val pieceHashes: List<ByteArray>,
    val totalLength: Long,
    val files: List<TorrentFileEntry>,
    val trackers: List<String>,
) {
    val pieceCount: Int get() = pieceHashes.size

    fun pieceSize(index: Int): Int {
        if (index < 0 || index >= pieceCount) return 0
        val start = index.toLong() * pieceLength.toLong()
        return minOf(pieceLength.toLong(), totalLength - start).toInt().coerceAtLeast(0)
    }

    fun filePieceRange(file: TorrentFileEntry): IntRange {
        if (file.length <= 0L || pieceLength <= 0) return IntRange.EMPTY
        val startPiece = (file.offset / pieceLength).toInt()
        val endPiece = ((file.offset + file.length - 1L) / pieceLength).toInt().coerceAtMost(pieceCount - 1)
        return startPiece..endPiece
    }

    companion object {
        fun sha1(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(bytes)

        fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        fun fromHex(hex: String): ByteArray {
            val clean = hex.trim().lowercase()
            require(clean.length == 40) { "Invalid SHA-1 infoHash length: ${clean.length}" }
            return decodeHex(clean)
        }

        fun decodeHex(hex: String): ByteArray {
            val clean = hex.trim()
            require(clean.length % 2 == 0) { "Invalid hex length: ${clean.length}" }
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }

        fun fromTorrentBytes(bytes: ByteArray): TorrentMetainfo {
            val decoded = Bencode.decodeDetailed(bytes)
            val root = decoded.value as? BValue.BDict
                ?: throw IllegalArgumentException("Torrent root must be a dictionary")
            val rawInfo = decoded.rawInfoSlice
                ?: throw IllegalArgumentException("Torrent missing info dictionary")

            val trackers = linkedSetOf<String>()
            root.getString("announce")?.takeIf { it.isNotBlank() }?.let { trackers.add(it) }
            root.getList("announce-list")?.forEach { tier ->
                (tier as? BValue.BList)?.items?.forEach { url ->
                    (url as? BValue.BBytes)?.asString()?.takeIf { it.isNotBlank() }?.let { trackers.add(it) }
                }
            }
            return fromInfoBytes(rawInfo, trackers.toList())
        }

        fun fromInfoBytes(rawInfoBytes: ByteArray, trackers: List<String> = emptyList()): TorrentMetainfo {
            val info = Bencode.decode(rawInfoBytes) as? BValue.BDict
                ?: throw IllegalArgumentException("Torrent info must be a dictionary")
            val hashBytes = sha1(rawInfoBytes)
            val hashHex = toHex(hashBytes)
            val name = info.getString("name")?.takeIf { it.isNotBlank() } ?: hashHex
            val pieceLengthLong = info.getLong("piece length")
                ?: throw IllegalArgumentException("Missing piece length")
            require(pieceLengthLong in 1L..Int.MAX_VALUE.toLong()) { "Invalid piece length: $pieceLengthLong" }
            val pieceLength = pieceLengthLong.toInt()

            val piecesBlob = info.getBytes("pieces")
                ?: throw IllegalArgumentException("Missing pieces blob")
            require(piecesBlob.size % 20 == 0) { "Pieces blob size not divisible by 20: ${piecesBlob.size}" }
            val pieceHashes = List(piecesBlob.size / 20) { i ->
                piecesBlob.copyOfRange(i * 20, i * 20 + 20)
            }

            val filesList = info.getList("files")
            val entries = mutableListOf<TorrentFileEntry>()
            var offset = 0L
            if (filesList != null) {
                filesList.forEachIndexed { idx, el ->
                    val fd = el as? BValue.BDict ?: throw IllegalArgumentException("File entry $idx is not a dict")
                    val len = fd.getLong("length") ?: 0L
                    require(len >= 0L) { "Negative file length at index $idx: $len" }
                    val pathParts = fd.getList("path")?.mapNotNull { (it as? BValue.BBytes)?.asString() }.orEmpty()
                    val fileName = pathParts.lastOrNull() ?: "file_$idx"
                    val relPath = (listOf(name) + pathParts).joinToString("/")
                    entries.add(
                        TorrentFileEntry(
                            index = idx,
                            name = fileName,
                            path = relPath,
                            length = len,
                            offset = offset,
                        ),
                    )
                    offset += len
                }
            } else {
                val len = info.getLong("length")
                    ?: throw IllegalArgumentException("Single-file torrent missing length")
                require(len >= 0L) { "Negative file length: $len" }
                entries.add(
                    TorrentFileEntry(
                        index = 0,
                        name = name,
                        path = name,
                        length = len,
                        offset = 0L,
                    ),
                )
                offset = len
            }

            val expectedPieces = if (offset == 0L) 0 else ((offset + pieceLength - 1L) / pieceLength).toInt()
            require(pieceHashes.size >= expectedPieces) {
                "Torrent has ${pieceHashes.size} piece hashes but needs $expectedPieces for $offset bytes"
            }

            return TorrentMetainfo(
                infoHashHex = hashHex,
                infoHashBytes = hashBytes,
                rawInfoBytes = rawInfoBytes,
                name = name,
                pieceLength = pieceLength,
                pieceHashes = pieceHashes,
                totalLength = offset,
                files = entries,
                trackers = trackers,
            )
        }

        /**
         * Builds a valid BEP-3 `.torrent` byte array (single-file or multi-file) and returns both
         * the `.torrent` bytes and parsed [TorrentMetainfo].
         */
        fun createTorrentBytes(
            name: String,
            files: List<Pair<String, ByteArray>>,
            pieceLength: Int = 16384,
            trackers: List<String> = emptyList(),
        ): Pair<ByteArray, TorrentMetainfo> {
            require(files.isNotEmpty()) { "At least one file required" }
            require(pieceLength >= 1024) { "pieceLength too small: $pieceLength" }

            val allBytes = ByteArrayOutputStream()
            for ((_, data) in files) allBytes.write(data)
            val contiguous = allBytes.toByteArray()

            val piecesOut = ByteArrayOutputStream()
            var pos = 0
            while (pos < contiguous.size) {
                val end = minOf(pos + pieceLength, contiguous.size)
                piecesOut.write(sha1(contiguous.copyOfRange(pos, end)))
                pos = end
            }
            if (contiguous.isEmpty()) {
                piecesOut.write(sha1(ByteArray(0)))
            }

            val infoMap = LinkedHashMap<String, BValue>()
            infoMap["name"] = Bencode.bytes(name)
            infoMap["piece length"] = Bencode.int(pieceLength)
            infoMap["pieces"] = Bencode.bytes(piecesOut.toByteArray())
            if (files.size == 1 && files[0].first == name) {
                infoMap["length"] = Bencode.int(files[0].second.size.toLong())
            } else {
                infoMap["files"] = Bencode.list(
                    files.map { (path, data) ->
                        val parts = path.split('/').filter { it.isNotEmpty() }.map { Bencode.bytes(it) }
                        Bencode.dictOf(
                            "length" to Bencode.int(data.size.toLong()),
                            "path" to Bencode.list(parts),
                        )
                    },
                )
            }
            val infoDict = BValue.BDict(infoMap)
            val rootMap = LinkedHashMap<String, BValue>()
            if (trackers.isNotEmpty()) {
                rootMap["announce"] = Bencode.bytes(trackers.first())
                if (trackers.size > 1) {
                    rootMap["announce-list"] = Bencode.list(trackers.map { Bencode.list(listOf(Bencode.bytes(it))) })
                }
            }
            rootMap["info"] = infoDict
            val torrentBytes = Bencode.encode(BValue.BDict(rootMap))
            return torrentBytes to fromTorrentBytes(torrentBytes)
        }
    }
}
