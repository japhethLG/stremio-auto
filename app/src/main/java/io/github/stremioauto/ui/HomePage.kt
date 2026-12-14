package io.github.stremioauto.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.CatalogRef
import io.github.stremioauto.data.ContinueWatchingEntry
import io.github.stremioauto.data.MetaPreview
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.offline.DownloadRecord
import io.github.stremioauto.offline.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs

/** Stremio's Board: Continue Watching, then one row per installed catalog, each with SEE ALL. */
class HomePage(
    private val ctx: Context,
    private val navigator: Navigator,
) : Page {
    override val pageId: String = "home"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val downloads = navigator.app.downloads

    /** Catalog rows by key, kept across refreshes so returning to Home doesn't refetch. */
    private val catalogModels = LinkedHashMap<String, Pair<CatalogRowModel, CatalogRef>>()
    private val fetchLimit = Semaphore(3)
    private var refreshJob: Job? = null
    private var loadedOnce = false

    private val adapter = CatalogRowsAdapter(
        ctx = ctx,
        config = config,
        imageLoader = navigator.app.imageLoader,
        isWatched = { id -> repo.progress.isVideoWatched(id) },
        onNeedItems = { model -> loadRow(model) },
        onItemClick = { item -> openItem(item) },
        onSeeAll = { model ->
            if (model.key == KEY_DOWNLOADS) {
                navigator.openTab(BrowseTab.LIBRARY, LibraryPage.SECTION_DOWNLOADS)
            } else {
                navigator.openTab(BrowseTab.DISCOVER, model.key)
            }
        },
        onDismiss = { item ->
            item.continueEntry?.let { repo.progress.dismissContinueWatching(it.videoId) }
            refresh()
        },
    )

    private val list = RecyclerView(ctx).apply {
        tag = "home:rows"
        contentDescription = "Board"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        setPadding(0, ctx.dp(if (config.isCar) 4 else 0), 0, ctx.dp(24))
        itemAnimator = null
        setItemViewCacheSize(4)
    }

    private val loading = makeLoadingView(ctx, "Loading catalogs…").apply { visibility = View.GONE }
    private val message = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 15f * config.textScale
        gravity = Gravity.CENTER
        setPadding(ctx.dp(32), ctx.dp(32), ctx.dp(32), ctx.dp(32))
        visibility = View.GONE
    }
    private val offlinePill = LinearLayout(ctx).apply {
        tag = "home:offline_pill"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundedBg(UiColors.WARNING_BG, 14, ctx, strokeColor = 0x55FFB84D, strokeDp = 1)
        setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(14), ctx.dp(6))
        visibility = View.GONE
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_cloud_off)
            setColorFilter(UiColors.WARNING_TEXT)
        }, LinearLayout.LayoutParams(ctx.dp(16), ctx.dp(16)).apply { marginEnd = ctx.dp(8) })
        addView(TextView(ctx).apply {
            text = "Offline mode — showing saved downloads"
            setTextColor(UiColors.WARNING_TEXT)
            textSize = 12.5f * config.textScale
            weight(600)
        })
    }
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    override val view: View = LinearLayout(ctx).apply {
        tag = "page:home"
        orientation = LinearLayout.VERTICAL
        background = appBackground(ctx)
        addView(offlinePill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(14)
            topMargin = ctx.dp(8)
            bottomMargin = ctx.dp(4)
        })
        addView(FrameLayout(ctx).apply {
            addView(list, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(message, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    init {
        list.adapter = adapter
    }

    override fun onShown() {
        refresh()
    }

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            if (!loadedOnce) show(loading)
            val online = downloads.isOnline()
            offlinePill.visibility = if (!online) View.VISIBLE else View.GONE
            val dlRecords = downloads.all().filter { it.status == DownloadStatus.COMPLETED || it.isPlayablePartial }
            val dlRow = if (dlRecords.isNotEmpty()) {
                CatalogRowModel(
                    key = KEY_DOWNLOADS,
                    title = "Downloads",
                    showSeeAll = true,
                    items = dlRecords.map { it.toBoardCard() },
                )
            } else {
                null
            }
            try {
                val addons = if (online) repo.addons() else emptyList()
                val cw = if (online) repo.continueWatching() else repo.progress.localEntries()
                val rawRefs = AddonClient.boardCatalogs(addons).filter { !it.catalog.hasRequiredExtras() }
                val refs = navigator.app.settings.applyHomeRowPreferences(rawRefs)

                val keep = refs.map { it.key }.toSet()
                catalogModels.keys.retainAll(keep)
                for (ref in refs) {
                    if (ref.key !in catalogModels) {
                        catalogModels[ref.key] = CatalogRowModel(ref.key, rowTitle(ref), showSeeAll = true) to ref
                    }
                }
                val rows = buildList {
                    if (!online && dlRow != null) {
                        add(dlRow)
                    }
                    if (cw.isNotEmpty()) {
                        add(CatalogRowModel(KEY_CONTINUE, "Continue Watching", showSeeAll = false, items = cw.map { it.toCard() }))
                    }
                    if (online && dlRow != null) {
                        add(dlRow)
                    }
                    refs.forEach { ref -> catalogModels[ref.key]?.first?.let { add(it) } }
                }
                loadedOnce = true
                adapter.rows = rows
                adapter.notifyDataSetChanged()
                if (rows.isEmpty()) {
                    message.text = if (!online) {
                        "You're offline.\nDownload movies or episodes on Wi-Fi to watch them here anytime."
                    } else {
                        "No catalogs installed.\nAdd addons in the Addons tab on your phone."
                    }
                    show(message)
                } else {
                    show(list)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (dlRow != null) {
                    loadedOnce = true
                    adapter.rows = listOf(dlRow)
                    adapter.notifyDataSetChanged()
                    show(list)
                } else {
                    errorHolder.removeAllViews()
                    errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Failed to load catalogs") { refresh() })
                    show(errorHolder)
                }
            }
        }
    }

    private fun loadRow(model: CatalogRowModel) {
        val ref = catalogModels[model.key]?.second ?: return
        model.loading = true
        scope.launch {
            try {
                val res = fetchLimit.withPermit { repo.filteredCatalogPage(catalog = ref, rawSkip = 0) }
                model.items = res.items.map { it.toCard() }
                model.failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                model.items = emptyList()
                model.failed = true
            } finally {
                model.loading = false
            }
            adapter.rowChanged(model)
        }
    }

    private fun show(target: View) {
        for (v in listOf(list, loading, message, errorHolder)) {
            v.visibility = if (v === target) View.VISIBLE else View.GONE
        }
    }

    private fun openItem(item: BoardCardItem) {
        val dl = item.downloadRecord
        if (dl != null) {
            val resumeMs = repo.progress.resumePositionMs(dl.videoId, dl.streamJson)
            config.onStream(dl.toPlayRequest(startPositionMs = resumeMs))
            return
        }
        val cw = item.continueEntry
        if (cw != null && !cw.streamJson.isNullOrBlank()) {
            config.onStream(cw.toResumeRequest(repo.progress.resumePositionMs(cw.videoId, cw.streamJson)))
        } else {
            navigator.openDetail(item.type, item.id, item.name, item.poster, item.imdbRating)
        }
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy)) {
            adapter.centerRowStrip(list, Integer.signum(dx))?.scrollBy(dx, 0)
        } else {
            list.scrollBy(0, dy)
        }
    }

    override fun release() {
        scope.cancel()
    }

    companion object {
        const val KEY_CONTINUE = "continue"
        const val KEY_DOWNLOADS = "downloads"
    }
}

