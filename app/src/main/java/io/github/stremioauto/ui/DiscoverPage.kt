package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.AddonDescriptor
import io.github.stremioauto.data.CatalogRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/** "Movies", "Series", "Channels": Stremio's label for a content type. */
fun typeLabel(type: String): String = when (type.lowercase()) {
    "movie" -> "Movies"
    "series" -> "Series"
    "channel" -> "Channels"
    "tv" -> "TV"
    "anime" -> "Anime"
    else -> type.replaceFirstChar { it.uppercase() }
}

/** Grid columns: three on a phone like Stremio, as many ~118 dp posters as fit on a car screen. */
fun gridColumns(ctx: Context, config: UiConfig, widthPx: Int): Int {
    val wDp = (widthPx / ctx.resources.displayMetrics.density).toInt()
    return if (config.isCar) maxOf(4, wDp / 122) else maxOf(3, wDp / 150)
}

/** A poster grid for Discover and Library. */
class PosterGridAdapter(
    private val ctx: Context,
    private val config: UiConfig,
    private val imageLoader: ImageLoader,
    private val isWatched: (String) -> Boolean,
    private val onClick: (BoardCardItem) -> Unit,
) : RecyclerView.Adapter<PosterGridAdapter.VH>() {
    val items: MutableList<BoardCardItem> = mutableListOf()

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val cell = PosterCell(ctx, config)
        val gap = ctx.dp(if (config.isCar) 6 else 6)
        cell.root.setPadding(gap, gap, gap, gap)
        cell.root.layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
        return VH(cell)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.cell.bind(item, imageLoader, isWatched(item.id), showCaption = false, onClick = { onClick(item) }, onDismiss = null)
    }

    class VH(val cell: PosterCell) : RecyclerView.ViewHolder(cell.root)
}

