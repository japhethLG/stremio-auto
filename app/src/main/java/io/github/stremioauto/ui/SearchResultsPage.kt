package io.github.stremioauto.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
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

    private val historyChipRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(if (config.isCar) 14 else 14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
    }
    private val recentHistoryBar = HorizontalScrollView(ctx).apply {
        tag = "search:history_bar"
        isHorizontalScrollBarEnabled = false
        visibility = View.GONE
        addView(historyChipRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
    }

    override val view: View = LinearLayout(ctx).apply {
        tag = "page:search"
        orientation = LinearLayout.VERTICAL
        background = appBackground(ctx)
        addView(recentHistoryBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(FrameLayout(ctx).apply {
            addView(list, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(emptyText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    init {
        list.adapter = adapter
        refreshHistoryChips()
        load()
    }

    private fun refreshHistoryChips() {
        val others = navigator.app.settings.searchHistory()
            .filterNot { it.equals(query.trim(), ignoreCase = true) }
            .take(8)
        historyChipRow.removeAllViews()
        if (others.isEmpty()) {
            recentHistoryBar.visibility = View.GONE
            return
        }
        recentHistoryBar.visibility = View.VISIBLE
        others.forEachIndexed { idx, q ->
            val chip = LinearLayout(ctx).apply {
                tag = "search_history:chip:$idx"
                contentDescription = "Search $q"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = chipBg(ctx, 18)
                minimumHeight = ctx.dp(if (config.isCar) 38 else 34)
                setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(12), ctx.dp(5))
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_history)
                    setColorFilter(UiColors.TEXT_MUTED)
                }, LinearLayout.LayoutParams(ctx.dp(15), ctx.dp(15)).apply { marginEnd = ctx.dp(6) })
                addView(TextView(ctx).apply {
                    text = q
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = (if (config.isCar) 13f else 13f) * config.textScale
                    weight(600)
                    includeFontPadding = false
                    setSingleLine(true)
                })
                setOnClickListener { navigator.openSearch(q) }
            }
            historyChipRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(8)
            })
        }
        historyChipRow.addView(TextView(ctx).apply {
            tag = "search_history:chip_clear"
            text = "Clear"
            contentDescription = "Clear search history"
            setTextColor(UiColors.TEXT_MUTED)
            textSize = 12.5f * config.textScale
            weight(600)
            includeFontPadding = false
            background = outlinedBg(ctx, 18)
            minimumHeight = ctx.dp(if (config.isCar) 38 else 34)
            gravity = Gravity.CENTER
            setPadding(ctx.dp(12), ctx.dp(5), ctx.dp(12), ctx.dp(5))
            setOnClickListener {
                navigator.app.settings.clearSearchHistory()
                refreshHistoryChips()
            }
        })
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
        refreshHistoryChips()
        adapter.notifyDataSetChanged()
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy)) adapter.centerRowStrip(list, Integer.signum(dx))?.scrollBy(dx, 0) else list.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }
}
