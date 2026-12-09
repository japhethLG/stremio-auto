package io.github.stremioauto.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BencodeAndMetainfoTest {

    @Test
    fun bencodeRoundTripHandlesIntsBytesListsAndSortedDicts() {
        val original = BValue.BDict(
            linkedMapOf(
                "z" to BValue.BInt(-42L),
                "a" to BValue.BBytes("hello\u0000world".toByteArray(Charsets.ISO_8859_1)),
                "m" to BValue.BList(listOf(BValue.BInt(0), BValue.BBytes("x".toByteArray()))),
            ),
        )
        val encoded = Bencode.encode(original)
        // Keys must be lexicographically sorted: a, m, z
        val asAscii = String(encoded, Charsets.ISO_8859_1)
        assertTrue("Expected sorted keys in $asAscii", asAscii.indexOf("1:a") < asAscii.indexOf("1:m"))
        assertTrue("Expected sorted keys in $asAscii", asAscii.indexOf("1:m") < asAscii.indexOf("1:z"))

        val decoded = Bencode.decode(encoded) as BValue.BDict
        assertEquals(-42L, (decoded["z"] as BValue.BInt).value)
        assertArrayEquals(
            "hello\u0000world".toByteArray(Charsets.ISO_8859_1),
            (decoded["a"] as BValue.BBytes).bytes,
        )
        assertEquals(2, (decoded["m"] as BValue.BList).items.size)
    }

    @Test
    fun metainfoCreateAndParseSingleAndMultiFileMatchesExactInfoSha1() {
        val f1 = ByteArray(1024) { (it * 7).toByte() }
        val f2 = ByteArray(40_000) { (it * 13 + 3).toByte() }

        val (singleTorrent, _) = TorrentMetainfo.createTorrentBytes(
            name = "clip.mp4",
            files = listOf("clip.mp4" to f1),
            pieceLength = 16_384,
            trackers = listOf("http://127.0.0.1:9999/announce"),
        )
        val singleMeta = TorrentMetainfo.fromTorrentBytes(singleTorrent)
        assertEquals("clip.mp4", singleMeta.name)
        assertEquals(1, singleMeta.files.size)
        assertEquals(1024L, singleMeta.totalLength)
        assertEquals(1, singleMeta.pieceCount)
        assertArrayEquals(TorrentMetainfo.sha1(singleMeta.rawInfoBytes), singleMeta.infoHashBytes)
        assertEquals(listOf("http://127.0.0.1:9999/announce"), singleMeta.trackers)

        val (multiTorrent, _) = TorrentMetainfo.createTorrentBytes(
            name = "pack",
            files = listOf("readme.txt" to f1, "sub/movie.mkv" to f2),
            pieceLength = 16_384,
            trackers = listOf("http://127.0.0.1:9999/announce", "udp://tracker.example:80"),
        )
        val multiMeta = TorrentMetainfo.fromTorrentBytes(multiTorrent)
        assertEquals("pack", multiMeta.name)
        assertEquals(2, multiMeta.files.size)
        assertEquals("readme.txt", multiMeta.files[0].name)
        assertEquals("movie.mkv", multiMeta.files[1].name)
        assertEquals("pack/sub/movie.mkv", multiMeta.files[1].path)
        assertEquals(0L, multiMeta.files[0].offset)
        assertEquals(1024L, multiMeta.files[1].offset)
        assertEquals(41_024L, multiMeta.totalLength)
        assertEquals(3, multiMeta.pieceCount)
        assertEquals(multiMeta.infoHashHex, TorrentMetainfo.fromInfoBytes(multiMeta.rawInfoBytes).infoHashHex)
    }

    @Test
    fun guessFileIdxAndFileMustIncludeAndRangeParserMatchEngineFs() {
        val files = listOf(
            TorrentFileEntry(0, "readme.txt", "pack/readme.txt", 200, 0),
            TorrentFileEntry(1, "Show.S01E01.mp4", "pack/Show.S01E01.mp4", 100_000, 200),
            TorrentFileEntry(2, "Show.S01E02.mkv", "pack/Show.S01E02.mkv", 250_000, 100_200),
            TorrentFileEntry(3, "Extras.bin", "pack/Extras.bin", 999_999, 350_200),
        )
        // Largest media file ignores .bin and .txt
        assertEquals(2, EngineHelpers.guessFileIdx(files))
        // Episode filter picks S01E01 even though S01E02 is larger
        assertEquals(1, EngineHelpers.guessFileIdx(files, season = 1, episode = 1))
        // Regex fileMustInclude with /pattern/flags
        assertEquals(1, EngineHelpers.matchFileMustInclude(files, listOf("/s01e01/i")))
        assertNull(EngineHelpers.matchFileMustInclude(files, listOf("/nonexistent/i")))

        // Byte range parsing
        assertEquals(ByteRangeResult.None, EngineHelpers.parseByteRange(null, 1000))
        assertEquals(ByteRangeResult.Satisfiable(0, 99), EngineHelpers.parseByteRange("bytes=0-99", 1000))
        assertEquals(ByteRangeResult.Satisfiable(500, 999), EngineHelpers.parseByteRange("bytes=500-", 1000))
        assertEquals(ByteRangeResult.Satisfiable(900, 999), EngineHelpers.parseByteRange("bytes=-100", 1000))
        assertEquals(ByteRangeResult.Satisfiable(0, 999), EngineHelpers.parseByteRange("bytes=0-99999", 1000))
        assertEquals(ByteRangeResult.Unsatisfiable, EngineHelpers.parseByteRange("bytes=1000-1001", 1000))
    }

    @Test
    fun subtitlesConverterFormatsVttAndSrtWithOffsetAndEscaping() {
        val srt = """
            1
            00:00:01,250 --> 00:00:03,500
            Tom & Jerry

            2
            00:00:05,000 --> 00:00:07,000
            Line one
            Line two
        """.trimIndent()

        val vtt = SubtitlesConverter.convert(srt, toVtt = true, offsetMs = 1500)!!
        assertEquals(
            "WEBVTT\n\n0\n00:00:02.750 --> 00:00:05.000\nTom &amp; Jerry\n\n1\n00:00:06.500 --> 00:00:08.500\nLine one\nLine two\n\n",
            vtt,
        )

        val outSrt = SubtitlesConverter.convert(srt, toVtt = false, offsetMs = null)!!
        assertEquals(
            "0\n00:00:01,250 --> 00:00:03,500\nTom &amp; Jerry\n\n1\n00:00:05,000 --> 00:00:07,000\nLine one\nLine two\n\n",
            outSrt,
        )
        assertNull(SubtitlesConverter.convert("not a subtitle file", toVtt = true))
    }
}
