package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.Video
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

class DetailPage(
    private val ctx: Context,
    private val navigator: Navigator,
    private val type: String,
    private val metaId: String,
    private val initialName: String,
    private val initialPoster: String?,
) : Page {
    override val pageId: String = "detail"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val imageLoader = navigator.app.imageLoader

    private var detail: MetaDetail? = null
    private var seasons: List<Int> = emptyList()
    private var selectedSeason: Int = 1
    private var job: Job? = null

    private val bgImage = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0.22f
    }

    private val posterImage = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = roundedBg(UiColors.PLACEHOLDER, 8, ctx)
        clipToOutline = true
    }

    private val titleView = TextView(ctx).apply {
        tag = "detail:title"
        text = initialName
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 20f * config.textScale
        setTypeface(null, Typeface.BOLD)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val metaInfoView = TextView(ctx).apply {
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 13f * config.textScale
        setPadding(0, ctx.dp(4), 0, 0)
    }

    private val genresView = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 12f * config.textScale
        setPadding(0, ctx.dp(2), 0, 0)
    }

    private val descriptionView = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 13f * config.textScale
        maxLines = if (config.isCar) 4 else 6
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, ctx.dp(8), 0, ctx.dp(10))
    }

    private val watchButton = Button(ctx).apply {
        text = "Watch"
        tag = "detail:watch"
        contentDescription = "Watch"
        setTextColor(Color.WHITE)
        textSize = 15f * config.textScale
        setTypeface(null, Typeface.BOLD)
        background = roundedBg(UiColors.ACCENT, 8, ctx)
        minimumHeight = ctx.dp(config.minTouchDp)
        setPadding(ctx.dp(28), ctx.dp(10), ctx.dp(28), ctx.dp(10))
        visibility = View.GONE
        setOnClickListener {
            detail?.let { navigator.openStreams(it, null) }
        }
    }

    private val seasonsView = RecyclerView(ctx).apply {
        tag = "detail:seasons"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
        visibility = View.GONE
    }

    private val episodesList = LinearLayout(ctx).apply {
        tag = "detail:episodes"
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(16), ctx.dp(4), ctx.dp(16), ctx.dp(20))
        visibility = View.GONE
    }

    private val contentCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val hero = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(12))
            val posterW = ctx.dp(if (config.isCar) 110 else 116)
            val posterH = ctx.dp(if (config.isCar) 160 else 170)
            addView(posterImage, LinearLayout.LayoutParams(posterW, posterH))
            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(16), 0, 0, 0)
                addView(titleView)
                addView(metaInfoView)
                addView(genresView)
                addView(descriptionView)
                addView(watchButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        addView(hero)
        addView(seasonsView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(episodesList, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private val scrollView = ScrollView(ctx).apply {
        tag = "detail:scroll"
        addView(contentCol, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private val loadingOverlay = makeLoadingView(ctx, "Loading details…")
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    override val view: View = FrameLayout(ctx).apply {
        setBackgroundColor(UiColors.BG)
        tag = "page:detail"
        addView(bgImage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(scrollView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loadingOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private val seasonAdapter = SeasonAdapter()

    init {
        seasonsView.adapter = seasonAdapter
        loadPoster(posterImage, initialPoster, imageLoader)
        load()
    }

    private fun load() {
        job?.cancel()
        loadingOverlay.visibility = View.VISIBLE
        errorHolder.visibility = View.GONE
        job = scope.launch {
            try {
                val m = repo.meta(type, metaId)
                detail = m
                bindDetail(m)
                loadingOverlay.visibility = View.GONE
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingOverlay.visibility = View.GONE
                errorHolder.removeAllViews()
                errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Failed to load details") { load() })
                errorHolder.visibility = View.VISIBLE
            }
        }
    }

    private fun bindDetail(m: MetaDetail) {
        titleView.text = m.name.ifBlank { initialName }
        loadPoster(posterImage, m.poster ?: initialPoster, imageLoader)
        loadPoster(bgImage, m.background ?: m.poster, imageLoader)

        val infoParts = listOfNotNull(
            m.displayReleaseInfo,
            m.imdbRating?.takeIf { it.isNotBlank() }?.let { "★ $it" },
            m.runtime?.takeIf { it.isNotBlank() },
        )
        metaInfoView.text = infoParts.joinToString("  ·  ")
        metaInfoView.visibility = if (infoParts.isEmpty()) View.GONE else View.VISIBLE

        genresView.text = m.allGenres.joinToString(", ")
        genresView.visibility = if (m.allGenres.isEmpty()) View.GONE else View.VISIBLE

        descriptionView.text = m.description.orEmpty()
        descriptionView.visibility = if (m.description.isNullOrBlank()) View.GONE else View.VISIBLE

        if (m.videos.isEmpty()) {
            watchButton.visibility = View.VISIBLE
            seasonsView.visibility = View.GONE
            episodesList.visibility = View.GONE
        } else {
            watchButton.visibility = View.GONE
            seasons = m.seasons()
            selectedSeason = seasons.firstOrNull() ?: 1
            seasonAdapter.notifyDataSetChanged()
            seasonsView.visibility = View.VISIBLE
            episodesList.visibility = View.VISIBLE
            renderEpisodes(m, selectedSeason)
        }
    }

    private fun renderEpisodes(m: MetaDetail, season: Int) {
        episodesList.removeAllViews()
        val eps = m.episodesForSeason(season)
        for (ep in eps) {
            episodesList.addView(buildEpisodeRow(m, ep))
        }
    }

    private fun buildEpisodeRow(m: MetaDetail, ep: Video): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "episode:${ep.id}"
            contentDescription = "episode:${ep.id} ${ep.fullLabel()}"
            background = roundedBg(UiColors.SURFACE, 8, ctx)
            minimumHeight = ctx.dp(config.minTouchDp)
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(8) }
            setOnClickListener { navigator.openStreams(m, ep) }
        }
        val thumb = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = roundedBg(UiColors.PLACEHOLDER, 6, ctx)
            clipToOutline = true
        }
        loadPoster(thumb, ep.thumbnail ?: m.poster, imageLoader)
        row.addView(thumb, LinearLayout.LayoutParams(ctx.dp(96), ctx.dp(56)))

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), 0, 0, 0)
        }
        col.addView(TextView(ctx).apply {
            text = ep.fullLabel()
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 14f * config.textScale
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val epOverview = ep.displayOverview
        if (!epOverview.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = epOverview
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 12f * config.textScale
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ctx.dp(2), 0, 0)
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy) && seasonsView.visibility == View.VISIBLE) {
            seasonsView.scrollBy(dx, 0)
        } else {
            scrollView.scrollBy(0, dy)
        }
    }

    override fun release() {
        scope.cancel()
    }

    private inner class SeasonAdapter : RecyclerView.Adapter<SeasonVH>() {
        override fun getItemCount(): Int = seasons.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SeasonVH {
            val tv = TextView(ctx).apply {
                textSize = 13f * config.textScale
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 44 else 38)
                setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = ctx.dp(8) }
            }
            return SeasonVH(tv)
        }

        override fun onBindViewHolder(holder: SeasonVH, position: Int) {
            val s = seasons[position]
            val selected = s == selectedSeason
            val label = if (s == 0) "Specials" else "Season $s"
            holder.tv.text = label
            holder.tv.tag = "season:$s"
            holder.tv.contentDescription = label
            holder.tv.setTextColor(if (selected) Color.WHITE else UiColors.TEXT_SECONDARY)
            holder.tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            holder.tv.background = roundedBg(
                fillColor = if (selected) UiColors.SURFACE_SELECTED else UiColors.SURFACE_ALT,
                radiusDp = 18,
                context = ctx,
            )
            holder.tv.setOnClickListener {
                selectedSeason = s
                notifyDataSetChanged()
                detail?.let { renderEpisodes(it, s) }
            }
        }
    }

    private class SeasonVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
}
