package io.github.stremioauto

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stremioauto.car.CarSurfaceHost
import io.github.stremioauto.data.Settings
import org.junit.Assert.assertTrue
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

object E2E {
    private const val TAG = "E2E"

    val inst get() = InstrumentationRegistry.getInstrumentation()
    val targetCtx: Context get() = inst.targetContext

    fun runOnMain(block: () -> Unit) {
        inst.runOnMainSync(block)
    }

    fun <T> callOnMain(block: () -> T): T {
        val ref = AtomicReference<T>()
        val err = AtomicReference<Throwable>()
        inst.runOnMainSync {
            try {
                ref.set(block())
            } catch (t: Throwable) {
                err.set(t)
            }
        }
        err.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return ref.get() as T
    }

    fun configureFake(
        fake: FakeStremio,
        serverUrlOverride: String? = null,
        useBuiltInServer: Boolean = false,
    ) {
        val ctx = targetCtx
        ctx.getSharedPreferences(Settings.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val settings = Settings(ctx)
        settings.apiBase = fake.apiBase
        settings.useBuiltInServer = useBuiltInServer
        settings.serverUrl = serverUrlOverride ?: fake.serverUrl
        AppGraph.resetForTest()
        CarLink.resetForTest()
    }

    fun isLiveEnabled(): Boolean =
        InstrumentationRegistry.getArguments().getString("live") == "1"

    fun waitUntil(
        timeoutMs: Long = 15_000L,
        pollMs: Long = 100L,
        desc: String = "condition",
        onMain: Boolean = true,
        cond: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastError: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val ok = try {
                if (onMain) callOnMain(cond) else cond()
            } catch (t: Throwable) {
                lastError = t
                false
            }
            if (ok) return
            Thread.sleep(pollMs)
        }
        val extra = lastError?.let { " (last error: ${it.message})" }.orEmpty()
        throw AssertionError("Timed out after ${timeoutMs}ms waiting for: $desc$extra")
    }

    fun findByTag(root: View?, tag: String): View? {
        if (root == null || root.visibility != View.VISIBLE) return null
        if (root.tag == tag) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByTag(root.getChildAt(i), tag)?.let { return it }
            }
        }
        return null
    }

    fun findAllByTagPrefix(root: View?, prefix: String): List<View> {
        val out = mutableListOf<View>()
        fun walk(v: View?) {
            if (v == null || v.visibility != View.VISIBLE) return
            val t = v.tag as? String
            if (t != null && t.startsWith(prefix)) out.add(v)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(root)
        return out
    }

    fun findByDescContains(root: View?, needle: String): View? {
        if (root == null || root.visibility != View.VISIBLE) return null
        val d = root.contentDescription?.toString()
        if (d != null && d.contains(needle, ignoreCase = true)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findByDescContains(root.getChildAt(i), needle)?.let { return it }
            }
        }
        return null
    }

    fun findTextContains(root: View?, needle: String): TextView? {
        if (root == null || root.visibility != View.VISIBLE) return null
        if (root is TextView && root.text?.toString()?.contains(needle, ignoreCase = true) == true) {
            return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findTextContains(root.getChildAt(i), needle)?.let { return it }
            }
        }
        return null
    }

    fun centerOf(root: View, target: View): Pair<Float, Float> {
        val rLoc = IntArray(2)
        val tLoc = IntArray(2)
        root.getLocationOnScreen(rLoc)
        target.getLocationOnScreen(tLoc)
        val cx = (tLoc[0] - rLoc[0]) + target.width / 2f
        val cy = (tLoc[1] - rLoc[1]) + target.height / 2f
        return cx to cy
    }

    fun assertNotBlank(bmp: Bitmap, label: String = "") {
        val w = bmp.width
        val h = bmp.height
        assertTrue("Bitmap $label has zero size ($w x $h)", w > 0 && h > 0)
        val base = bmp.getPixel(2.coerceAtMost(w - 1), 2.coerceAtMost(h - 1))
        val br = (base shr 16) and 0xFF
        val bg = (base shr 8) and 0xFF
        val bb = base and 0xFF
        val cols = 24
        val rows = 24
        var total = 0
        var diff = 0
        for (ry in 0 until rows) {
            val y = ((ry + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
            for (cx in 0 until cols) {
                val x = ((cx + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                val p = bmp.getPixel(x, y)
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                total++
                if (abs(pr - br) + abs(pg - bg) + abs(pb - bb) > 16) diff++
            }
        }
        val ratio = diff.toFloat() / total.toFloat()
        assertTrue(
            "Frame '$label' appears blank (only ${(ratio * 100).toInt()}% of pixels differ from corner color #${Integer.toHexString(base)})",
            ratio >= 0.02f,
        )
    }

    fun shot(name: String, bmp: Bitmap) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/stremio-auto-e2e")
        }
        val resolver = targetCtx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        resolver.openOutputStream(uri)?.use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        Log.i(TAG, "saved shot $name.png (${bmp.width}x${bmp.height})")
    }

    fun phoneShot(name: String) {
        val bmp = inst.uiAutomation.takeScreenshot() ?: return
        try {
            shot(name, bmp)
        } finally {
            bmp.recycle()
        }
    }

    fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val padded = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888,
        )
        padded.copyPixelsFromBuffer(buffer)
        if (rowPadding == 0) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }
}

