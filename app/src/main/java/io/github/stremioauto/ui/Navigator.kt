package io.github.stremioauto.ui

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import io.github.stremioauto.AppGraph
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.MetaPreview
import io.github.stremioauto.data.Video

class Navigator(
    private val context: Context,
    private val container: FrameLayout,
    val config: UiConfig,
    val app: AppGraph.Container = AppGraph.get(context),
) {
    private val stack = ArrayList<Page>()

    val current: Page? get() = stack.lastOrNull()
    val depth: Int get() = stack.size
    val canGoBack: Boolean get() = stack.size > 1

    fun push(page: Page) {
        stack.lastOrNull()?.let { prev ->
            prev.view.visibility = View.GONE
            prev.onHidden()
        }
        stack.add(page)
        page.view.visibility = View.VISIBLE
        container.addView(page.view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        page.onShown()
        config.onStackChanged()
    }

    fun pop(): Boolean {
        val top = stack.lastOrNull() ?: return false
        if (top.onBack()) return true
        if (stack.size <= 1) return false
        stack.removeAt(stack.lastIndex)
        top.onHidden()
        top.release()
        container.removeView(top.view)
        stack.lastOrNull()?.let { next ->
            next.view.visibility = View.VISIBLE
            next.onShown()
        }
        config.onStackChanged()
        return true
    }

    fun replaceRoot(page: Page) {
        while (stack.isNotEmpty()) {
            val p = stack.removeAt(stack.lastIndex)
            p.onHidden()
            p.release()
            container.removeView(p.view)
        }
        push(page)
    }

    fun popToRoot() {
        while (stack.size > 1) {
            val p = stack.removeAt(stack.lastIndex)
            p.onHidden()
            p.release()
            container.removeView(p.view)
        }
        stack.lastOrNull()?.let { root ->
            root.view.visibility = View.VISIBLE
            root.onShown()
        }
        config.onStackChanged()
    }

    fun releaseAll() {
        while (stack.isNotEmpty()) {
            val p = stack.removeAt(stack.lastIndex)
            p.onHidden()
            p.release()
            container.removeView(p.view)
        }
    }

    fun openBoard(mode: BoardMode = BoardMode.HOME) {
        replaceRoot(BoardPage(context, this, mode))
    }

    fun openAddons() {
        replaceRoot(AddonsPage(context, this))
    }

    fun openSearch(query: String) {
        push(SearchResultsPage(context, this, query))
    }

    fun openDetail(preview: MetaPreview) {
        push(DetailPage(context, this, preview.type, preview.id, preview.name, preview.poster))
    }

    fun openDetail(type: String, id: String, name: String, poster: String? = null) {
        push(DetailPage(context, this, type, id, name, poster))
    }

    fun openStreams(meta: MetaDetail, video: Video? = null) {
        push(StreamsPage(context, this, meta, video))
    }
}
