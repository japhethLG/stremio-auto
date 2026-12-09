package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
import io.github.stremioauto.data.MetaPreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SearchResultsPage(
    private val ctx: Context,
    private val navigator: Navigator,
    private val query: String,
) : Page {
    override val pageId: String = "search"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val imageLoader = navigator.app.imageLoader

    private sealed class RowItem {
        data class Header(val title: String) : RowItem()
        data class Result(val meta: MetaPreview) : RowItem()
    }

    private val rows = mutableListOf<RowItem>()
    private var job: Job? = null

    private val headerTitle = TextView(ctx).apply {
        tag = "search:title"
        text = "Results for \"$query\""
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 15f * config.textScale
        setTypeface(null, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val countPill = pillBadge(
        ctx = ctx,
        label = "",
        bgColor = UiColors.BADGE_VIOLET_BG,
        textColor = UiColors.BADGE_VIOLET_TEXT,
        textSizeSp = 10.5f * config.textScale,
        radiusDp = 10,
        padHDp = 8,
        padVDp = 3,
    ).apply { visibility = View.GONE }

    private val headerContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xB80F0D1D.toInt())
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
            addView(headerTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ctx.dp(8)
            })
            addView(countPill)
        }
        addView(topRow)
        addView(View(ctx).apply { setBackgroundColor(UiColors.BORDER_SUBTLE) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)))
    }

    private val listView = RecyclerView(ctx).apply {
        tag = "search:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(20))
    }

    private val loadingOverlay = makeLoadingView(ctx, "Searching…")
    private val emptyText = TextView(ctx).apply {
        text = "No results found for \"$query\""
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 16f * config.textScale
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    private val contentFrame = FrameLayout(ctx).apply {
        addView(listView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loadingOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(emptyText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = appBackground(ctx)
        tag = "page:search"
        addView(headerContainer)
        addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val adapter = Adapter()

    init {
        listView.adapter = adapter
        load()
    }

    private fun load() {
        job?.cancel()
        loadingOverlay.visibility = View.VISIBLE
        listView.visibility = View.GONE
        emptyText.visibility = View.GONE
        errorHolder.visibility = View.GONE
        countPill.visibility = View.GONE
        job = scope.launch {
            try {
                val groups = repo.search(query)
                rows.clear()
                var total = 0
                for (g in groups) {
                    rows.add(RowItem.Header(g.catalog.label))
                    g.metas.forEach {
                        rows.add(RowItem.Result(it))
                        total++
                    }
                }
                adapter.notifyDataSetChanged()
                loadingOverlay.visibility = View.GONE
                if (rows.isEmpty()) {
                    emptyText.visibility = View.VISIBLE
                } else {
                    countPill.text = if (total == 1) "1 match" else "$total matches"
                    countPill.visibility = View.VISIBLE
                    listView.visibility = View.VISIBLE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingOverlay.visibility = View.GONE
                errorHolder.removeAllViews()
                errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Search failed") { load() })
                errorHolder.visibility = View.VISIBLE
            }
        }
    }

    override fun scrollBy(dx: Int, dy: Int) {
        listView.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size
        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is RowItem.Header -> 0
            is RowItem.Result -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = sectionHeader(ctx, "", config.textScale).apply {
                    setTextColor(UiColors.ACCENT_LIGHT)
                    setPadding(ctx.dp(4), ctx.dp(10), ctx.dp(4), ctx.dp(6))
                }
                HeaderVH(tv)
            } else {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = cardBg(ctx, radiusDp = 12)
                    setPadding(ctx.dp(10), ctx.dp(9), ctx.dp(12), ctx.dp(9))
                    minimumHeight = ctx.dp(config.minTouchDp)
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = ctx.dp(8) }
                }
                val img = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = roundedBg(UiColors.PLACEHOLDER, 8, ctx)
                    clipToOutline = true
                }
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ctx.dp(12), 0, 0, 0)
                }
                val title = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 14.5f * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }
                val metaTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 12f * config.textScale
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                    setPadding(0, ctx.dp(5), 0, 0)
                }
                col.addView(title)
                col.addView(metaTv)
                val watchedIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_circle)
                    setColorFilter(UiColors.BADGE_GREEN_TEXT)
                    visibility = View.GONE
                }
                row.addView(img, LinearLayout.LayoutParams(ctx.dp(52), ctx.dp(76)))
                row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(watchedIcon, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)).apply {
                    marginStart = ctx.dp(8)
                })
                ResultVH(row, img, title, metaTv, watchedIcon)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = rows[position]) {
                is RowItem.Header -> (holder as HeaderVH).tv.text = item.title.uppercase()
                is RowItem.Result -> {
                    val vh = holder as ResultVH
                    val m = item.meta
                    vh.row.tag = "poster:${m.id}"
                    vh.row.contentDescription = "poster:${m.id} ${m.name}"
                    vh.title.text = m.name.ifBlank { m.id }

                    val sb = SpannableStringBuilder()
                    val typeLabel = m.type.replaceFirstChar { it.uppercase() }
                    val typeStart = sb.length
                    sb.append(typeLabel)
                    sb.setSpan(ForegroundColorSpan(UiColors.ACCENT_LIGHT), typeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    m.releaseInfo?.takeIf { it.isNotBlank() }?.let { yr ->
                        sb.append("  ·  ").append(yr)
                    }
                    m.imdbRating?.takeIf { it.isNotBlank() }?.let { rating ->
                        sb.append("  ·  ")
                        val starStart = sb.length
                        sb.append("★ $rating")
                        sb.setSpan(ForegroundColorSpan(UiColors.BADGE_GOLD_TEXT), starStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    vh.metaTv.text = sb

                    vh.watchedIcon.visibility = if (repo.progress.isVideoWatched(m.id)) View.VISIBLE else View.GONE
                    loadPoster(vh.img, m.poster, imageLoader)
                    vh.row.setOnClickListener { navigator.openDetail(m) }
                }
            }
        }
    }

    private class HeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
    private class ResultVH(
        val row: LinearLayout,
        val img: ImageView,
        val title: TextView,
        val metaTv: TextView,
        val watchedIcon: ImageView,
    ) : RecyclerView.ViewHolder(row)
}
