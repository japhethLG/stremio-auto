package io.github.stremioauto.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.data.LibraryItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Stremio's Library: a type dropdown and a sort dropdown over the saved titles. */
class LibraryPage(
    private val ctx: Context,
    private val navigator: Navigator,
) : Page {
    override val pageId: String = "library"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository

    private var all: List<LibraryItem> = emptyList()
    private var typeFilter = "all"
    private var sort = "recent"
    private var job: Job? = null

    private val host = FrameLayout(ctx)
    private val typeDropdown = Dropdown(ctx, config, host, "libtype") { opt ->
        typeFilter = opt.value
        render()
    }
    private val sortDropdown = Dropdown(ctx, config, host, "libsort") { opt ->
        sort = opt.value
        render()
    }

    private val bar = LinearLayout(ctx).apply {
        tag = "library:filters"
        orientation = LinearLayout.HORIZONTAL
        setPadding(ctx.dp(10), ctx.dp(if (config.isCar) 10 else 4), ctx.dp(10), ctx.dp(if (config.isCar) 8 else 10))
        val w = if (config.isCar) ctx.dp(200) else 0
        val wt = if (config.isCar) 0f else 1f
        addView(typeDropdown.button, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT, wt).apply {
            marginEnd = ctx.dp(12)
        })
        addView(sortDropdown.button, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT, wt))
    }

    private val gridManager = GridLayoutManager(ctx, 3)
    private val adapter = PosterGridAdapter(ctx, config, navigator.app.imageLoader, { repo.progress.isVideoWatched(it) }) { item ->
        navigator.openDetail(item.type, item.id, item.name, item.poster, item.imdbRating)
    }
    private val grid = RecyclerView(ctx).apply {
        tag = "library:grid"
        layoutManager = gridManager
        clipToPadding = false
        setPadding(ctx.dp(4), 0, ctx.dp(4), ctx.dp(24))
        itemAnimator = null
        addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val cols = gridColumns(ctx, config, v.width)
            if (v.width > 0 && gridManager.spanCount != cols) gridManager.spanCount = cols
        }
    }
    private val loading = makeLoadingView(ctx, "Loading library…").apply { visibility = View.GONE }
    private val empty = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(ctx.dp(32), ctx.dp(32), ctx.dp(32), ctx.dp(32))
        visibility = View.GONE
    }

    override val view: View = host.apply {
        tag = "page:library"
        background = appBackground(ctx)
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(FrameLayout(ctx).apply {
                addView(grid, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(empty, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    init {
        grid.adapter = adapter
        typeDropdown.setOptions(
            listOf(
                DropdownOption("all", "All", "libfilter:all"),
                DropdownOption("movie", "Movies", "libfilter:movie"),
                DropdownOption("series", "Series", "libfilter:series"),
            ),
            typeFilter,
        )
        sortDropdown.setOptions(
            listOf(
                DropdownOption("recent", "Recently added", "libsort:recent"),
                DropdownOption("az", "A-Z", "libsort:az"),
            ),
            sort,
        )
    }

    override fun onShown() {
        job?.cancel()
        job = scope.launch {
            if (all.isEmpty()) {
                loading.visibility = View.VISIBLE
                grid.visibility = View.GONE
                empty.visibility = View.GONE
            }
            all = try {
                repo.library()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            render()
        }
    }

    private fun render() {
        loading.visibility = View.GONE
        val filtered = all.filter { typeFilter == "all" || it.type.equals(typeFilter, ignoreCase = true) }
        val sorted = when (sort) {
            "az" -> filtered.sortedBy { it.name.ifBlank { it.id }.lowercase() }
            else -> filtered.sortedByDescending { it.mtime.orEmpty() }
        }
        adapter.items.clear()
        adapter.items.addAll(sorted.map { lib ->
            BoardCardItem(
                id = lib.id,
                type = lib.type,
                name = lib.name.ifBlank { lib.id },
                poster = lib.poster,
                imdbRating = repo.cachedRating(lib.id),
            )
        })
        adapter.notifyDataSetChanged()
        if (sorted.isEmpty()) {
            grid.visibility = View.GONE
            empty.removeAllViews()
            empty.addView(TextView(ctx).apply {
                text = if (all.isEmpty()) "Your library is empty" else "Nothing of this type in your library"
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 18f * config.textScale
                weight(700)
                gravity = Gravity.CENTER
            })
            if (all.isEmpty()) {
                empty.addView(TextView(ctx).apply {
                    text = if (repo.hasLibraryItems() || navigator.app.account.isSignedIn) {
                        "Tap the bookmark on any movie or series to save it here."
                    } else {
                        "Tap the bookmark on any movie or series to save it here, or sign in to sync your Stremio library."
                    }
                    setTextColor(UiColors.TEXT_MUTED)
                    textSize = 14.5f * config.textScale
                    gravity = Gravity.CENTER
                    setPadding(0, ctx.dp(10), 0, 0)
                })
            }
            empty.visibility = View.VISIBLE
        } else {
            empty.visibility = View.GONE
            grid.visibility = View.VISIBLE
        }
    }

    override fun onBack(): Boolean {
        val open = DropdownRegistry.openIn(host) ?: return false
        open.close()
        return true
    }

    override fun scrollBy(dx: Int, dy: Int) {
        DropdownRegistry.openIn(host)?.let { if (it.scrollBy(dy)) return }
        grid.scrollBy(0, dy)
    }

    override fun onHidden() {
        DropdownRegistry.closeAll(host)
    }

    override fun release() {
        DropdownRegistry.closeAll(host)
        scope.cancel()
    }
}
