package io.github.stremioauto.ui

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import io.github.stremioauto.AppGraph
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.MetaPreview
import io.github.stremioauto.data.Video

/** The root sections, as in Stremio's bottom bar (phone) and side rail (car). */
enum class BrowseTab { HOME, DISCOVER, LIBRARY, ADDONS }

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

    /** The section whose page is at the root of the stack. */
    var currentTab: BrowseTab = BrowseTab.HOME
        private set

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

    /**
     * Shows a section. Re-selecting the section that is already open pops back to its root;
     * [catalogKey] opens Discover on that catalog (a row's SEE ALL).
     */
    fun openTab(tab: BrowseTab, catalogKey: String? = null) {
        val root = stack.firstOrNull()
        if (tab == currentTab && root != null && root.pageId == pageIdFor(tab)) {
            popToRoot()
            if (catalogKey != null) {
                (root as? DiscoverPage)?.selectCatalog(catalogKey)
                if (catalogKey == LibraryPage.SECTION_DOWNLOADS) {
                    (root as? LibraryPage)?.selectDownloadsTab()
                }
            }
            return
        }
        currentTab = tab
        replaceRoot(
            when (tab) {
                BrowseTab.HOME -> HomePage(context, this)
                BrowseTab.DISCOVER -> DiscoverPage(context, this, catalogKey)
                BrowseTab.LIBRARY -> LibraryPage(context, this, initialSection = catalogKey)
                BrowseTab.ADDONS -> AddonsPage(context, this)
            },
        )
    }

    private fun pageIdFor(tab: BrowseTab): String = when (tab) {
        BrowseTab.HOME -> "home"
        BrowseTab.DISCOVER -> "discover"
        BrowseTab.LIBRARY -> "library"
        BrowseTab.ADDONS -> "addons"
    }

    fun openAddonsWithInstall(manifestUrl: String) {
        openTab(BrowseTab.ADDONS)
        (current as? AddonsPage)?.promptInstallFromUrl(manifestUrl)
    }

    fun openSearch(query: String) {
        app.settings.addSearchHistory(query)
        val cur = current
        if (cur is SearchResultsPage) {
            stack.removeAt(stack.lastIndex)
            cur.onHidden()
            cur.release()
            container.removeView(cur.view)
        }
        push(SearchResultsPage(context, this, query))
    }

    fun openDetail(preview: MetaPreview) {
        push(DetailPage(context, this, preview.type, preview.id, preview.name, preview.poster, preview.formattedRating()))
    }

    fun openDetail(type: String, id: String, name: String, poster: String? = null, imdbRating: String? = null) {
        push(DetailPage(context, this, type, id, name, poster, imdbRating))
    }

    fun openStreams(meta: MetaDetail, video: Video? = null) {
        push(StreamsPage(context, this, meta, video))
    }
}
