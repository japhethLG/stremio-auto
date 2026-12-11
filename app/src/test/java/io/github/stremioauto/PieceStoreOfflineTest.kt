package io.github.stremioauto

import io.github.stremioauto.server.PieceStore
import io.github.stremioauto.server.TorrentMetainfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

class PieceStoreOfflineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun fileScopedMultiFileTorrentAllocatesOnlyTargetFileResumesAndExportsAtomically() {
        val rng = Random(42)
        // 3 files whose boundaries intentionally straddle piece boundaries (pieceLength = 16 KiB)
        val ep0 = ByteArray(25_000).also { rng.nextBytes(it) }
        val ep1 = ByteArray(50_000).also { rng.nextBytes(it) } // target episode!
        val ep2 = ByteArray(60_000).also { rng.nextBytes(it) }
        val allBytes = ep0 + ep1 + ep2

        val (_, meta) = TorrentMetainfo.createTorrentBytes(
            name = "SeasonPack",
            files = listOf(
                "S01E01.mkv" to ep0,
                "S01E02.mkv" to ep1,
                "S01E03.mkv" to ep2,
            ),
            pieceLength = 16_384,
        )
        val targetFile = meta.files[1]
        val targetRange = meta.filePieceRange(targetFile)
        val storageDir = tmp.newFolder("offline_ep1")

        // 1. Create file-scoped PieceStore for S01E02 only
        val store1 = PieceStore(
            metainfo = meta,
            cacheDir = storageDir,
            targetFileIndex = 1,
            customDir = storageDir,
        )
        store1.saveMetainfo(meta.rawInfoBytes)
        // Must allocate ONLY S01E02 length (50_000), NOT the 135_000 full season pack!
        assertEquals(ep1.size.toLong(), store1.backingFile.length())

        // Write first half of target pieces (including boundary piece straddling ep0 -> ep1)
        val piecesList = targetRange.toList()
        val half = piecesList.size / 2
        for (p in piecesList.take(half)) {
            val start = p * meta.pieceLength
            val len = meta.pieceSize(p)
            assertTrue("putPiece($p) should verify SHA-1", store1.putPiece(p, allBytes.copyOfRange(start, start + len)))
        }
        assertFalse(store1.isComplete())
        val verifiedBeforeClose = store1.verifiedCount()
        assertEquals(half, verifiedBeforeClose)
        // Close without deleting -> must persist state.bitfield
        store1.close(deleteFiles = false)

        // 2. Reload metainfo & PieceStore from disk -> verifies lossless resumption!
        val reloadedMeta = PieceStore.loadMetainfo(storageDir)
        assertNotNull("Expected persisted info.bencode", reloadedMeta)
        assertEquals(meta.infoHashHex, reloadedMeta!!.infoHashHex)

        val store2 = PieceStore(
            metainfo = reloadedMeta,
            cacheDir = storageDir,
            targetFileIndex = 1,
            customDir = storageDir,
        )
        assertEquals(verifiedBeforeClose, store2.verifiedCount())
        for (p in piecesList.take(half)) {
            assertTrue("Piece $p should still be verified after restart", store2.hasPiece(p))
        }

        // Write remaining pieces for S01E02 (including boundary piece straddling ep1 -> ep2)
        for (p in piecesList.drop(half)) {
            val start = p * meta.pieceLength
            val len = meta.pieceSize(p)
            assertTrue("putPiece($p) should verify SHA-1", store2.putPiece(p, allBytes.copyOfRange(start, start + len)))
        }
        assertTrue(store2.isComplete())
        assertEquals(ep1.size.toLong(), store2.verifiedBytesInFile(targetFile))

        // Read back full episode via readBlocking before export -> exact byte match!
        val readOut = ByteArray(ep1.size)
        var pos = 0
        while (pos < ep1.size) {
            val chunk = store2.readBlocking(targetFile.offset + pos, ep1.size - pos, 1000L) {}
            assertNotNull("Expected chunk at $pos", chunk)
            chunk!!.copyInto(readOut, pos)
            pos += chunk.size
        }
        assertArrayEquals("Streamed bytes from file-scoped PieceStore must match target episode", ep1, readOut)

        // 3. Export completed file -> atomic rename produces exact ep1 bytes!
        val destFile = File(storageDir, "media.mkv")
        assertTrue("exportFileTo should succeed", store2.exportFileTo(targetFile, destFile))
        assertTrue(destFile.isFile)
        assertArrayEquals(ep1, destFile.readBytes())
        assertFalse("media.part should be atomically renamed away", store2.backingFile.exists())
    }
}
