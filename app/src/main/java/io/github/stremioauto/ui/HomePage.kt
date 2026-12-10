package io.github.stremioauto.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.CatalogRef
import io.github.stremioauto.data.ContinueWatchingEntry
import io.github.stremioauto.data.MetaPreview
import io.github.stremioauto.data.PlayRequest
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
        onSeeAll = { model -> navigator.openTab(BrowseTab.DISCOVER, model.key) },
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
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    override val view: View = FrameLayout(ctx).apply {
        tag = "page:home"
        background = appBackground(ctx)
        addView(list, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(message, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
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
            try {
                val addons = repo.addons()
                val cw = repo.continueWatching()
                val refs = AddonClient.boardCatalogs(addons).filter { !it.catalog.hasRequiredExtras() }

                val keep = refs.map { it.key }.toSet()
                catalogModels.keys.retainAll(keep)
                for (ref in refs) {
                    if (ref.key !in catalogModels) {
                        catalogModels[ref.key] = CatalogRowModel(ref.key, rowTitle(ref), showSeeAll = true) to ref
                    }
                }
                val rows = buildList {
                    if (cw.isNotEmpty()) {
                        add(CatalogRowModel(KEY_CONTINUE, "Continue Watching", showSeeAll = false, items = cw.map { it.toCard() }))
                    }
                    refs.forEach { ref -> catalogModels[ref.key]?.first?.let { add(it) } }
                }
                loadedOnce = true
                adapter.rows = rows
                adapter.notifyDataSetChanged()
                if (rows.isEmpty()) {
                    message.text = "No catalogs installed.\nAdd addons in the Addons tab on your phone."
                    show(message)
                } else {
                    show(list)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                errorHolder.removeAllViews()
                errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Failed to load catalogs") { refresh() })
                show(errorHolder)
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
        val cw = item.continueEntry
        if (cw != null && !cw.streamJson.isNullOrBlank()) {
            config.onStream(cw.toResumeRequest(repo.progress.resumePositionMs(cw.videoId, cw.streamJson)))
        } else {
            navigator.openDetail(item.type, item.id, item.name, item.poster)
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
    }
}

/** "Popular - Movie": Stremio's row title for a catalog. */
fun rowTitle(ref: CatalogRef): String = ref.label

fun MetaPreview.toCard() = BoardCardItem(
    id = id,
    type = type,
    name = name.ifBlank { id },
    poster = poster,
    releaseInfo = releaseInfo?.takeIf { it.isNotBlank() },
    imdbRating = imdbRating?.takeIf { it.isNotBlank() },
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