class CarHarness(
    val width: Int = 800,
    val height: Int = 480,
    val dpi: Int = 160,
) : Closeable {
    private val readerThread = HandlerThread("car-frame-reader").apply { start() }
    private val readerHandler = Handler(readerThread.looper)
    private val reader: ImageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 5)
    private val latestLock = Any()
    private var latestBitmap: Bitmap? = null
    @Volatile private var isClosed = false

    val host: CarSurfaceHost

    init {
        reader.setOnImageAvailableListener({ r ->
            synchronized(latestLock) {
                if (isClosed) return@setOnImageAvailableListener
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    val bmp = E2E.imageToBitmap(img)
                    latestBitmap?.recycle()
                    latestBitmap = bmp
                } catch (_: IllegalStateException) {
                    // Reader closing concurrently
                } finally {
                    runCatching { img.close() }
                }
            }
        }, readerHandler)

        host = E2E.callOnMain {
            CarSurfaceHost(E2E.targetCtx).also { h ->
                h.attach(reader.surface, width, height, dpi)
            }
        }
    }

    fun captureFrame(timeoutMs: Long = 5_000L): Bitmap {
        // Nudge Presentation to redraw so we get an up-to-date frame even on static UI
        E2E.runOnMain { host.rootView?.invalidate() }
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            synchronized(latestLock) {
                latestBitmap?.let { bmp ->
                    if (!bmp.isRecycled) return bmp.copy(Bitmap.Config.ARGB_8888, false)
                }
            }
            Thread.sleep(60)
            E2E.runOnMain { host.rootView?.invalidate() }
        }
        throw AssertionError("No frame rendered to ImageReader within ${timeoutMs}ms")
    }

    fun shot(name: String, assertNonBlank: Boolean = true): Bitmap {
        Thread.sleep(250)
        val bmp = captureFrame()
        if (assertNonBlank) E2E.assertNotBlank(bmp, name)
        E2E.shot(name, bmp)
        return bmp
    }

    fun clickTag(tag: String, timeoutMs: Long = 12_000L) =
        tapWhenSettled("visible view with tag=$tag", timeoutMs) { root -> E2E.findByTag(root, tag) }

    /** Taps the view tagged [tag] inside the view tagged [parentTag] (a poster in one particular row). */
    fun clickTagIn(parentTag: String, tag: String, timeoutMs: Long = 12_000L) =
        tapWhenSettled("view tag=$tag inside $parentTag", timeoutMs) { root ->
            E2E.findByTag(E2E.findByTag(root, parentTag), tag)
        }

    /**
     * Waits until [find] gives a laid-out view whose center lies on screen and has not moved since
     * the previous poll (lists re-lay out as each addon answers), then taps that center.
     */
    private fun tapWhenSettled(desc: String, timeoutMs: Long, find: (View) -> View?) {
        var last: Pair<Float, Float>? = null
        var target: Pair<Float, Float>? = null
        E2E.waitUntil(timeoutMs, pollMs = 150L, desc = desc) {
            val root = host.rootView ?: return@waitUntil false
            val v = find(root)
            if (v == null || v.width <= 0 || v.height <= 0 || !v.isShown) {
                last = null
                return@waitUntil false
            }
            val c = E2E.centerOf(root, v)
            val onScreen = c.first in 0f..root.width.toFloat() && c.second in 0f..root.height.toFloat()
            val settled = onScreen && c == last
            last = c
            if (settled) target = c
            settled
        }
        E2E.runOnMain { target!!.let { (cx, cy) -> host.click(cx, cy) } }
    }

    /**
     * Scrolls the current page down (or up, for a negative [stepPx]) until the view tagged [tag] is
     * fully on screen, as a driver's swipes would, then returns.
     */
    fun scrollToTag(tag: String, stepPx: Float = 120f, maxSteps: Int = 25) {
        repeat(maxSteps) {
            val inView = E2E.callOnMain {
                val root = host.rootView ?: return@callOnMain false
                val v = E2E.findByTag(root, tag) ?: return@callOnMain false
                val (_, cy) = E2E.centerOf(root, v)
                v.isShown && cy - v.height / 2f >= 0f && cy + v.height / 2f <= root.height
            }
            if (inView) return
            E2E.runOnMain { host.scroll(0f, stepPx) }
            Thread.sleep(120)
        }
        throw AssertionError("view with tag=$tag never scrolled fully into view")
    }

    fun clickDescContains(needle: String, timeoutMs: Long = 12_000L) {
        E2E.waitUntil(timeoutMs, desc = "visible view desc contains '$needle'") {
            val v = E2E.findByDescContains(host.rootView, needle)
            v != null && v.width > 0 && v.height > 0
        }
        E2E.runOnMain {
            val root = host.rootView!!
            val target = E2E.findByDescContains(root, needle)!!
            val (cx, cy) = E2E.centerOf(root, target)
            host.click(cx, cy)
        }
    }

    override fun close() {
        isClosed = true
        E2E.runOnMain { host.release() }
        synchronized(latestLock) {
            reader.setOnImageAvailableListener(null, null)
            runCatching { reader.close() }
            latestBitmap?.recycle()
            latestBitmap = null
        }
        readerThread.quitSafely()
        runCatching { readerThread.join(1000) }
    }
}
