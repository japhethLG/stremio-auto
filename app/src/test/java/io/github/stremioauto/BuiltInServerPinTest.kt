package io.github.stremioauto

import io.github.stremioauto.server.BuiltInServerController
import io.github.stremioauto.server.StremioServer
import io.github.stremioauto.server.TorrentMetainfo
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuiltInServerPinTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var server: StremioServer? = null

    @After
    fun tearDown() {
        BuiltInServerController.attachServerForTest(null)
        server?.close()
        server = null
    }

    @Test
    fun pinnedEngineSurvivesOtherPlaybackStopAndCarDisconnectWhileUnpinnedIsRemoved() {
        val srv = StremioServer(
            cacheRoot = tmp.newFolder("srv_pin"),
            preferredPorts = listOf(0),
            enableDhtFallback = false,
            defaultTrackers = emptyList(),
        ).also {
            it.start()
            server = it
        }
        BuiltInServerController.attachServerForTest(srv)

        val (_, metaPinned) = TorrentMetainfo.createTorrentBytes(
            name = "pinned.mp4",
            files = listOf("pinned.mp4" to ByteArray(32_768) { 1 }),
            pieceLength = 16_384,
        )
        val (_, metaOther) = TorrentMetainfo.createTorrentBytes(
            name = "other.mp4",
            files = listOf("other.mp4" to ByteArray(32_768) { 2 }),
            pieceLength = 16_384,
        )
        val (_, metaThird) = TorrentMetainfo.createTorrentBytes(
            name = "third.mp4",
            files = listOf("third.mp4" to ByteArray(32_768) { 3 }),
            pieceLength = 16_384,
        )

        srv.seedTorrent(metaPinned, ByteArray(32_768) { 1 })
        srv.seedTorrent(metaOther, ByteArray(32_768) { 2 })
        srv.seedTorrent(metaThird, ByteArray(32_768) { 3 })

        val pinnedHash = metaPinned.infoHashHex
        val otherHash = metaOther.infoHashHex
        val thirdHash = metaThird.infoHashHex

        val pinnedEngine = BuiltInServerController.pinExistingEngineForTest(pinnedHash, 0)
        assertNotNull(pinnedEngine)
        assertTrue(BuiltInServerController.isPinned(pinnedHash))
        assertTrue(pinnedEngine!!.pinnedForDownload)

        // 1. Starting playback of another torrent tears down unpinned `third`, but MUST keep `pinned`!
        BuiltInServerController.onPlaybackStarted(otherHash)
        assertNotNull("Pinned engine must survive onPlaybackStarted(other)", srv.getEngine(pinnedHash))
        assertNull("Unpinned stale engine should be removed", srv.getEngine(thirdHash))

        // 2. Stopping playback of pinned hash must NOT pause or remove it!
        BuiltInServerController.onPlaybackStopped(pinnedHash)
        assertNotNull("Pinned engine must survive onPlaybackStopped", srv.getEngine(pinnedHash))
        assertFalse("Pinned engine must stay unpaused on stop", srv.getEngine(pinnedHash)!!.isPaused)

        // 3. Car disconnect must tear down unpinned `other` but leave `pinned` + server running!
        BuiltInServerController.onCarDisconnected()
        assertTrue("Server must remain running while pinned downloads exist", srv.isRunning)
        assertNotNull("Pinned engine must survive onCarDisconnected", srv.getEngine(pinnedHash))
        assertNull("Unpinned engine should be removed on car disconnect", srv.getEngine(otherHash))

        // 4. Unpinning cleans up the engine immediately when no cursors are open
        BuiltInServerController.unpinEngine(pinnedHash, destroyIfNoCursors = true, deleteCache = true)
        assertFalse(BuiltInServerController.isPinned(pinnedHash))
        assertNull("Unpinned idle engine should be removed", srv.getEngine(pinnedHash))
    }
}
