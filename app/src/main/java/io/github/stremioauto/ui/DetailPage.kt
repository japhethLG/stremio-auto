package io.github.stremioauto.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import io.github.stremioauto.data.StreamAutoPicker
import io.github.stremioauto.data.Video
import io.github.stremioauto.offline.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * A title's page, laid out like Stremio's.
 *
 * Phone: one scrolling list. The backdrop hero with the logo, the meta line, description, genres
 * and credits, a divider, then the streams (movies) or the season pills and episode rows (series).
 *
 * Car (landscape): Stremio's split view. The info sits fixed on the left over the dimmed backdrop;
 * the streams or episodes fill the right, which takes every vertical scroll.
 */
class DetailPage(
    private val ctx: Context,
    private val navigator: Navigator,
    private val type: String,
    private val metaId: String,
    private val initialName: String,
    private val initialPoster: String?,
    private val initialRating: String? = null,
) : Page {
    override val pageId: String = "detail"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val imageLoader = navigator.app.imageLoader

    private var detail: MetaDetail? = null
    private var selectedSeason = 1
    private var job: Job? = null
    private var autoPickJob: Job? = null
    private var streams: StreamsSection? = null
    private var seasonPills: TabPills? = null
    private var batchDlLabelTv: TextView? = null
    private val downloadsListener: () -> Unit = {
        if (detail?.hasSeriesEpisodes() == true) {
            refreshEpisodes()
        }
    }

    private val actions = DetailActions(ctx, config, showWatched = !type.equals("series", ignoreCase = true)).apply {
        library.setOnClickListener {
            val m = detail ?: return@setOnClickListener
            scope.launch { setInLibrary(repo.toggleLibrary(m)) }
        }
        watched.setOnClickListener {
            val m = detail ?: return@setOnClickListener
            val now = !repo.progress.isVideoWatched(m.id)
            if (now) repo.progress.markWatched(m.id) else repo.progress.markUnwatched(m.id)
            setWatched(now)
        }
    }

    private val episodes = EpisodesAdapter(
        ctx = ctx,
        config = config,
        imageLoader = imageLoader,
        progress = repo.progress,
        fallbackThumb = { detail?.background ?: detail?.poster },
        onClick = { ep -> detail?.let { onEpisodeClicked(it, ep) } },
        onToggleWatched = { ep ->
            if (repo.progress.isVideoWatched(ep.id)) repo.progress.markUnwatched(ep.id) else repo.progress.markWatched(ep.id)
            refreshEpisodes()
        },
        downloadStatus = { epId -> navigator.app.downloads.findPlayable(epId) },
    )

    private val list = RecyclerView(ctx).apply {
        tag = "detail:scroll"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        itemAnimator = null
        setPadding(0, 0, 0, ctx.dp(if (config.isCar) 12 else 28))
    }
    private val concat = ConcatAdapter()

    private val loadingOverlay = makeLoadingView(ctx, "Loading details…")
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    // Phone views.
    private var hero: PhoneHero? = null
    private var pinnedBar: PinnedDetailBar? = null
    private val phoneInfo = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(18), ctx.dp(4), ctx.dp(18), 0)
    }

    // Car views.
    private val carLogo = LogoOrTitle(ctx, config, imageLoader, 24f, Gravity.START)
    private val carInfo = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val carRightHeader = FrameLayout(ctx)
    private val backdrop = carBackdrop(ctx)

    override val view: View = FrameLayout(ctx).apply {
        tag = "page:detail"
        background = appBackground(ctx)
        if (config.isCar) buildCar(this) else buildPhone(this)
        addView(loadingOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    init {
        list.adapter = concat
        navigator.app.downloads.addListener(downloadsListener)
        if (config.isCar) {
            carLogo.bind(initialName, null)
            loadTransparent(backdrop.first, initialPoster, imageLoader)
        } else {
            hero?.bindPlaceholder(initialName, initialPoster)
            pinnedBar?.logo?.bind(initialName, null)
        }
        load()
    }

    private fun buildPhone(root: FrameLayout) {
        val h = PhoneHero(ctx, config, imageLoader, onBack = { navigator.pop() }, actions = null, compact = false, showControls = false)
        hero = h
        val bar = PinnedDetailBar(ctx, config, imageLoader, onBack = { navigator.pop() }, actions = actions.view)
        pinnedBar = bar
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(h.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(phoneInfo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        concat.addAdapter(SingleViewAdapter(header, 100))
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                bar.onScrolled(recyclerView.computeVerticalScrollOffset(), h.view.height)
            }
        })
        root.addView(list, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(bar.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, bar.heightPx, Gravity.TOP))
    }

    private fun buildCar(root: FrameLayout) {
        root.addView(backdrop.first, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(backdrop.second, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val back = heroIconButton(ctx, io.github.stremioauto.R.drawable.ic_chevron_left, "detail:back", "Back", 48).apply {
            setOnClickListener { navigator.pop() }
        }
        val left = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(12), ctx.dp(12))
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(back, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
                addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
                addView(actions.view)
            })
            addView(carLogo.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(64)).apply {
                topMargin = ctx.dp(12)
            })
            addView(carInfo, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val right = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), ctx.dp(14), ctx.dp(18), 0)
            addView(carRightHeader, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 44f))
            addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 56f))
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override fun onShown() {
        val m = detail ?: return
        actions.setInLibrary(repo.isInLibrary(m.id))
        if (m.hasSeriesEpisodes()) refreshEpisodes() else actions.setWatched(repo.progress.isVideoWatched(m.id))
        streams?.onShown()
    }

    private fun load() {
        job?.cancel()
        loadingOverlay.visibility = View.VISIBLE
        errorHolder.visibility = View.GONE
        job = scope.launch {
            try {
                val m = repo.meta(type, metaId)
                val resolved = if (m.formattedRating() == null && !initialRating.isNullOrBlank()) {
                    m.copy(imdbRating = initialRating)
                } else {
                    m
                }
                loadingOverlay.visibility = View.GONE
                bind(resolved)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingOverlay.visibility = View.GONE
                val offlineMeta = navigator.app.downloads.loadSavedMeta(metaId)
                if (offlineMeta != null) {
                    bind(offlineMeta)
                } else if (type.equals("movie", ignoreCase = true)) {
                    bind(
                        MetaDetail(
                            id = metaId,
                            type = type,
                            name = initialName.ifBlank { metaId },
                            poster = initialPoster,
                            imdbRating = initialRating,
                            description = "Full metadata unavailable (${t.message ?: "network error"}). You can still browse streams.",
                        ),
                    )
                } else {
                    errorHolder.removeAllViews()
                    errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Failed to load details") { load() })
                    errorHolder.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun bind(m: MetaDetail) {
        if (detail != null) return
        detail = m
        actions.setInLibrary(repo.isInLibrary(m.id))
        actions.setWatched(repo.progress.isVideoWatched(m.id))
        if (config.isCar) bindCarInfo(m) else bindPhoneInfo(m)

        if (m.hasSeriesEpisodes()) {
            actions.watched.visibility = View.GONE
            val seasons = m.seasons()
            val resume = repo.progress.latestForMeta(m.id)?.videoId?.split(':')?.getOrNull(1)?.toIntOrNull()
            selectedSeason = if (resume != null && resume in seasons) resume else seasons.firstOrNull() ?: 1
            val pills = TabPills(ctx, config, "season:") { id ->
                selectedSeason = id.toInt()
                refreshEpisodes()
                list.scrollToPosition(if (config.isCar) 0 else 1)
            }
            pills.set(seasons.map { TabPills.Tab("$it", if (it == 0) "Specials" else "Season $it") }, "$selectedSeason")
            seasonPills = pills
            val batchLabel = TextView(ctx).apply {
                text = "Next 3"
                setTextColor(Color.WHITE)
                textSize = (if (config.isCar) 12.5f else 13f) * config.textScale
                weight(700)
                includeFontPadding = false
                setSingleLine(true)
                setPadding(ctx.dp(6), 0, 0, 0)
            }
            batchDlLabelTv = batchLabel
            val batchBtn = LinearLayout(ctx).apply {
                tag = "detail:batch_download"
                contentDescription = "Download Next 3"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pressableBg(
                    roundedBg(UiColors.SURFACE_ELEVATED, 20, ctx, strokeColor = UiColors.ACCENT, strokeDp = 1),
                    20,
                    ctx,
                )
                minimumHeight = ctx.dp(if (config.isCar) 40 else 38)
                setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(14), ctx.dp(6))
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_download)
                    setColorFilter(UiColors.ACCENT_LIGHT)
                }, LinearLayout.LayoutParams(ctx.dp(16), ctx.dp(16)))
                addView(batchLabel)
                setOnClickListener { onBatchDownloadClicked(m) }
            }
            val bar = LinearLayout(ctx).apply {
                tag = "detail:seasons"
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val h = if (config.isCar) 0 else 18
                setPadding(ctx.dp(h), ctx.dp(if (config.isCar) 0 else 20), ctx.dp(h), ctx.dp(if (config.isCar) 8 else 8))
                addView(pills.view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(batchBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                })
            }
            if (config.isCar) carRightHeader.addView(bar) else concat.addAdapter(SingleViewAdapter(bar, 101))
            concat.addAdapter(episodes)
            refreshEpisodes()
        } else {
            actions.watched.visibility = View.VISIBLE
            val section = StreamsSection(ctx, navigator, scope, m, null)
            streams = section
            if (config.isCar) {
                carRightHeader.addView(section.filterBar)
                section.onRowsChanged = { reset -> if (reset) list.scrollToPosition(0) }
            } else {
                concat.addAdapter(SingleViewAdapter(section.filterBar, 101))
            }
            concat.addAdapter(section.adapter)
            section.load()
        }
    }

    private fun refreshEpisodes() {
        val m = detail ?: return
        episodes.episodes = m.episodesForSeason(selectedSeason)
        episodes.notifyDataSetChanged()
    }

    private fun bindPhoneInfo(m: MetaDetail) {
        hero?.bind(m)
        pinnedBar?.logo?.bind(m.name.ifBlank { initialName }, m.logo)
        phoneInfo.removeAllViews()
        phoneInfo.addView(metaLine(ctx, config, m), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(14) })
        if (!m.hasSeriesEpisodes()) {
            phoneInfo.addView(playBestButton(m), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(16) })
        }
        val desc = descriptionView(ctx, config, m.description, 6)
        desc.setOnClickListener { desc.maxLines = if (desc.maxLines > 6) 6 else 60 }
        phoneInfo.addView(desc)
        val genres = m.allGenres.take(8)
        if (genres.isNotEmpty()) {
            phoneInfo.addView(chipRow(ctx, config, genres), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(20) })
        }
        phoneInfo.addView(creditsBlock(ctx, config, m))
        phoneInfo.addView(dividerView(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)).apply {
            topMargin = ctx.dp(26)
        })
    }

    private fun bindCarInfo(m: MetaDetail) {
        carLogo.bind(m.name.ifBlank { initialName }, m.logo)
        loadTransparent(backdrop.first, m.background ?: m.poster ?: initialPoster, imageLoader)
        carInfo.removeAllViews()
        carInfo.addView(metaLine(ctx, config, m), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(12) })
        if (!m.hasSeriesEpisodes()) {
            carInfo.addView(playBestButton(m), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(10) })
        }
        val genres = m.allGenres.take(5)
        if (genres.isNotEmpty()) {
            carInfo.addView(chipRow(ctx, config, genres), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(10) })
        }
        val tall = ctx.resources.displayMetrics.let { it.heightPixels / it.density } >= 600
        carInfo.addView(descriptionView(ctx, config, m.description, if (tall) 6 else 3), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(12) })
        if (m.cast.isNotEmpty()) {
            carInfo.addView(sectionHeader(ctx, "Cast", config.textScale), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(14); bottomMargin = ctx.dp(6) })
            carInfo.addView(chipRow(ctx, config, m.cast.take(5)))
        }
    }

    private fun playBestButton(m: MetaDetail): LinearLayout = LinearLayout(ctx).apply {
        tag = "detail:play_best"
        contentDescription = "Play Best"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = playButtonBg(ctx, 22)
        minimumHeight = ctx.dp(if (config.isCar) 44 else 42)
        setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(20), ctx.dp(8))
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_play_arrow)
            setColorFilter(Color.WHITE)
        }, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))
        addView(TextView(ctx).apply {
            text = "Play Best"
            setTextColor(Color.WHITE)
            textSize = (if (config.isCar) 14f else 14.5f) * config.textScale
            weight(700)
            includeFontPadding = false
            setPadding(ctx.dp(6), 0, 0, 0)
        })
        setOnClickListener { playBestMovie(m) }
    }

    private fun playBestMovie(m: MetaDetail) {
        if (streams?.playBestLoadedIfReady() == true) return
        val vid = m.streamVideoId(null)
        val offline = navigator.app.downloads.findCompleted(vid)
        if (offline != null) {
            val resumeMs = repo.progress.resumePositionMs(offline.videoId, offline.streamJson)
            config.onStream(offline.toPlayRequest(startPositionMs = resumeMs))
            return
        }
        autoPickJob?.cancel()
        autoPickJob = scope.launch {
            val groups = try {
                repo.streams(m.type, vid)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            val ranked = StreamAutoPicker.rank(groups, navigator.app.settings.autoPickPrefs(), serverReachable = true)
            val best = ranked.firstOrNull()
            if (best != null) {
                val raw = best.stream.rawJsonString()
                val resumeMs = repo.progress.resumePositionMs(vid, raw)
                val fallbacks = StreamAutoPicker.buildFallbackRefs(ranked, chosenStreamJson = raw, maxCount = 4)
                config.onStream(
                    PlayRequest(
                        metaId = m.id,
                        type = m.type,
                        videoId = vid,
                        name = m.name.ifBlank { m.id },
                        poster = m.poster,
                        streamJson = raw,
                        addonName = best.addonName,
                        addonId = best.addonId,
                        startPositionMs = resumeMs,
                        fallbackStreams = fallbacks,
                    ),
                )
            } else if (!config.isCar) {
                Toast.makeText(ctx, "No streams available for auto-pick", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun onEpisodeClicked(m: MetaDetail, ep: Video) {
        if (!navigator.app.settings.autoPickStreamEnabled) {
            navigator.openStreams(m, ep)
            return
        }
        val offline = navigator.app.downloads.findCompleted(ep.id)
        val seriesRefs = m.orderedVideos().map { SeriesVideoRef(it.id, it.fullLabel()) }
        if (offline != null) {
            val resumeMs = repo.progress.resumePositionMs(offline.videoId, offline.streamJson)
            config.onStream(
                offline.toPlayRequest(startPositionMs = resumeMs).copy(
                    episodeLabel = ep.fullLabel(),
                    seriesVideos = seriesRefs,
                ),
            )
            return
        }
        autoPickJob?.cancel()
        autoPickJob = scope.launch {
            val groups = try {
                repo.streams(m.type, ep.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            val ranked = StreamAutoPicker.rank(groups, navigator.app.settings.autoPickPrefs(), serverReachable = true)
            val best = ranked.firstOrNull()
            if (best != null) {
                val raw = best.stream.rawJsonString()
                val resumeMs = repo.progress.resumePositionMs(ep.id, raw)
                val fallbacks = StreamAutoPicker.buildFallbackRefs(ranked, chosenStreamJson = raw, maxCount = 4)
                config.onStream(
                    PlayRequest(
                        metaId = m.id,
                        type = m.type,
                        videoId = ep.id,
                        name = m.name.ifBlank { m.id },
                        poster = m.poster,
                        episodeLabel = ep.fullLabel(),
                        streamJson = raw,
                        addonName = best.addonName,
                        addonId = best.addonId,
                        startPositionMs = resumeMs,
                        seriesVideos = seriesRefs,
                        fallbackStreams = fallbacks,
                    ),
                )
            } else {
                navigator.openStreams(m, ep)
            }
        }
    }

    private fun selectNextEpisodesForBatch(m: MetaDetail, count: Int): List<Video> {
        val seasonEps = m.episodesForSeason(selectedSeason)
        val allOrdered = m.orderedVideos()
        val startIdx = seasonEps.firstOrNull()?.let { first -> allOrdered.indexOfFirst { it.id == first.id } } ?: 0
        val forward = if (startIdx >= 0) allOrdered.drop(startIdx) else allOrdered
        val unwatched = forward.filter { ep ->
            !repo.progress.isVideoWatched(ep.id) &&
                navigator.app.downloads.findByVideoId(ep.id).none { it.status != DownloadStatus.FAILED }
        }
        return (if (unwatched.isNotEmpty()) unwatched else seasonEps).take(count)
    }

    private fun onBatchDownloadClicked(m: MetaDetail) {
        val next3 = selectNextEpisodesForBatch(m, 3)
        val seasonEps = m.episodesForSeason(selectedSeason)
        if (config.isCar) {
            queueBatchEpisodes(m, next3)
            return
        }
        val seasonLabel = if (selectedSeason == 0) "Specials" else "Season $selectedSeason"
        AlertDialog.Builder(ctx)
            .setTitle("Road Trip Pack")
            .setMessage("Automatically pick the best stream for each episode and download them one by one for offline viewing.")
            .setPositiveButton("Next ${next3.size} unwatched") { _, _ ->
                queueBatchEpisodes(m, next3)
            }
            .setNeutralButton("Entire $seasonLabel (${seasonEps.size})") { _, _ ->
                queueBatchEpisodes(m, seasonEps)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun queueBatchEpisodes(m: MetaDetail, eps: List<Video>) {
        if (eps.isEmpty()) {
            if (!config.isCar) Toast.makeText(ctx, "No episodes to download", Toast.LENGTH_SHORT).show()
            return
        }
        batchDlLabelTv?.text = "Queueing…"
        navigator.app.downloads.enqueueSeriesBatch(
            meta = m,
            episodes = eps,
            allowCellular = false,
            queueForWifiIfMetered = true,
        ) { summary ->
            val msg = buildString {
                if (summary.queued > 0) {
                    append("Queued ${summary.queued} ep${if (summary.queued == 1) "" else "s"}")
                    if (summary.waitingWifi > 0) append(" (Wi-Fi)")
                } else if (summary.alreadySaved > 0) {
                    append("Already saved offline")
                } else {
                    append(summary.failedReason ?: "No downloadable streams found")
                }
            }
            batchDlLabelTv?.text = if (summary.queued > 0) "Queued ${summary.queued}" else "Next 3"
            if (!config.isCar) {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            }
            refreshEpisodes()
        }
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy)) {
            val pills = seasonPills
            if (pills != null) pills.view.scrollBy(dx, 0) else streams?.scrollTabsBy(dx)
        } else {
            list.scrollBy(0, dy)
        }
    }

    override fun release() {
        navigator.app.downloads.removeListener(downloadsListener)
        scope.cancel()
    }
}
