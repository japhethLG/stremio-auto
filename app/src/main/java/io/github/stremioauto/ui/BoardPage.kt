package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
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
import kotlin.math.abs

sealed class BoardChip(val key: String, val label: String) {
    data object ContinueWatching : BoardChip("continue", "Continue watching")
    data object Library : BoardChip("library", "Library")
    data class Catalog(val ref: CatalogRef) : BoardChip(ref.key, ref.label)
}

data class BoardCardItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val subtitle: String? = null,
    val progressFraction: Float = 0f,
    val continueEntry: ContinueWatchingEntry? = null,
)

class PosterImageView(context: Context) : ImageView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * 1.45f).toInt().coerceAtLeast(1)
        setMeasuredDimension(w, h)
    }
}

class BoardPage(
    private val ctx: Context,
    private val navigator: Navigator,
) : Page {
    override val pageId: String = "board"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val imageLoader = navigator.app.imageLoader

    private var chips: List<BoardChip> = emptyList()
    private var selectedKey: String? = null
    private var cards: MutableList<BoardCardItem> = mutableListOf()
    private var loadingPage = false
    private var hasMore = false
    private var loadJob: Job? = null
    private var pageJob: Job? = null
    private var loadedOnce = false

    private val chipsView = RecyclerView(ctx).apply {
        tag = "board:chips"
        contentDescription = "Catalog tabs"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
    }

    private val gridManager = GridLayoutManager(ctx, 3)

    private val gridView = RecyclerView(ctx).apply {
        tag = "board:grid"
        contentDescription = "Catalog posters"
        layoutManager = gridManager
        clipToPadding = false
        setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(8), ctx.dp(16))
        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val wDp = (v.width / resources.displayMetrics.density).toInt()
            if (wDp > 0) {
                val cols = maxOf(3, wDp / 130)
                if (gridManager.spanCount != cols) {
                    gridManager.spanCount = cols
                }
            }
        }
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) maybeLoadNextPage()
            }
        })
    }

    private val loadingOverlay = makeLoadingView(ctx, "Loading catalogs…").apply {
        visibility = View.GONE
    }
    private val emptyText = TextView(ctx).apply {
        text = "Nothing here yet"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 16f * config.textScale
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val errorHolder = FrameLayout(ctx).apply {
        visibility = View.GONE
    }

    private val contentFrame = FrameLayout(ctx).apply {
        addView(gridView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loadingOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(emptyText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(UiColors.BG)
        tag = "page:board"
        addView(chipsView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val chipAdapter = ChipAdapter()
    private val cardAdapter = CardAdapter()

    init {
        chipsView.adapter = chipAdapter
        gridView.adapter = cardAdapter
    }

    override fun onShown() {
        refresh(preserveSelection = loadedOnce, reloadCatalogIfSame = !loadedOnce)
    }

    fun refresh(preserveSelection: Boolean = true, reloadCatalogIfSame: Boolean = true) {
        loadJob?.cancel()
        loadJob = scope.launch {
            if (!loadedOnce) showLoading()
            try {
                val addons = repo.addons()
                val cw = repo.continueWatching()
                val signedIn = navigator.app.account.isSignedIn

                val newChips = buildList {
                    if (cw.isNotEmpty()) add(BoardChip.ContinueWatching)
                    if (signedIn) add(BoardChip.Library)
                    addAll(AddonClient.boardCatalogs(addons).map { BoardChip.Catalog(it) })
                }
                val prevKey = selectedKey
                chips = newChips
                loadedOnce = true

                val targetKey = when {
                    preserveSelection && prevKey != null && newChips.any { it.key == prevKey } -> prevKey
                    else -> newChips.firstOrNull()?.key
                }
                selectedKey = targetKey
                chipAdapter.notifyDataSetChanged()

                val active = newChips.firstOrNull { it.key == targetKey }
                if (active != null) {
                    val isSameCatalog = active is BoardChip.Catalog && targetKey == prevKey && cards.isNotEmpty()
                    if (reloadCatalogIfSame || !isSameCatalog) {
                        loadChipContent(active)
                    }
                } else {
                    cards.clear()
                    cardAdapter.notifyDataSetChanged()
                    showEmpty("No catalogs installed. Add addons in Settings.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                showError(t.message ?: "Failed to load catalogs") { refresh(preserveSelection = false) }
            }
        }
    }

    fun selectChipByKey(key: String) {
        val target = chips.firstOrNull { it.key == key } ?: return
        selectedKey = target.key
        chipAdapter.notifyDataSetChanged()
        loadChipContent(target)
    }

    private fun loadChipContent(chip: BoardChip) {
        pageJob?.cancel()
        loadingPage = true
        hasMore = false
        showLoading()
        pageJob = scope.launch {
            try {
                val items: List<BoardCardItem> = when (chip) {
                    BoardChip.ContinueWatching -> repo.continueWatching().map { cw ->
                        val frac = if (cw.durationMs > 0) (cw.positionMs.toFloat() / cw.durationMs.toFloat()).coerceIn(0f, 1f) else 0f
                        BoardCardItem(
                            id = cw.metaId,
                            type = cw.type,
                            name = cw.name,
                            poster = cw.poster,
                            subtitle = cw.episodeLabel,
                            progressFraction = frac,
                            continueEntry = cw,
                        )
                    }
                    BoardChip.Library -> repo.library().map { lib ->
                        BoardCardItem(
                            id = lib.id,
                            type = lib.type,
                            name = lib.name.ifBlank { lib.id },
                            poster = lib.poster,
                        )
                    }
                    is BoardChip.Catalog -> {
                        val page = repo.catalogPage(chip.ref, skip = 0)
                        hasMore = page.isNotEmpty()
                        page.map { it.toCard() }
                    }
                }
                cards.clear()
                cards.addAll(items)
                cardAdapter.notifyDataSetChanged()
                gridView.scrollToPosition(0)
                loadingPage = false
                if (items.isEmpty()) showEmpty("No items in ${chip.label}") else showGrid()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingPage = false
                showError(t.message ?: "Failed to load ${chip.label}") { loadChipContent(chip) }
            }
        }
    }

    private fun maybeLoadNextPage() {
        val active = chips.firstOrNull { it.key == selectedKey } as? BoardChip.Catalog ?: return
        if (loadingPage || !hasMore) return
        val lastVisible = gridManager.findLastVisibleItemPosition()
        if (lastVisible < cards.size - gridManager.spanCount * 2) return

        loadingPage = true
        val skip = cards.size
        pageJob = scope.launch {
            try {
                val more = repo.catalogPage(active.ref, skip = skip)
                val existingIds = cards.map { it.id }.toSet()
                val unique = more.filterNot { it.id in existingIds }.map { it.toCard() }
                if (unique.isEmpty()) {
                    hasMore = false
                } else {
                    val start = cards.size
                    cards.addAll(unique)
                    cardAdapter.notifyItemRangeInserted(start, unique.size)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                hasMore = false
            } finally {
                loadingPage = false
            }
        }
    }

    private fun MetaPreview.toCard() = BoardCardItem(
        id = id,
        type = type,
        name = name.ifBlank { id },
        poster = poster,
    )

    private fun onCardClicked(item: BoardCardItem) {
        val cw = item.continueEntry
        if (cw != null && !cw.streamJson.isNullOrBlank()) {
            val resumePos = repo.progress.resumePositionMs(cw.videoId, cw.streamJson)
            config.onStream(
                PlayRequest(
                    metaId = cw.metaId,
                    type = cw.type,
                    videoId = cw.videoId,
                    name = cw.name,
                    poster = cw.poster,
                    episodeLabel = cw.episodeLabel,
                    streamJson = cw.streamJson,
                    addonName = cw.addonName ?: "Saved stream",
                    startPositionMs = resumePos,
                ),
            )
        } else {
            navigator.openDetail(item.type, item.id, item.name, item.poster)
        }
    }

    private fun showLoading() {
        loadingOverlay.visibility = View.VISIBLE
        gridView.visibility = View.GONE
        emptyText.visibility = View.GONE
        errorHolder.visibility = View.GONE
    }

    private fun showGrid() {
        loadingOverlay.visibility = View.GONE
        gridView.visibility = View.VISIBLE
        emptyText.visibility = View.GONE
        errorHolder.visibility = View.GONE
    }

    private fun showEmpty(msg: String) {
        loadingOverlay.visibility = View.GONE
        gridView.visibility = View.GONE
        emptyText.text = msg
        emptyText.visibility = View.VISIBLE
        errorHolder.visibility = View.GONE
    }

    private fun showError(msg: String, retry: () -> Unit) {
        loadingOverlay.visibility = View.GONE
        gridView.visibility = View.GONE
        emptyText.visibility = View.GONE
        errorHolder.removeAllViews()
        errorHolder.addView(makeErrorView(ctx, config, msg, retry))
        errorHolder.visibility = View.VISIBLE
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy)) {
            chipsView.scrollBy(dx, 0)
        } else {
            gridView.scrollBy(0, dy)
            if (dy > 0) maybeLoadNextPage()
        }
    }

    override fun release() {
        scope.cancel()
    }

    private inner class ChipAdapter : RecyclerView.Adapter<ChipVH>() {
        override fun getItemCount(): Int = chips.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipVH {
            val tv = TextView(ctx).apply {
                textSize = 13f * config.textScale
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 44 else 38)
                setPadding(ctx.dp(18), ctx.dp(8), ctx.dp(18), ctx.dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = ctx.dp(8)
                }
            }
            return ChipVH(tv)
        }

        override fun onBindViewHolder(holder: ChipVH, position: Int) {
            val chip = chips[position]
            val selected = chip.key == selectedKey
            holder.tv.text = chip.label
            holder.tv.tag = "chip:${chip.key}"
            holder.tv.contentDescription = chip.label
            holder.tv.setTextColor(if (selected) Color.WHITE else UiColors.TEXT_SECONDARY)
            holder.tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            holder.tv.requestLayout()
            holder.tv.background = roundedBg(
                fillColor = if (selected) UiColors.SURFACE_SELECTED else UiColors.SURFACE_ALT,
                radiusDp = 20,
                context = ctx,
            )
            holder.tv.setOnClickListener { selectChipByKey(chip.key) }
        }
    }

    private class ChipVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private inner class CardAdapter : RecyclerView.Adapter<CardVH>() {
        override fun getItemCount(): Int = cards.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                )
            }
            val posterFrame = FrameLayout(ctx).apply {
                background = roundedBg(UiColors.PLACEHOLDER, 8, ctx)
                clipToOutline = true
            }
            val img = PosterImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val barTrack = FrameLayout(ctx).apply {
                setBackgroundColor(0x88000000.toInt())
                visibility = View.GONE
            }
            val barFill = View(ctx).apply {
                setBackgroundColor(UiColors.ACCENT)
            }
            barTrack.addView(barFill, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))
            posterFrame.addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            posterFrame.addView(barTrack, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(4), Gravity.BOTTOM))

            val title = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 12.5f * config.textScale
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(ctx.dp(2), ctx.dp(6), ctx.dp(2), 0)
            }
            val sub = TextView(ctx).apply {
                setTextColor(UiColors.ACCENT_LIGHT)
                textSize = 11f * config.textScale
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), 0)
                visibility = View.GONE
            }
            root.addView(posterFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            root.addView(title)
            root.addView(sub)
            return CardVH(root, img, title, sub, barTrack, barFill)
        }

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val item = cards[position]
            holder.root.tag = "poster:${item.id}"
            holder.root.contentDescription = "poster:${item.id} ${item.name}"
            holder.title.text = item.name
            if (!item.subtitle.isNullOrBlank()) {
                holder.sub.text = item.subtitle
                holder.sub.visibility = View.VISIBLE
            } else {
                holder.sub.visibility = View.GONE
            }
            if (item.progressFraction > 0.01f) {
                holder.barTrack.visibility = View.VISIBLE
                holder.barTrack.post {
                    val w = (holder.barTrack.width * item.progressFraction).toInt().coerceAtLeast(ctx.dp(4))
                    holder.barFill.layoutParams = FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.MATCH_PARENT)
                }
            } else {
                holder.barTrack.visibility = View.GONE
            }
            loadPoster(holder.img, item.poster, imageLoader)
            holder.root.setOnClickListener { onCardClicked(item) }
        }
    }

    private class CardVH(
        val root: LinearLayout,
        val img: ImageView,
        val title: TextView,
        val sub: TextView,
        val barTrack: FrameLayout,
        val barFill: View,
    ) : RecyclerView.ViewHolder(root)
}
