package io.github.stremioauto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UpdatesTest {
    private val sha = "a".repeat(64)
    private fun info(code: Int = 20, sha256: String = sha, apk: String = "StremioAuto.apk", size: Long = 21_000_000) =
        """{"versionCode":$code,"versionName":"0.$code","size":$size,"sha256":"$sha256","apk":"$apk","notes":["Fix a thing"],"extra":1}"""

    @Test fun parsesTheReleaseWorkflowsVersionJson() {
        val parsed = Updates.parse(info())
        assertNotNull(parsed)
        val r = parsed!!
        assertEquals(20, r.versionCode)
        assertEquals("0.20", r.versionName)
        assertEquals(listOf("Fix a thing"), r.notes)
    }

    @Test fun rejectsWhatIsNotARelease() {
        assertNull(Updates.parse(null))
        assertNull(Updates.parse(""))
        assertNull(Updates.parse("<html>Not Found</html>"))
        assertNull(Updates.parse(info(code = 0)))
        assertNull(Updates.parse(info(sha256 = "xyz")))
        assertNull(Updates.parse(info(sha256 = "A".repeat(64))))
        assertNull(Updates.parse(info(apk = "../evil.apk")))
        assertNull(Updates.parse(info(size = 0)))
    }

    @Test fun offersOnlyANewerReleaseThatWasNotSkipped() {
        val r = Updates.parse(info(code = 20))
        assertTrue(Updates.shouldOffer(r, currentCode = 16, skippedCode = 0))
        assertFalse(Updates.shouldOffer(r, currentCode = 20, skippedCode = 0))
        assertFalse(Updates.shouldOffer(r, currentCode = 21, skippedCode = 0))
        assertFalse(Updates.shouldOffer(r, currentCode = 16, skippedCode = 20))
        assertTrue(Updates.shouldOffer(r, currentCode = 16, skippedCode = 18))
        assertFalse(Updates.shouldOffer(null, currentCode = 16, skippedCode = 0))
    }

    @Test fun downloadsThatExactReleasesApk() {
        assertEquals(
            "https://github.com/japhethLG/stremio-auto/releases/download/v0.20/StremioAuto.apk",
            Updates.apkUrl(Updates.parse(info(code = 20))!!),
        )
    }

    @Test fun checksOnEveryOpenButNotTwiceInAMinute() {
        val s = 1000L
        assertTrue(Updates.dueForCheck(now = 600 * s, checkedAt = 0))
        assertFalse(Updates.dueForCheck(now = 600 * s, checkedAt = 590 * s))
        assertTrue(Updates.dueForCheck(now = 650 * s, checkedAt = 590 * s))
        assertTrue(Updates.dueForCheck(now = 100 * s, checkedAt = 590 * s)) // the clock went back
        assertTrue(Updates.dueForCheck(now = 600 * s, checkedAt = 599 * s, gapMs = 0)) // the background check
    }

    @Test fun announcesEachReleaseOnce() {
        val r = Updates.parse(info(code = 20))!!
        assertTrue(Updates.shouldNotify(r, notifiedCode = 0))
        assertTrue(Updates.shouldNotify(r, notifiedCode = 19))
        assertFalse(Updates.shouldNotify(r, notifiedCode = 20))
    }

    @Test fun sha256OfAFile() {
        val f = File.createTempFile("update", ".apk").apply { writeText("abc"); deleteOnExit() }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Updates.sha256Hex(f))
    }
}
