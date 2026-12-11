package io.github.stremioauto.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Search results as Stremio shows them: one poster row per catalog that matched ("Popular - Movie"). */
class SearchResultsPage(
    private val ctx: Context,
    private val navigator: Navigator,
    val query: String,
) : Page {
    override val pageId: String = "search"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private var job: Job? = null

    private val adapter = CatalogRowsAdapter(
        ctx = ctx,
        config = config,
        imageLoader = navigator.app.imageLoader,
        isWatched = { id -> repo.progress.isVideoWatched(id) },
        onNeedItems = {},
        onItemClick = { item -> navigator.openDetail(item.type, item.id, item.name, item.poster, item.imdbRating) },
        onSeeAll = {},
    )

    private val list = RecyclerView(ctx).apply {
        tag = "search:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        itemAnimator = null
        setPadding(0, ctx.dp(4), 0, ctx.dp(24))
    }

    private val loading = makeLoadingView(ctx, "Searching…")
    private val emptyText = TextView(ctx).apply {
        text = "No results found for \"$query\""
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 16f * config.textScale
        gravity = Gravity.CENTER
        setPadding(ctx.dp(32), ctx.dp(32), ctx.dp(32), ctx.dp(32))
        visibility = View.GONE
    }
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    override val view: View = FrameLayout(ctx).apply {
        tag = "page:search"
        background = appBackground(ctx)
        addView(list, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(emptyText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    init {
        list.adapter = adapter
        load()
    }

    private fun load() {
        job?.cancel()
        loading.visibility = View.VISIBLE
        emptyText.visibility = View.GONE
        errorHolder.visibility = View.GONE
        job = scope.launch {
            try {
                val groups = repo.search(query).filter { it.metas.isNotEmpty() }
                adapter.rows = groups.map { g ->
                    CatalogRowModel(
                        key = g.catalog.key,
                        title = g.catalog.label,
                        showSeeAll = false,
                        items = g.metas.map { it.toCard() },
                    )
                }
                adapter.notifyDataSetChanged()
                loading.visibility = View.GONE
                emptyText.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loading.visibility = View.GONE
                errorHolder.removeAllViews()
                errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Search failed") { load() })
                errorHolder.visibility = View.VISIBLE
            }
        }
    }

    override fun onShown() {
        adapter.notifyDataSetChanged()
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy)) adapter.centerRowStrip(list, Integer.signum(dx))?.scrollBy(dx, 0) else list.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }
}
