package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.Video
import io.github.stremioauto.player.Gestures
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
    private var synopsisExpanded: Boolean = false
    private var job: Job? = null

    private val bgImage = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = if (config.isCar) 0.45f else 0.85f
    }

    private val bgScrim = View(ctx).apply {
        background = gradientBg(
            colors = if (config.isCar) {
                intArrayOf(0x660A0912, 0xCC0A0912.toInt(), 0xFF0A0912.toInt())
            } else {
                intArrayOf(0x1A0A0912, 0x8C0A0912.toInt(), 0xFF0A0912.toInt())
            },
            orientation = GradientDrawable.Orientation.TOP_BOTTOM,
        )
    }

    private val posterImage = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = roundedBg(UiColors.PLACEHOLDER, 10, ctx, strokeColor = UiColors.BORDER, strokeDp = 1)
        clipToOutline = true
    }

    private val logoImage = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.FIT_START
        adjustViewBounds = true
        visibility = View.GONE
    }

    private val titleView = TextView(ctx).apply {
        tag = "detail:title"
        text = initialName
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = (if (config.isCar) 19f else 20f) * config.textScale
        setTypeface(null, Typeface.BOLD)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private val metaBadgesRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val metaBadgesScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        setPadding(0, ctx.dp(6), 0, 0)
        addView(metaBadgesRow)
    }

    private val genrePillsRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val genrePillsScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        if (!config.isCar) {
            setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(16), ctx.dp(0))
        } else {
            setPadding(0, ctx.dp(5), 0, 0)
        }
        visibility = View.GONE
        addView(genrePillsRow)
    }

    private val creditsView = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_MUTED)
        textSize = (if (config.isCar) 11.5f else 12f) * config.textScale
        maxLines = if (config.isCar) 1 else 3
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, ctx.dp(if (config.isCar) 4 else 8), 0, 0)
        visibility = View.GONE
    }

    private val descriptionView = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = (if (config.isCar) 12.5f else 13.5f) * config.textScale
        if (!config.isCar) {
            setLineSpacing(ctx.dp(3).toFloat(), 1.0f)
        }
        maxLines = if (config.isCar) 3 else 5
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, ctx.dp(if (config.isCar) 6 else 0), 0, ctx.dp(if (config.isCar) 8 else 0))
        if (!config.isCar) {
            setOnClickListener {
                synopsisExpanded = !synopsisExpanded
                maxLines = if (synopsisExpanded) 40 else 5
            }
        }
    }

    private val synopsisCard = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(0xB316142A.toInt(), 12, ctx, strokeColor = UiColors.BORDER_SUBTLE, strokeDp = 1)
        setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
        visibility = View.GONE
    }

    private val watchButton = Button(ctx).apply {
        text = "▶  Watch"
        tag = "detail:watch"
        contentDescription = "Watch"
        setTextColor(Color.WHITE)
        textSize = (if (config.isCar) 14f else 15f) * config.textScale
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = playButtonBg(ctx, if (config.isCar) 12 else 14)
        minimumHeight = ctx.dp(if (config.isCar) 46 else 48)
        setPadding(ctx.dp(22), ctx.dp(8), ctx.dp(22), ctx.dp(8))
        visibility = View.GONE
        setOnClickListener {
            detail?.let { navigator.openStreams(it, null) }
        }
    }

    private val libraryButton = Button(ctx).apply {
        text = ctx.getString(R.string.add_to_library)
        tag = "detail:library"
        contentDescription = "Toggle library"
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 12.5f * config.textScale
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = pressableBg(
            roundedBg(UiColors.SURFACE_ELEVATED, 12, ctx, strokeColor = UiColors.BORDER, strokeDp = 1),
            12,
            ctx,
        )
        minimumHeight = ctx.dp(42)
        setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
        visibility = View.GONE
        setOnClickListener {
            val m = detail ?: return@setOnClickListener
            scope.launch {
                val saved = repo.toggleLibrary(m)
                updateLibraryButton(saved)
            }
        }
    }

    private val watchedButton = Button(ctx).apply {
        text = ctx.getString(R.string.mark_watched)
        tag = "detail:watched"
        contentDescription = "Toggle watched"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 12.5f * config.textScale
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = pressableBg(
            roundedBg(UiColors.SURFACE_ELEVATED, 12, ctx, strokeColor = UiColors.BORDER, strokeDp = 1),
            12,
            ctx,
        )
        minimumHeight = ctx.dp(42)
        setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
        visibility = View.GONE
        setOnClickListener {
            val m = detail ?: return@setOnClickListener
            val nowWatched = !repo.progress.isVideoWatched(m.id)
            if (nowWatched) repo.progress.markWatched(m.id) else repo.progress.markUnwatched(m.id)
            updateWatchedButton(nowWatched)
            updateWatchLabel()
        }
    }

    private val phoneSecondarySpacer = View(ctx)

    private val seasonsView = RecyclerView(ctx).apply {
        tag = "detail:seasons"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(6))
        visibility = View.GONE
    }

    private val episodesList = LinearLayout(ctx).apply {
        tag = "detail:episodes"
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(16), ctx.dp(4), ctx.dp(16), ctx.dp(24))
        visibility = View.GONE
    }

    private val contentCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        if (!config.isCar) {
            // Portrait Phone: Full-bleed cinema hero banner + full-width non-clipping controls
            val heroBanner = FrameLayout(ctx).apply {
                addView(bgImage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(bgScrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                val heroOverlay = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.BOTTOM
                    setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(12))
                    addView(posterImage, LinearLayout.LayoutParams(ctx.dp(92), ctx.dp(134)))
                    val heroInfo = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(ctx.dp(14), 0, 0, ctx.dp(2))
                        addView(logoImage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ctx.dp(42)))
                        addView(titleView)
                        addView(metaBadgesScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    }
                    addView(heroInfo, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                }
                addView(
                    heroOverlay,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM,
                    ),
                )
            }
            addView(heroBanner, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(220)))
            addView(genrePillsScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            // Full-width Action Block
            val actionsBlock = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(0))
                addView(watchButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(48)).apply {
                    bottomMargin = ctx.dp(8)
                })
                val secondaryRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(libraryButton, LinearLayout.LayoutParams(0, ctx.dp(42), 1f))
                    addView(phoneSecondarySpacer, LinearLayout.LayoutParams(ctx.dp(8), 1))
                    addView(watchedButton, LinearLayout.LayoutParams(0, ctx.dp(42), 1f))
                }
                addView(secondaryRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            addView(actionsBlock)

            // Synopsis & Credits card
            synopsisCard.addView(descriptionView)
            synopsisCard.addView(creditsView)
            addView(
                synopsisCard,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(16)
                    marginEnd = ctx.dp(16)
                    topMargin = ctx.dp(12)
                },
            )
        } else {
            // Landscape Car: Spacious split hero
            val actionRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(watchButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(10)
                })
                addView(libraryButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(8)
                })
                addView(watchedButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            }
            val hero = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(ctx.dp(18), ctx.dp(14), ctx.dp(18), ctx.dp(8))
                addView(posterImage, LinearLayout.LayoutParams(ctx.dp(100), ctx.dp(146)))
                val infoCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ctx.dp(16), 0, 0, 0)
                    addView(logoImage, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ctx.dp(38)))
                    addView(titleView)
                    addView(metaBadgesScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    addView(genrePillsScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    addView(creditsView)
                    addView(descriptionView)
                    addView(actionRow)
                }
                addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            addView(hero)
        }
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
        background = appBackground(ctx)
        tag = "page:detail"
        if (config.isCar) {
            addView(bgImage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(bgScrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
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

    override fun onShown() {
        val m = detail ?: return
        updateLibraryButton(repo.isInLibrary(m.id))
        if (!m.hasSeriesEpisodes()) {
            updateWatchLabel()
            updateWatchedButton(repo.progress.isVideoWatched(m.id))
        } else {
            renderEpisodes(m, selectedSeason)
        }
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
                if (type.equals("movie", ignoreCase = true)) {
                    val fallback = MetaDetail(
                        id = metaId,
                        type = type,
                        name = initialName.ifBlank { metaId },
                        poster = initialPoster,
                        description = "Full metadata unavailable (${t.message ?: "network error"}). You can still browse streams.",
                    )
                    detail = fallback
                    bindDetail(fallback)
                } else {
                    errorHolder.removeAllViews()
                    errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Failed to load details") { load() })
                    errorHolder.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun bindDetail(m: MetaDetail) {
        titleView.text = m.name.ifBlank { initialName }
        loadPoster(posterImage, m.poster ?: initialPoster, imageLoader)
        loadPoster(bgImage, m.background ?: m.poster, imageLoader)

        if (!m.logo.isNullOrBlank()) {
            logoImage.visibility = View.VISIBLE
            loadPoster(logoImage, m.logo, imageLoader)
        } else {
            logoImage.visibility = View.GONE
        }

        metaBadgesRow.removeAllViews()
        fun addBadge(label: String, bg: Int, fg: Int) {
            val tv = pillBadge(
                ctx = ctx,
                label = label,
                bgColor = bg,
                textColor = fg,
                textSizeSp = 10.5f * config.textScale,
                radiusDp = 8,
                padHDp = 8,
                padVDp = 3,
            )
            metaBadgesRow.addView(
                tv,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(6)
                },
            )
        }
        m.imdbRating?.takeIf { it.isNotBlank() }?.let { addBadge("★ $it", UiColors.BADGE_GOLD_BG, UiColors.BADGE_GOLD_TEXT) }
        m.displayReleaseInfo?.let { addBadge(it, UiColors.SURFACE_ELEVATED, UiColors.TEXT_PRIMARY) }
        m.runtime?.takeIf { it.isNotBlank() }?.let { addBadge(it, UiColors.SURFACE_ELEVATED, UiColors.TEXT_SECONDARY) }
        addBadge(m.type.replaceFirstChar { it.uppercase() }, UiColors.BADGE_VIOLET_BG, UiColors.BADGE_VIOLET_TEXT)

        genrePillsRow.removeAllViews()
        val genres = m.allGenres.take(6)
        if (genres.isNotEmpty()) {
            genres.forEach { g ->
                genrePillsRow.addView(
                    pillBadge(
                        ctx = ctx,
                        label = g,
                        bgColor = UiColors.SURFACE,
                        textColor = UiColors.TEXT_SECONDARY,
                        textSizeSp = 10.5f * config.textScale,
                        borderColor = UiColors.BORDER_SUBTLE,
                        radiusDp = 12,
                        padHDp = 9,
                        padVDp = 4,
                    ),
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = ctx.dp(6)
                    },
                )
            }
            genrePillsScroll.visibility = View.VISIBLE
        } else {
            genrePillsScroll.visibility = View.GONE
        }

        val creditParts = buildList {
            if (m.director.isNotEmpty()) add("Dir. ${m.director.take(2).joinToString(", ")}")
            if (m.cast.isNotEmpty()) add("Cast: ${m.cast.take(4).joinToString(", ")}")
        }
        if (creditParts.isNotEmpty()) {
            creditsView.text = creditParts.joinToString("  ·  ")
            creditsView.visibility = View.VISIBLE
        } else {
            creditsView.visibility = View.GONE
        }

        val hasDesc = !m.description.isNullOrBlank()
        descriptionView.text = m.description.orEmpty()
        descriptionView.visibility = if (hasDesc) View.VISIBLE else View.GONE
        if (!config.isCar) {
            synopsisCard.visibility = if (hasDesc || creditParts.isNotEmpty()) View.VISIBLE else View.GONE
        }

        libraryButton.visibility = View.VISIBLE
        updateLibraryButton(repo.isInLibrary(m.id))

        if (!m.hasSeriesEpisodes()) {
            watchButton.visibility = View.VISIBLE
            watchedButton.visibility = View.VISIBLE
            phoneSecondarySpacer.visibility = View.VISIBLE
            updateWatchLabel()
            updateWatchedButton(repo.progress.isVideoWatched(m.id))
            seasonsView.visibility = View.GONE
            episodesList.visibility = View.GONE
        } else {
            watchButton.visibility = View.GONE
            watchedButton.visibility = View.GONE
            phoneSecondarySpacer.visibility = View.GONE
            seasons = m.seasons()
            val latest = repo.progress.latestForMeta(m.id)
            val resumeSeason = latest?.videoId?.split(':')?.getOrNull(1)?.toIntOrNull()
            selectedSeason = if (resumeSeason != null && resumeSeason in seasons) resumeSeason else (seasons.firstOrNull() ?: 1)
            seasonAdapter.notifyDataSetChanged()
            seasonsView.visibility = View.VISIBLE
            episodesList.visibility = View.VISIBLE
            renderEpisodes(m, selectedSeason)
        }
    }

    private fun updateWatchLabel() {
        val latest = repo.progress.latestForMeta(metaId)
        val resumeSec = if (latest != null && latest.positionMs >= 3_000L) latest.positionMs / 1000L else 0L
        watchButton.text = if (resumeSec > 0L) "▶  Resume · ${Gestures.clock(resumeSec)}" else "▶  Watch"
    }

    private fun updateLibraryButton(inLibrary: Boolean) {
        libraryButton.text = if (inLibrary) "✓ ${ctx.getString(R.string.in_library)}" else ctx.getString(R.string.add_to_library)
        libraryButton.setTextColor(if (inLibrary) UiColors.BADGE_GREEN_TEXT else UiColors.TEXT_PRIMARY)
        libraryButton.background = pressableBg(
            roundedBg(
                fillColor = if (inLibrary) UiColors.BADGE_GREEN_BG else UiColors.SURFACE_ELEVATED,
                radiusDp = 12,
                context = ctx,
                strokeColor = if (inLibrary) UiColors.BADGE_GREEN_TEXT else UiColors.BORDER,
                strokeDp = 1,
            ),
            12,
            ctx,
        )
    }

    private fun updateWatchedButton(isWatched: Boolean) {
        watchedButton.text = if (isWatched) "✓ ${ctx.getString(R.string.watched)}" else ctx.getString(R.string.mark_watched)
        watchedButton.setTextColor(if (isWatched) UiColors.ACCENT_LIGHT else UiColors.TEXT_SECONDARY)
        watchedButton.background = pressableBg(
            roundedBg(
                fillColor = if (isWatched) UiColors.BADGE_VIOLET_BG else UiColors.SURFACE_ELEVATED,
                radiusDp = 12,
                context = ctx,
                strokeColor = if (isWatched) UiColors.ACCENT else UiColors.BORDER,
                strokeDp = 1,
            ),
            12,
            ctx,
        )
    }

    private fun renderEpisodes(m: MetaDetail, season: Int) {
        episodesList.removeAllViews()
        val eps = m.episodesForSeason(season)
        for (ep in eps) {
            episodesList.addView(buildEpisodeRow(m, ep))
        }
    }

    private fun buildEpisodeRow(m: MetaDetail, ep: Video): View {
        val epWatched = repo.progress.isVideoWatched(ep.id)
        val epProgress = repo.progress.get(ep.id)
        val frac = if (epProgress != null && epProgress.durationMs > 0L) {
            (epProgress.positionMs.toFloat() / epProgress.durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            tag = "episode:${ep.id}"
            contentDescription = "episode:${ep.id} ${ep.fullLabel()}"
            background = cardBg(ctx, radiusDp = 12, selected = frac > 0.01f)
            minimumHeight = ctx.dp(config.minTouchDp)
            setPadding(ctx.dp(10), ctx.dp(9), ctx.dp(8), ctx.dp(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(8) }
            setOnClickListener { navigator.openStreams(m, ep) }
        }

        val thumbW = ctx.dp(108)
        val thumbH = ctx.dp(62)
        val thumbFrame = FrameLayout(ctx).apply {
            background = roundedBg(UiColors.PLACEHOLDER, 8, ctx)
            clipToOutline = true
        }
        val thumb = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        loadPoster(thumb, ep.thumbnail ?: m.poster, imageLoader)
        thumbFrame.addView(thumb, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        if (epWatched) {
            thumbFrame.addView(
                ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check_circle)
                    setColorFilter(UiColors.BADGE_GREEN_TEXT)
                    background = roundedBg(0xD90A0912.toInt(), 10, ctx)
                    setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), ctx.dp(2))
                },
                FrameLayout.LayoutParams(ctx.dp(20), ctx.dp(20), Gravity.TOP or Gravity.END).apply {
                    setMargins(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
                },
            )
        }
        if (frac > 0.01f) {
            val track = FrameLayout(ctx).apply { setBackgroundColor(0x99000000.toInt()) }
            val fill = View(ctx).apply { setBackgroundColor(UiColors.ACCENT_START) }
            track.addView(fill, FrameLayout.LayoutParams(ctx.dp((108 * frac).toInt().coerceAtLeast(4)), FrameLayout.LayoutParams.MATCH_PARENT))
            thumbFrame.addView(track, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(3), Gravity.BOTTOM))
        }
        row.addView(thumbFrame, LinearLayout.LayoutParams(thumbW, thumbH))

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), 0, ctx.dp(6), 0)
        }
        col.addView(TextView(ctx).apply {
            text = ep.fullLabel()
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 13.5f * config.textScale
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        })
        ep.displayAirDate?.let { date ->
            col.addView(TextView(ctx).apply {
                text = date
                setTextColor(UiColors.ACCENT_LIGHT)
                textSize = 10.5f * config.textScale
                maxLines = 1
                setPadding(0, ctx.dp(2), 0, 0)
            })
        }
        val epOverview = ep.displayOverview
        if (!epOverview.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = epOverview
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 11.5f * config.textScale
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ctx.dp(3), 0, 0)
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val watchToggle = ImageButton(ctx).apply {
            tag = "episode_watched:${ep.id}"
            contentDescription = if (epWatched) "Mark episode unwatched" else "Mark episode watched"
            setImageResource(R.drawable.ic_check_circle)
            setColorFilter(if (epWatched) UiColors.BADGE_GREEN_TEXT else UiColors.TEXT_MUTED)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            setOnClickListener {
                if (repo.progress.isVideoWatched(ep.id)) {
                    repo.progress.markUnwatched(ep.id)
                } else {
                    repo.progress.markWatched(ep.id)
                }
                renderEpisodes(m, selectedSeason)
            }
        }
        row.addView(watchToggle, LinearLayout.LayoutParams(ctx.dp(38), ctx.dp(38)))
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
                textSize = 12.5f * config.textScale
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 38 else 36)
                setPadding(ctx.dp(16), ctx.dp(7), ctx.dp(16), ctx.dp(7))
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
            holder.tv.background = if (selected) {
                accentButtonBg(ctx, 18)
            } else {
                pressableBg(
                    roundedBg(UiColors.SURFACE_ELEVATED, 18, ctx, strokeColor = UiColors.BORDER_SUBTLE, strokeDp = 1),
                    18,
                    ctx,
                )
            }
            holder.tv.setOnClickListener {
                selectedSeason = s
                notifyDataSetChanged()
                detail?.let { renderEpisodes(it, s) }
            }
        }
    }

    private class SeasonVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
}
