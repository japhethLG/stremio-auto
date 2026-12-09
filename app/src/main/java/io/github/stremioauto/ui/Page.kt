package io.github.stremioauto.ui

import android.view.View

interface Page {
    val view: View
    val pageId: String
    fun onShown() {}
    fun onHidden() {}
    fun onBack(): Boolean = false
    fun scrollBy(dx: Int, dy: Int) {}
    fun onDoubleTap(x: Float, y: Float) {}
    fun release() {}
}
