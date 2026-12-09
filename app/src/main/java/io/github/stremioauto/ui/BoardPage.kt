package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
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

enum class BoardMode { HOME, DISCOVER, LIBRARY }

sealed class BoardChip(val key: String, val label: String) {
    data object ContinueWatching : BoardChip("continue", "Continue watching")
    data object Library : BoardChip("library", "Library")
    data class Catalog(val ref: CatalogRef) : BoardChip(ref.key, ref.label)
}

private data class SubFilter(
    val tag: String,
    val value: String,
    val label: String,
)

data class BoardCardItem(
    val id: String,
    val type: String,
    val name: String,
    val poster: String?,
    val subtitle: String? = null,
    val releaseInfo: String? = null,
    val imdbRating: String? = null,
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
    initialMode: BoardMode = BoardMode.HOME,
) : Page {
    override val pageId: String = "board"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val imageLoader = navigator.app.imageLoader

    var mode: BoardMode = initialMode
        private set

    private var chips: List<BoardChip> = emptyList()
    private var selectedKey: String? = null
    private var subFilters: List<SubFilter> = emptyList()
    private var selectedSubFilter: String = "All"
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

    private val subFiltersView = RecyclerView(ctx).apply {
        tag = "board:subfilters"
        contentDescription = "Genre and type filters"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(0), ctx.dp(12), ctx.dp(8))
        visibility = View.GONE
    }

    private val headerContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(UiColors.SURFACE)
        addView(chipsView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(subFiltersView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(View(ctx).apply { setBackgroundColor(UiColors.BORDER) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)))
    }

    private val gridManager = GridLayoutManager(ctx, 3)

    private val gridView = RecyclerView(ctx).apply {
        tag = "board:grid"
        contentDescription = "Catalog posters"
        layoutManager = gridManager
        clipToPadding = false
        setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(16))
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
        textSize = 15f * config.textScale
        gravity = Gravity.CENTER
        setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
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
        addView(headerContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val chipAdapter = ChipAdapter()
    private val subFilterAdapter = SubFilterAdapter()
    private val cardAdapter = CardAdapter()

    init {
        chipsView.adapter = chipAdapter
        subFiltersView.adapter = subFilterAdapter
        gridView.adapter = cardAdapter
    }

    fun setMode(newMode: BoardMode) {
        if (mode == newMode && loadedOnce) {
            refresh(preserveSelection = true, reloadCatalogIfSame = false)
            return
        }
        mode = newMode
        selectedSubFilter = "All"
        refresh(preserveSelection = false, reloadCatalogIfSame = true)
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
                val hasLib = repo.hasLibraryItems()

                val newChips: List<BoardChip> = when (mode) {
                    BoardMode.HOME -> buildList {
                        if (cw.isNotEmpty()) add(BoardChip.ContinueWatching)
                        if (hasLib) add(BoardChip.Library)
                        addAll(AddonClient.boardCatalogs(addons).map { BoardChip.Catalog(it) })
                    }
                    BoardMode.DISCOVER -> AddonClient.boardCatalogs(addons).map { BoardChip.Catalog(it) }
                    BoardMode.LIBRARY -> listOf(BoardChip.Library)
                }

                val prevKey = selectedKey
                chips = newChips
                loadedOnce = true

                val targetKey = when {
                    preserveSelection && prevKey != null && newChips.any { it.key == prevKey } -> prevKey
                    else -> newChips.firstOrNull()?.key
                }
                val switchedChip = targetKey != prevKey
                if (switchedChip) selectedSubFilter = "All"
                selectedKey = targetKey
                chipAdapter.notifyDataSetChanged()

                val active = newChips.firstOrNull { it.key == targetKey }
                updateSubFiltersFor(active)
                if (active != null) {
                    val isSameCatalog = active is BoardChip.Catalog && targetKey == prevKey && cards.isNotEmpty()
                    if (reloadCatalogIfSame || !isSameCatalog) {
                        loadChipContent(active)
                    } else {
                        cardAdapter.notifyDataSetChanged()
                    }
                } else {
                    cards.clear()
                    cardAdapter.notifyDataSetChanged()
                    showEmpty("No catalogs installed. Add addons in Addons or Settings.")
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
        selectedSubFilter = "All"
        chipAdapter.notifyDataSetChanged()
        updateSubFiltersFor(target)
        loadChipContent(target)
    }

    private fun updateSubFiltersFor(chip: BoardChip?) {
        val next = when (chip) {
            is BoardChip.Catalog -> {
                val genres = chip.ref.catalog.genreOptions()
                if (genres.isEmpty()) emptyList()
                else listOf(SubFilter("genre:All", "All", "All")) + genres.map { g ->
                    SubFilter("genre:$g", g, g)
                }
            }
            BoardChip.Library -> listOf(
                SubFilter("libfilter:all", "All", "All"),
                SubFilter("libfilter:movie", "movie", "Movies"),
                SubFilter("libfilter:series", "series", "Series"),
            )
            else -> emptyList()
        }
        subFilters = next
        if (next.none { it.value == selectedSubFilter }) {
            selectedSubFilter = next.firstOrNull()?.value ?: "All"
        }
        subFilterAdapter.notifyDataSetChanged()
        subFiltersView.visibility = if (next.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun activeGenreOrNull(): String? =
        selectedSubFilter.takeIf { !it.equals("All", ignoreCase = true) }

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
                        val remMin = if (cw.durationMs > cw.positionMs) {
                            ((cw.durationMs - cw.positionMs) / 60_000L).coerceAtLeast(1L)
                        } else {
                            0L
                        }
                        val sub = listOfNotNull(
                            cw.episodeLabel,
                            if (remMin > 0L) "${remMin}m left" else null,
                        ).joinToString(" · ").ifBlank { null }
                        BoardCardItem(
                            id = cw.metaId,
                            type = cw.type,
                            name = cw.name,
                            poster = cw.poster,
                            subtitle = sub,
                            progressFraction = frac,
                            continueEntry = cw,
                        )
                    }
                    BoardChip.Library -> {
                        val libTypeFilter = activeGenreOrNull()
                        repo.library()
                            .filter { libTypeFilter == null || it.type.equals(libTypeFilter, ignoreCase = true) }
                            .map { lib ->
                                BoardCardItem(
                                    id = lib.id,
                                    type = lib.type,
                                    name = lib.name.ifBlank { lib.id },
                                    poster = lib.poster,
                                    subtitle = lib.type.replaceFirstChar { it.uppercase() },
                                )
                            }
                    }
                    is BoardChip.Catalog -> {
                        val genre = activeGenreOrNull()
                        val page = repo.catalogPage(chip.ref, skip = 0, genre = genre)
                        hasMore = page.isNotEmpty()
                        page.map { it.toCard() }
                    }
                }
                cards.clear()
                cards.addAll(items)
                cardAdapter.notifyDataSetChanged()
                gridView.scrollToPosition(0)
                loadingPage = false
                if (items.isEmpty()) {
                    val emptyMsg = if (chip is BoardChip.Library) {
                        "Your library is empty.\nTap \"+ Library\" on any movie or series to save it here."
                    } else {
                        "No items in ${chip.label}"
                    }
                    showEmpty(emptyMsg)
                } else {
                    showGrid()
                }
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
        val genre = activeGenreOrNull()
        pageJob = scope.launch {
            try {
                val more = repo.catalogPage(active.ref, skip = skip, genre = genre)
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
        releaseInfo = releaseInfo?.takeIf { it.isNotBlank() },
        imdbRating = imdbRating?.takeIf { it.isNotBlank() },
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
                textSize = 12.5f * config.textScale
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 40 else 36)
                setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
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
            holder.tv.background = if (selected) {
                accentButtonBg(ctx, 20)
            } else {
                roundedBg(UiColors.SURFACE_ELEVATED, 20, ctx, strokeColor = UiColors.BORDER, strokeDp = 1)
            }
            holder.tv.setOnClickListener { selectChipByKey(chip.key) }
        }
    }

    private class ChipVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private inner class SubFilterAdapter : RecyclerView.Adapter<SubFilterVH>() {
        override fun getItemCount(): Int = subFilters.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SubFilterVH {
            val tv = TextView(ctx).apply {
                textSize = 11.5f * config.textScale
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 32 else 30)
                setPadding(ctx.dp(12), ctx.dp(5), ctx.dp(12), ctx.dp(5))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = ctx.dp(6)
                }
            }
            return SubFilterVH(tv)
        }

        override fun onBindViewHolder(holder: SubFilterVH, position: Int) {
            val f = subFilters[position]
            val selected = f.value == selectedSubFilter
            holder.tv.text = f.label
            holder.tv.tag = f.tag
            holder.tv.contentDescription = f.label
            holder.tv.setTextColor(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            holder.tv.background = roundedBg(
                fillColor = if (selected) UiColors.BADGE_VIOLET_BG else UiColors.BG,
                radiusDp = 14,
                context = ctx,
                strokeColor = if (selected) UiColors.ACCENT else UiColors.BORDER,
                strokeDp = 1,
            )
            holder.tv.setOnClickListener {
                if (selectedSubFilter == f.value) return@setOnClickListener
                selectedSubFilter = f.value
                notifyDataSetChanged()
                val active = chips.firstOrNull { it.key == selectedKey } ?: return@setOnClickListener
                loadChipContent(active)
            }
        }
    }

    private class SubFilterVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private inner class CardAdapter : RecyclerView.Adapter<CardVH>() {
        override fun getItemCount(): Int = cards.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                )
            }
            val posterFrame = FrameLayout(ctx).apply {
                background = roundedBg(UiColors.PLACEHOLDER, 10, ctx, strokeColor = UiColors.BORDER, strokeDp = 1)
                clipToOutline = true
            }
            val img = PosterImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val bottomScrim = View(ctx).apply {
                background = gradientBg(
                    colors = intArrayOf(0x000B0A12, 0xCC0B0A12.toInt()),
                    orientation = GradientDrawable.Orientation.TOP_BOTTOM,
                )
            }
            val ratingBadge = TextView(ctx).apply {
                setTextColor(UiColors.BADGE_GOLD_TEXT)
                textSize = 10f * config.textScale
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                background = roundedBg(0xD9151324.toInt(), 8, ctx, strokeColor = UiColors.BADGE_GOLD_BG, strokeDp = 1)
                setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
                visibility = View.GONE
            }
            val watchedBadge = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_check_circle)
                setColorFilter(UiColors.BADGE_GREEN_TEXT)
                background = roundedBg(0xD90B0A12.toInt(), 12, ctx)
                setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), ctx.dp(2))
                visibility = View.GONE
            }
            val dismissBtn = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(Color.WHITE)
                contentDescription = "Dismiss from Continue Watching"
                background = roundedBg(0xCC151324.toInt(), 14, ctx)
                setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
                visibility = View.GONE
            }
            val yearBadge = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 9.5f * config.textScale
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                background = roundedBg(0xB30B0A12.toInt(), 6, ctx)
                setPadding(ctx.dp(5), ctx.dp(2), ctx.dp(5), ctx.dp(2))
                visibility = View.GONE
            }
            val barTrack = FrameLayout(ctx).apply {
                setBackgroundColor(0x99000000.toInt())
                visibility = View.GONE
            }
            val barFill = View(ctx).apply {
                setBackgroundColor(UiColors.ACCENT)
            }
            barTrack.addView(barFill, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))

            posterFrame.addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            posterFrame.addView(bottomScrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(48), Gravity.BOTTOM))
            posterFrame.addView(
                ratingBadge,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    setMargins(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
                },
            )
            posterFrame.addView(
                watchedBadge,
                FrameLayout.LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.TOP or Gravity.START).apply {
                    setMargins(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
                },
            )
            posterFrame.addView(
                dismissBtn,
                FrameLayout.LayoutParams(ctx.dp(26), ctx.dp(26), Gravity.TOP or Gravity.END).apply {
                    setMargins(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(5))
                },
            )
            posterFrame.addView(
                yearBadge,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                    setMargins(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(8))
                },
            )
            posterFrame.addView(barTrack, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(4), Gravity.BOTTOM))

            val title = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 12.5f * config.textScale
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(ctx.dp(2), ctx.dp(6), ctx.dp(2), 0)
            }
            val sub = TextView(ctx).apply {
                setTextColor(UiColors.ACCENT_LIGHT)
                textSize = 10.5f * config.textScale
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(ctx.dp(2), ctx.dp(2), ctx.dp(2), 0)
                visibility = View.GONE
            }
            root.addView(posterFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            root.addView(title)
            root.addView(sub)
            return CardVH(root, img, title, sub, ratingBadge, watchedBadge, dismissBtn, yearBadge, barTrack, barFill)
        }

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val item = cards[position]
            holder.root.tag = "poster:${item.id}"
            holder.root.contentDescription = "poster:${item.id} ${item.name}"
            holder.title.text = item.name

            val cw = item.continueEntry
            if (cw != null) {
                holder.dismissBtn.visibility = View.VISIBLE
                holder.dismissBtn.tag = "cw_dismiss:${cw.videoId}"
                holder.dismissBtn.setOnClickListener {
                    repo.progress.dismissContinueWatching(cw.videoId)
                    refresh(preserveSelection = true, reloadCatalogIfSame = true)
                }
                holder.ratingBadge.visibility = View.GONE
                holder.yearBadge.visibility = View.GONE
            } else {
                holder.dismissBtn.visibility = View.GONE
                if (!item.imdbRating.isNullOrBlank()) {
                    holder.ratingBadge.text = "★ ${item.imdbRating}"
                    holder.ratingBadge.visibility = View.VISIBLE
                } else {
                    holder.ratingBadge.visibility = View.GONE
                }
                val yr = item.releaseInfo?.take(4)?.takeIf { it.isNotBlank() }
                if (yr != null) {
                    holder.yearBadge.text = yr
                    holder.yearBadge.visibility = View.VISIBLE
                } else {
                    holder.yearBadge.visibility = View.GONE
                }
            }

            holder.watchedBadge.visibility = if (repo.progress.isVideoWatched(item.id)) View.VISIBLE else View.GONE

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
        val ratingBadge: TextView,
        val watchedBadge: ImageView,
        val dismissBtn: ImageButton,
        val yearBadge: TextView,
        val barTrack: FrameLayout,
        val barFill: View,
    ) : RecyclerView.ViewHolder(root)
}