/** Stremio's Discover: type, catalog, genre (and year) dropdowns over a paged poster grid. */
class DiscoverPage(
    private val ctx: Context,
    private val navigator: Navigator,
    initialCatalogKey: String? = null,
) : Page {
    override val pageId: String = "discover"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository

    private var addons: List<AddonDescriptor> = emptyList()
    private var catalogs: List<CatalogRef> = emptyList()
    private var selectedType: String? = null
    private var selectedKey: String? = initialCatalogKey
    private var selectedGenre: String = ALL
    private var selectedYear: String = ALL
    private var selectedRating: String = ALL
    private var nextRawSkip = 0
    private var hasMore = false
    private var loadingPage = false
    private var loadJob: Job? = null
    private var pageJob: Job? = null
    private var loadedOnce = false

    private val host = FrameLayout(ctx)

    private val typeDropdown = Dropdown(ctx, config, host, "type") { opt -> onTypeSelected(opt.value) }
    private val catalogDropdown = Dropdown(ctx, config, host, "catalog") { opt -> selectCatalog(opt.value) }
    private val genreDropdown = Dropdown(ctx, config, host, "genre") { opt ->
        selectedGenre = opt.value
        reloadGrid()
    }
    private val yearDropdown = Dropdown(ctx, config, host, "year") { opt ->
        selectedYear = opt.value
        reloadGrid()
    }
    private val ratingDropdown = Dropdown(ctx, config, host, "rating") { opt ->
        selectedRating = opt.value
        reloadGrid()
    }
    private val dropdowns = listOf(typeDropdown, catalogDropdown, genreDropdown, yearDropdown, ratingDropdown)

    private val barRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        dropdowns.forEach { d ->
            addView(d.button, LinearLayout.LayoutParams(ctx.dp(120), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(if (config.isCar) 10 else 12)
            })
        }
    }
    private val bar = HorizontalScrollView(ctx).apply {
        tag = "discover:filters"
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(ctx.dp(24))
        clipToPadding = false
        setPadding(ctx.dp(10), ctx.dp(if (config.isCar) 10 else 4), ctx.dp(10), ctx.dp(if (config.isCar) 8 else 10))
        addView(barRow)
        addOnLayoutChangeListener { _, l, _, r, _, ol, _, or, _ -> if (r - l != or - ol) sizeDropdowns() }
    }

    private val gridManager = GridLayoutManager(ctx, 3)
    private val adapter = PosterGridAdapter(ctx, config, navigator.app.imageLoader, { repo.progress.isVideoWatched(it) }) { item ->
        navigator.openDetail(item.type, item.id, item.name, item.poster, item.imdbRating)
    }
    private val grid = RecyclerView(ctx).apply {
        tag = "discover:grid"
        contentDescription = "Catalog posters"
        layoutManager = gridManager
        clipToPadding = false
        setPadding(ctx.dp(4), 0, ctx.dp(4), ctx.dp(24))
        itemAnimator = null
        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val cols = gridColumns(ctx, config, v.width)
            if (v.width > 0 && gridManager.spanCount != cols) gridManager.spanCount = cols
        }
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) maybeLoadNextPage()
            }
        })
    }

    private val loading = makeLoadingView(ctx, "Loading…").apply { visibility = View.GONE }
    private val message = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 15f * config.textScale
        gravity = Gravity.CENTER
        setPadding(ctx.dp(32), ctx.dp(32), ctx.dp(32), ctx.dp(32))
        visibility = View.GONE
    }
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }
    private val content = FrameLayout(ctx).apply {
        addView(grid, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(message, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override val view: View = host.apply {
        tag = "page:discover"
        background = appBackground(ctx)
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    init {
        grid.adapter = adapter
    }

    override fun onShown() {
        if (!loadedOnce) refresh() else adapter.notifyDataSetChanged()
    }

    private fun refresh() {
        loadJob?.cancel()
        loadJob = scope.launch {
            show(loading)
            try {
                addons = repo.addons()
                catalogs = AddonClient.boardCatalogs(addons)
                loadedOnce = true
                if (catalogs.isEmpty()) {
                    dropdowns.forEach { it.button.visibility = View.GONE }
                    message.text = "No catalogs installed.\nAdd addons in the Addons tab."
                    show(message)
                    return@launch
                }
                val start = catalogs.firstOrNull { it.key == selectedKey } ?: catalogs.first()
                applyCatalog(start)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                showError(t.message ?: "Failed to load catalogs") { refresh() }
            }
        }
    }

    /** Switches to a catalog by key (also used by a Home row's SEE ALL when Discover is already open). */
    fun selectCatalog(key: String) {
        val ref = catalogs.firstOrNull { it.key == key }
        if (ref == null) {
            selectedKey = key
            return
        }
        applyCatalog(ref)
    }

    private fun onTypeSelected(type: String) {
        val ref = catalogs.firstOrNull { it.catalog.type == type } ?: return
        applyCatalog(ref)
    }

    private fun applyCatalog(ref: CatalogRef) {
        selectedType = ref.catalog.type
        selectedKey = ref.key
        selectedGenre = ALL
        selectedYear = ALL
        selectedRating = ALL

        val types = catalogs.map { it.catalog.type }.distinct()
        typeDropdown.setOptions(types.map { DropdownOption(it, typeLabel(it), "type:$it") }, selectedType)

        val ofType = catalogs.filter { it.catalog.type == selectedType }
        val nameCounts = ofType.groupingBy { catalogName(it) }.eachCount()
        catalogDropdown.setOptions(
            ofType.map { c ->
                val name = catalogName(c)
                val label = if ((nameCounts[name] ?: 0) > 1) "$name (${c.addon.manifest.name})" else name
                DropdownOption(c.key, label, "catalog:${c.key}")
            },
            selectedKey,
        )

        val genres = if (ref.catalog.isYearCatalog()) {
            AddonClient.genreOptionsForType(addons, ref.addon.manifest.id, ref.catalog.type)
        } else {
            ref.catalog.pureGenreOptions()
        }
        if (genres.isEmpty()) {
            genreDropdown.button.visibility = View.GONE
        } else {
            genreDropdown.button.visibility = View.VISIBLE
            genreDropdown.setOptions(
                listOf(DropdownOption(ALL, "All genres", "genre:All")) + genres.map { DropdownOption(it, it, "genre:$it") },
                ALL,
            )
        }

        val years = ref.catalog.yearOptions()
            .ifEmpty { AddonClient.sameAddonYearCatalog(addons, ref.addon.manifest.id, ref.catalog.type)?.catalog?.yearOptions().orEmpty() }
            .ifEmpty { AddonClient.defaultYearOptions() }
        val yearOpts = if (ref.catalog.isYearCatalog()) {
            years.map { DropdownOption(it, it, "year:$it") }
        } else {
            listOf(DropdownOption(ALL, "All years", "year:All")) + years.map { DropdownOption(it, it, "year:$it") }
        }
        selectedYear = yearOpts.firstOrNull()?.value ?: ALL
        yearDropdown.button.visibility = View.VISIBLE
        yearDropdown.setOptions(yearOpts, selectedYear)

        ratingDropdown.button.visibility = View.VISIBLE
        ratingDropdown.setOptions(RATING_OPTIONS, ALL)
        sizeDropdowns()
        reloadGrid()
    }

    private fun catalogName(ref: CatalogRef): String = ref.catalog.name?.takeIf { it.isNotBlank() } ?: ref.catalog.id

    /** Three dropdowns share the width like Stremio's; a fourth makes the bar scroll. */
    private fun sizeDropdowns() {
        val w = bar.width - bar.paddingLeft - bar.paddingRight
        if (w <= 0) {
            bar.post { if (bar.width > 0) sizeDropdowns() }
            return
        }
        val visible = dropdowns.filter { it.button.visibility == View.VISIBLE }
        if (visible.isEmpty()) return
        val gap = ctx.dp(if (config.isCar) 10 else 12)
        val maxFit = if (config.isCar) (if (w >= ctx.dp(900)) 5 else 4) else 3
        val fitCount = visible.size.coerceAtMost(maxFit)
        val each = ((w - gap * (fitCount - 1)) / fitCount).coerceAtLeast(ctx.dp(112))
        val capped = if (config.isCar) each.coerceAtMost(ctx.dp(230)) else each
        visible.forEach { d ->
            val lp = d.button.layoutParams as LinearLayout.LayoutParams
            if (lp.width != capped) {
                lp.width = capped
                d.button.layoutParams = lp
            }
        }
    }

    private fun activeRef(): CatalogRef? = catalogs.firstOrNull { it.key == selectedKey }

    private fun reloadGrid() {
        val ref = activeRef() ?: return
        pageJob?.cancel()
        loadingPage = true
        hasMore = false
        nextRawSkip = 0
        show(loading)
        val genre = selectedGenre.takeIf { it != ALL }
        val year = selectedYear.takeIf { it != ALL }
        val minRating = selectedRating.takeIf { it != ALL }?.toDoubleOrNull()
        pageJob = scope.launch {
            try {
                val res = repo.filteredCatalogPage(
                    catalog = ref,
                    genre = genre,
                    year = year,
                    minRating = minRating,
                    rawSkip = 0,
                )
                nextRawSkip = res.nextRawSkip
                hasMore = res.hasMore
                adapter.items.clear()
                adapter.items.addAll(res.items.map { it.toCard() })
                adapter.notifyDataSetChanged()
                grid.scrollToPosition(0)
                loadingPage = false
                if (adapter.items.isEmpty()) {
                    if (genre != null || minRating != null || (year != null && !ref.catalog.isYearCatalog())) {
                        showEmptyWithReset("Nothing found for these filters")
                    } else {
                        message.text = "Nothing in ${ref.label}"
                        show(message)
                    }
                } else {
                    show(grid)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingPage = false
                showError(t.message ?: "Failed to load ${ref.label}") { reloadGrid() }
            }
        }
    }

    private fun maybeLoadNextPage() {
        val ref = activeRef() ?: return
        if (loadingPage || !hasMore) return
        val lastVisible = gridManager.findLastVisibleItemPosition()
        if (lastVisible < adapter.items.size - gridManager.spanCount * 2) return
        loadingPage = true
        val rawSkip = nextRawSkip
        val genre = selectedGenre.takeIf { it != ALL }
        val year = selectedYear.takeIf { it != ALL }
        val minRating = selectedRating.takeIf { it != ALL }?.toDoubleOrNull()
        pageJob = scope.launch {
            try {
                val res = repo.filteredCatalogPage(
                    catalog = ref,
                    genre = genre,
                    year = year,
                    minRating = minRating,
                    rawSkip = rawSkip,
                )
                nextRawSkip = res.nextRawSkip
                val existing = adapter.items.map { it.id }.toHashSet()
                val unique = res.items.filterNot { it.id in existing }.map { it.toCard() }
                if (unique.isEmpty()) {
                    hasMore = res.hasMore && res.nextRawSkip > rawSkip
                } else {
                    hasMore = res.hasMore
                    val start = adapter.items.size
                    adapter.items.addAll(unique)
                    adapter.notifyItemRangeInserted(start, unique.size)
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

    private fun show(target: View) {
        for (v in listOf(grid, loading, message, errorHolder)) {
            v.visibility = if (v === target) View.VISIBLE else View.GONE
        }
    }

    private fun showError(msg: String, retry: () -> Unit) {
        errorHolder.removeAllViews()
        errorHolder.addView(makeErrorView(ctx, config, msg, retry))
        show(errorHolder)
    }

    private fun showEmptyWithReset(msg: String) {
        errorHolder.removeAllViews()
        errorHolder.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
            addView(TextView(ctx).apply {
                text = msg
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 15f * config.textScale
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, ctx.dp(16))
            })
            addView(Button(ctx).apply {
                tag = "action:reset_filters"
                text = "Reset filters"
                setTextColor(Color.WHITE)
                textSize = 15f * config.textScale
                weight(700)
                isAllCaps = false
                stateListAnimator = null
                background = accentButtonBg(ctx)
                minimumHeight = ctx.dp(config.minTouchDp)
                setPadding(ctx.dp(28), ctx.dp(8), ctx.dp(28), ctx.dp(8))
                setOnClickListener { activeRef()?.let { applyCatalog(it) } }
            })
        })
        show(errorHolder)
    }

    override fun onBack(): Boolean {
        val open = DropdownRegistry.openIn(host) ?: return false
        open.close()
        return true
    }

    override fun scrollBy(dx: Int, dy: Int) {
        DropdownRegistry.openIn(host)?.let { if (it.scrollBy(dy)) return }
        if (abs(dx) > abs(dy)) {
            bar.scrollBy(dx, 0)
        } else {
            grid.scrollBy(0, dy)
            if (dy > 0) maybeLoadNextPage()
        }
    }

    override fun onHidden() {
        DropdownRegistry.closeAll(host)
    }

    override fun release() {
        DropdownRegistry.closeAll(host)
        scope.cancel()
    }

    companion object {
        private const val ALL = "All"

        private val RATING_OPTIONS = listOf(
            DropdownOption(ALL, "Any rating", "rating:All"),
            DropdownOption("8.5", "★ 8.5+", "rating:8.5"),
            DropdownOption("8.0", "★ 8.0+", "rating:8.0"),
            DropdownOption("7.5", "★ 7.5+", "rating:7.5"),
            DropdownOption("7.0", "★ 7.0+", "rating:7.0"),
            DropdownOption("6.0", "★ 6.0+", "rating:6.0"),
            DropdownOption("5.0", "★ 5.0+", "rating:5.0"),
        )
    }
}
