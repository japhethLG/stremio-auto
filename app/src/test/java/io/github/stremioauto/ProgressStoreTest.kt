package io.github.stremioauto

import io.github.stremioauto.data.InMemoryProgressStorage
import io.github.stremioauto.data.LibraryItem
import io.github.stremioauto.data.LibraryState
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.ProgressStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressStoreTest {
    private fun req(videoId: String, metaId: String = videoId, stream: String = """{"url":"https://x/1.mp4"}""") =
        PlayRequest(
            metaId = metaId,
            type = "movie",
            videoId = videoId,
            name = "Movie $metaId",
            streamJson = stream,
            addonName = "Addon A",
        )

    @Test
    fun resumeAndWatchedThresholds() {
        var now = 1_000L
        val store = ProgressStore(InMemoryProgressStorage(), clockMs = { now }, resumeMinMs = 3_000L)
        val r = req("tt1")

        // Below resume threshold: saved in Continue Watching, but resume starts at 0
        store.record(r, 2_000L, 100_000L)
        assertEquals(0L, store.resumePositionMs("tt1", r.streamJson))
        assertEquals(1, store.localEntries().size)

        // Above resume threshold: resumes for same stream, 0 for different stream
        now = 2_000L
        store.record(r, 15_000L, 100_000L)
        assertEquals(15_000L, store.resumePositionMs("tt1", r.streamJson))
        assertEquals(0L, store.resumePositionMs("tt1", """{"url":"https://x/other.mp4"}"""))

        // >= 92%: marked watched and removed from Continue Watching
        now = 3_000L
        store.record(r, 92_000L, 100_000L)
        assertNull(store.get("tt1"))
        assertTrue(store.localEntries().isEmpty())
    }

    @Test
    fun mergesLocalAndAccountLibraryWithLocalPrecedence() {
        val store = ProgressStore(InMemoryProgressStorage(), clockMs = { 1_700_000_000_000L })
        store.record(req("tt1:1:2", metaId = "tt1"), 25_000L, 100_000L)

        val remote = listOf(
            // Same metaId as local -> local wins
            LibraryItem(
                id = "tt1",
                name = "Remote Show",
                type = "series",
                state = LibraryState(timeOffset = 5_000L, duration = 100_000L, videoId = "tt1:1:1", lastWatched = "2026-01-01T00:00:00Z"),
            ),
            // Different metaId, active progress -> included
            LibraryItem(
                id = "tt2",
                name = "Remote Movie",
                type = "movie",
                state = LibraryState(timeOffset = 30_000L, duration = 100_000L, videoId = "tt2", lastWatched = "2026-06-01T00:00:00Z"),
            ),
            // Removed -> excluded
            LibraryItem(
                id = "tt3",
                name = "Removed",
                type = "movie",
                removed = true,
                state = LibraryState(timeOffset = 30_000L, duration = 100_000L),
            ),
            // Watched >= 92% -> excluded
            LibraryItem(
                id = "tt4",
                name = "Watched",
                type = "movie",
                state = LibraryState(timeOffset = 95_000L, duration = 100_000L),
            ),
        )

        val merged = store.mergeWithLibrary(remote)
        assertEquals(2, merged.size)
        // tt2 has newer timestamp (2026 vs 2023)
        assertEquals("tt2", merged[0].metaId)
        assertTrue(merged[0].fromAccount)
        assertEquals("tt1", merged[1].metaId)
        assertEquals("tt1:1:2", merged[1].videoId)
    }

    @Test
    fun tracksWatchedStateDismissContinueWatchingAndLatestForMeta() {
        var now = 1_000L
        val store = ProgressStore(InMemoryProgressStorage(), clockMs = { now })

        store.record(req("tt9:1:1", metaId = "tt9"), 10_000L, 100_000L)
        now = 2_000L
        store.record(req("tt9:1:2", metaId = "tt9"), 20_000L, 100_000L)
        assertEquals("tt9:1:2", store.latestForMeta("tt9")?.videoId)

        // Dismiss removes from continue watching WITHOUT marking watched
        store.dismissContinueWatching("tt9:1:2")
        assertNull(store.get("tt9:1:2"))
        assertFalse(store.isVideoWatched("tt9:1:2"))
        assertEquals("tt9:1:1", store.latestForMeta("tt9")?.videoId)

        // Mark watched persists watched state and removes continue watching entry
        store.markWatched("tt9:1:1")
        assertTrue(store.isVideoWatched("tt9:1:1"))
        assertNull(store.get("tt9:1:1"))
        assertTrue("tt9:1:1" in store.watchedIds())

        // Mark unwatched clears watched flag
        store.markUnwatched("tt9:1:1")
        assertFalse(store.isVideoWatched("tt9:1:1"))

        // Recording >= 92% marks watched; rewatching clears watched
        store.record(req("tt10"), 95_000L, 100_000L)
        assertTrue(store.isVideoWatched("tt10"))
        store.record(req("tt10"), 5_000L, 100_000L)
        assertFalse(store.isVideoWatched("tt10"))
    }
}