private fun DownloadRecord.toBoardCard(): BoardCardItem {
    val sub = when (status) {
        DownloadStatus.COMPLETED -> listOfNotNull(episodeLabel, "Offline").joinToString(" · ")
        else -> listOfNotNull(episodeLabel, "${progressPercent}%").joinToString(" · ")
    }
    return BoardCardItem(
        id = metaId,
        type = type,
        name = name,
        poster = posterPath?.let { "file://$it" } ?: remotePoster,
        subtitle = sub,
        progressFraction = if (status == DownloadStatus.COMPLETED) 0f else progressFraction,
        downloadRecord = this,
    )
}

/** "Popular - Movie": Stremio's row title for a catalog. */
fun rowTitle(ref: CatalogRef): String = ref.label

fun MetaPreview.toCard() = BoardCardItem(
    id = id,
    type = type,
    name = name.ifBlank { id },
    poster = poster,
    releaseInfo = releaseInfo?.takeIf { it.isNotBlank() },
    imdbRating = formattedRating(),
)

fun ContinueWatchingEntry.toCard(): BoardCardItem {
    val frac = if (durationMs > 0) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
    val remMin = if (durationMs > positionMs) ((durationMs - positionMs) / 60_000L).coerceAtLeast(1L) else 0L
    val sub = listOfNotNull(episodeLabel, if (remMin > 0L) "${remMin}m left" else null).joinToString(" · ").ifBlank { null }
    return BoardCardItem(
        id = metaId,
        type = type,
        name = name,
        poster = poster,
        subtitle = sub,
        progressFraction = frac,
        continueEntry = this,
    )
}

fun ContinueWatchingEntry.toResumeRequest(resumePos: Long) = PlayRequest(
    metaId = metaId,
    type = type,
    videoId = videoId,
    name = name,
    poster = poster,
    episodeLabel = episodeLabel,
    streamJson = streamJson!!,
    addonName = addonName ?: "Saved stream",
    startPositionMs = resumePos,
)
