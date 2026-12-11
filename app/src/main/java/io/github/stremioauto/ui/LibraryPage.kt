package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
import io.github.stremioauto.data.LibraryItem
import io.github.stremioauto.offline.DownloadRecord
import io.github.stremioauto.offline.DownloadStatus
import io.github.stremioauto.offline.formatBytesShort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Stremio's Library + Offline Downloads (segmented toggle at top for both Phone and Android Auto).
 */
class LibraryPage(
    private val ctx: Context,
    private val navigator: Navigator,
    initialSection: String? = null,
) : Page {
    override val pageId: String = "library"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val downloads = navigator.app.downloads

    private var activeSection = if (initialSection == SECTION_DOWNLOADS) SECTION_DOWNLOADS else SECTION_LIBRARY
    private var all: List<LibraryItem> = emptyList()
    private var downloadItems: List<DownloadRecord> = emptyList()
    private var typeFilter = "all"
    private var sort = "recent"
    private var job: Job? = null

    private val host = FrameLayout(ctx)
    private val typeDropdown = Dropdown(ctx, config, host, "libtype") { opt ->
        typeFilter = opt.value
        renderLibrary()
    }
    private val sortDropdown = Dropdown(ctx, config, host, "libsort") { opt ->
        sort = opt.value
        renderLibrary()
    }

    // Top segmented switch: Library | Downloads
    private val libraryTabBtn = makeSegmentTab("Library", "library:tab_library") {
        activeSection = SECTION_LIBRARY
        updateSectionVisibility()
    }
    private val downloadsTabBtn = makeSegmentTab("Downloads", "library:tab_downloads") {
        activeSection = SECTION_DOWNLOADS
        updateSectionVisibility()
    }
    private val segmentBar = LinearLayout(ctx).apply {
        tag = "library:segments"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(ctx.dp(10), ctx.dp(if (config.isCar) 8 else 6), ctx.dp(10), ctx.dp(6))
        val pillContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(UiColors.SURFACE_ELEVATED, 22, ctx, strokeColor = UiColors.BORDER_SUBTLE, strokeDp = 1)
            setPadding(ctx.dp(4), ctx.dp(4), ctx.dp(4), ctx.dp(4))
            addView(libraryTabBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(downloadsTabBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val barWidth = if (config.isCar) ctx.dp(340) else LinearLayout.LayoutParams.MATCH_PARENT
        addView(pillContainer, LinearLayout.LayoutParams(barWidth, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    // --- Library content ---
    private val bar = LinearLayout(ctx).apply {
        tag = "library:filters"
        orientation = LinearLayout.HORIZONTAL
        setPadding(ctx.dp(10), ctx.dp(if (config.isCar) 6 else 4), ctx.dp(10), ctx.dp(if (config.isCar) 8 else 10))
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
    private val libraryContent = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(FrameLayout(ctx).apply {
            addView(grid, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(empty, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    // --- Downloads content ---
    private val storageSummaryTv = TextView(ctx).apply {
        tag = "downloads:storage_summary"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = (if (config.isCar) 12.5f else 13f) * config.textScale
        weight(600)
    }
    private val clearWatchedBtn = TextView(ctx).apply {
        tag = "downloads:clear_watched"
        text = "Clear watched"
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = (if (config.isCar) 12.5f else 13f) * config.textScale
        weight(700)
        background = pressableBg(roundedBg(UiColors.SURFACE_ELEVATED, 12, ctx), 12, ctx)
        setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
        visibility = View.GONE
        setOnClickListener {
            downloads.clearWatched()
            renderDownloads()
        }
    }
    private val downloadsAdapter = DownloadsAdapter()
    private val downloadsList = RecyclerView(ctx).apply {
        tag = "downloads:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        itemAnimator = null
        setPadding(ctx.dp(12), ctx.dp(4), ctx.dp(12), ctx.dp(24))
    }
    private val downloadsEmpty = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(ctx.dp(32), ctx.dp(32), ctx.dp(32), ctx.dp(32))
        visibility = View.GONE
        addView(TextView(ctx).apply {
            text = "No offline downloads yet"
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 18f * config.textScale
            weight(700)
            gravity = Gravity.CENTER
        })
        addView(TextView(ctx).apply {
            text = "Tap the download icon on any stream or inside the video player to watch offline."
            setTextColor(UiColors.TEXT_MUTED)
            textSize = 14f * config.textScale
            gravity = Gravity.CENTER
            setPadding(0, ctx.dp(10), 0, 0)
        })
    }
    private val downloadsContainer = LinearLayout(ctx).apply {
        tag = "downloads:container"
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(14), ctx.dp(8))
            addView(storageSummaryTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(clearWatchedBtn)
        })
        addView(FrameLayout(ctx).apply {
            addView(downloadsList, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(downloadsEmpty, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val downloadsListener: () -> Unit = {
        renderDownloads()
        updateSegmentLabels()
    }

    override val view: View = host.apply {
        tag = "page:library"
        background = appBackground(ctx)
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(segmentBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(FrameLayout(ctx).apply {
                addView(libraryContent, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                addView(downloadsContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    init {
        grid.adapter = adapter
        downloadsList.adapter = downloadsAdapter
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
        downloads.addListener(downloadsListener)
        updateSectionVisibility()
    }

    fun selectDownloadsTab() {
        activeSection = SECTION_DOWNLOADS
        updateSectionVisibility()
    }

    override fun onShown() {
        renderDownloads()
        updateSectionVisibility()
        job?.cancel()
        job = scope.launch {
            if (all.isEmpty() && activeSection == SECTION_LIBRARY) {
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
            renderLibrary()
        }
    }

    private fun updateSectionVisibility() {
        val showDl = activeSection == SECTION_DOWNLOADS
        libraryContent.visibility = if (showDl) View.GONE else View.VISIBLE
        downloadsContainer.visibility = if (showDl) View.VISIBLE else View.GONE
        updateSegmentLabels()
        if (showDl) {
            DropdownRegistry.closeAll(host)
            renderDownloads()
        }
    }

    private fun updateSegmentLabels() {
        val count = downloads.all().size
        downloadsTabBtn.text = if (count > 0) "Downloads ($count)" else "Downloads"
        val showDl = activeSection == SECTION_DOWNLOADS
        styleSegmentTab(libraryTabBtn, selected = !showDl)
        styleSegmentTab(downloadsTabBtn, selected = showDl)
    }

    private fun makeSegmentTab(label: String, tagName: String, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            tag = tagName
            contentDescription = label
            text = label
            textSize = (if (config.isCar) 13.5f else 14f) * config.textScale
            gravity = Gravity.CENTER
            includeFontPadding = false
            setSingleLine(true)
            minimumHeight = ctx.dp(38)
            setPadding(ctx.dp(14), ctx.dp(6), ctx.dp(14), ctx.dp(6))
            setOnClickListener { onClick() }
        }

    private fun styleSegmentTab(tv: TextView, selected: Boolean) {
        tv.setTextColor(if (selected) Color.WHITE else UiColors.TEXT_SECONDARY)
        tv.weight(if (selected) 700 else 600)
        tv.background = if (selected) roundedBg(UiColors.ACCENT, 18, ctx) else null
    }

    private fun renderLibrary() {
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

    private fun renderDownloads() {
        downloadItems = downloads.all()
        val used = formatBytesShort(downloads.usedSpaceBytes())
        val free = formatBytesShort(downloads.availableSpaceBytes())
        storageSummaryTv.text = "$used used · $free free"
        val hasWatched = downloadItems.any { it.status == DownloadStatus.COMPLETED && repo.progress.isVideoWatched(it.videoId) }
        clearWatchedBtn.visibility = if (hasWatched) View.VISIBLE else View.GONE

        downloadsAdapter.notifyDataSetChanged()
        if (downloadItems.isEmpty()) {
            downloadsList.visibility = View.GONE
            downloadsEmpty.visibility = View.VISIBLE
        } else {
            downloadsEmpty.visibility = View.GONE
            downloadsList.visibility = View.VISIBLE
        }
    }

    private fun playRecord(rec: DownloadRecord) {
        val resumeMs = repo.progress.resumePositionMs(rec.videoId, rec.streamJson)
        config.onStream(rec.toPlayRequest(startPositionMs = resumeMs))
    }

    private inner class DownloadsAdapter : RecyclerView.Adapter<DownloadsAdapter.VH>() {
        override fun getItemCount(): Int = downloadItems.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val poster = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundedBg(UiColors.PLACEHOLDER, 10, ctx)
                clipToOutline = true
            }
            val title = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = (if (config.isCar) 14.5f else 15.5f) * config.textScale
                weight(700)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            val metaTv = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = (if (config.isCar) 12f else 12.5f) * config.textScale
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val statusTv = TextView(ctx).apply {
                setTextColor(UiColors.BADGE_CYAN_TEXT)
                textSize = (if (config.isCar) 11.5f else 12f) * config.textScale
                weight(600)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                visibility = View.GONE
            }
            val actionBtn = TextView(ctx).apply {
                setTextColor(Color.WHITE)
                textSize = 12f * config.textScale
                weight(700)
                background = pressableBg(roundedBg(UiColors.ACCENT, 12, ctx), 12, ctx)
                setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
            }
            val toggleBtn = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 12f * config.textScale
                weight(600)
                background = pressableBg(roundedBg(UiColors.SURFACE_ALT, 12, ctx), 12, ctx)
                setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))
            }
            val deleteBtn = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_delete)
                setColorFilter(UiColors.TEXT_MUTED)
                background = pressableBg(roundedBg(Color.TRANSPARENT, 18, ctx), 18, ctx)
                minimumWidth = ctx.dp(40)
                minimumHeight = ctx.dp(40)
                setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            }
            val btnRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ctx.dp(6), 0, 0)
                addView(actionBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(8)
                })
                addView(toggleBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = ctx.dp(8)
                })
                addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
                addView(deleteBtn, LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)))
            }
            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(12), 0, 0, 0)
                addView(title)
                addView(metaTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(2)
                })
                addView(statusTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = ctx.dp(3)
                })
                addView(progressBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(6)).apply {
                    topMargin = ctx.dp(4)
                })
                addView(btnRow)
            }
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg(ctx, 14)
                setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(10), ctx.dp(10))
                val pw = ctx.dp(if (config.isCar) 58 else 64)
                val ph = (pw * 1.45f).toInt()
                addView(poster, LinearLayout.LayoutParams(pw, ph))
                addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = ctx.dp(10)
                }
            }
            return VH(root, poster, title, metaTv, statusTv, progressBar, actionBtn, toggleBtn, deleteBtn)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val rec = downloadItems[position]
            holder.root.tag = "download:row:${rec.id}"
            val posterUri = rec.posterPath?.let { "file://$it" } ?: rec.remotePoster
            loadPoster(holder.poster, posterUri, navigator.app.imageLoader)

            val heading = listOfNotNull(rec.name, rec.episodeLabel).joinToString(" · ")
            holder.title.text = heading

            val sizeText = if (rec.totalBytes > 0L) formatBytesShort(rec.totalBytes) else ""
            val subTag = if (rec.subtitles.isNotEmpty()) "CC" else null
            holder.metaTv.text = listOfNotNull(
                rec.badgeSummary.takeIf { it.isNotBlank() },
                sizeText.takeIf { it.isNotBlank() && !rec.badgeSummary.contains(it, ignoreCase = true) },
                subTag,
            ).joinToString(" · ").ifBlank { rec.addonName }

            holder.deleteBtn.tag = "download:delete:${rec.id}"
            holder.deleteBtn.contentDescription = "Delete ${rec.name}"
            holder.deleteBtn.setOnClickListener { downloads.delete(rec.id) }

            when (rec.status) {
                DownloadStatus.COMPLETED -> {
                    holder.progressBar.visibility = View.GONE
                    holder.statusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
                    holder.statusTv.text = "Ready offline · ${formatBytesShort(rec.totalBytes)}"
                    holder.actionBtn.tag = "download:play:${rec.id}"
                    holder.actionBtn.text = "Play Offline"
                    holder.actionBtn.visibility = View.VISIBLE
                    holder.actionBtn.setOnClickListener { playRecord(rec) }
                    holder.toggleBtn.visibility = View.GONE
                    holder.root.setOnClickListener { playRecord(rec) }
                }
                DownloadStatus.LINK_EXPIRED -> {
                    holder.progressBar.visibility = View.VISIBLE
                    holder.progressBar.progress = rec.progressPercent
                    holder.statusTv.setTextColor(UiColors.WARNING_TEXT)
                    holder.statusTv.text = rec.errorMessage ?: "Link expired (${rec.progressPercent}%)"
                    holder.actionBtn.tag = "download:refresh:${rec.id}"
                    holder.actionBtn.text = "Refresh & Resume"
                    holder.actionBtn.visibility = View.VISIBLE
                    holder.actionBtn.setOnClickListener { downloads.refreshAndResume(rec.id) }
                    holder.toggleBtn.visibility = View.GONE
                    holder.root.setOnClickListener { downloads.refreshAndResume(rec.id) }
                }
                else -> {
                    holder.progressBar.visibility = View.VISIBLE
                    holder.progressBar.progress = rec.progressPercent
                    val speedStr = if (rec.speedBytesPerSec > 0L) " · ${formatBytesShort(rec.speedBytesPerSec)}/s" else ""
                    val statusLabel = when (rec.status) {
                        DownloadStatus.DOWNLOADING -> "Downloading ${rec.progressPercent}%$speedStr"
                        DownloadStatus.PREPARING -> "Preparing…"
                        DownloadStatus.QUEUED -> "Queued (${rec.progressPercent}%)"
                        DownloadStatus.WAITING_FOR_WIFI -> "Waiting for Wi-Fi (${rec.progressPercent}%)"
                        DownloadStatus.PAUSED -> rec.errorMessage ?: "Paused (${rec.progressPercent}%)"
                        DownloadStatus.STALLED -> rec.errorMessage ?: "Stalled (${rec.progressPercent}%)"
                        DownloadStatus.FAILED -> rec.errorMessage ?: "Failed"
                        DownloadStatus.COMPLETED, DownloadStatus.LINK_EXPIRED -> "${rec.progressPercent}%"
                    }
                    holder.statusTv.setTextColor(
                        if (rec.status == DownloadStatus.FAILED || rec.status == DownloadStatus.STALLED) UiColors.WARNING_TEXT
                        else UiColors.BADGE_CYAN_TEXT,
                    )
                    holder.statusTv.text = statusLabel

                    // Watch while downloading!
                    holder.actionBtn.tag = "download:watch:${rec.id}"
                    holder.actionBtn.text = "Watch Now"
                    holder.actionBtn.visibility = if (rec.status != DownloadStatus.FAILED) View.VISIBLE else View.GONE
                    holder.actionBtn.setOnClickListener { playRecord(rec) }

                    val isPaused = rec.status == DownloadStatus.PAUSED ||
                        rec.status == DownloadStatus.WAITING_FOR_WIFI ||
                        rec.status == DownloadStatus.STALLED ||
                        rec.status == DownloadStatus.FAILED
                    holder.toggleBtn.tag = "download:toggle:${rec.id}"
                    holder.toggleBtn.text = if (isPaused) "Resume" else "Pause"
                    holder.toggleBtn.visibility = View.VISIBLE
                    holder.toggleBtn.setOnClickListener {
                        if (isPaused) downloads.resume(rec.id, allowCellular = true)
                        else downloads.pause(rec.id)
                    }
                    holder.root.setOnClickListener {
                        if (rec.status != DownloadStatus.FAILED) playRecord(rec)
                    }
                }
            }
        }

        inner class VH(
            val root: LinearLayout,
            val poster: ImageView,
            val title: TextView,
            val metaTv: TextView,
            val statusTv: TextView,
            val progressBar: ProgressBar,
            val actionBtn: TextView,
            val toggleBtn: TextView,
            val deleteBtn: ImageButton,
        ) : RecyclerView.ViewHolder(root)
    }

    override fun onBack(): Boolean {
        val open = DropdownRegistry.openIn(host) ?: return false
        open.close()
        return true
    }

    override fun scrollBy(dx: Int, dy: Int) {
        DropdownRegistry.openIn(host)?.let { if (it.scrollBy(dy)) return }
        if (activeSection == SECTION_DOWNLOADS) downloadsList.scrollBy(0, dy)
        else grid.scrollBy(0, dy)
    }

    override fun onHidden() {
        DropdownRegistry.closeAll(host)
    }

    override fun release() {
        DropdownRegistry.closeAll(host)
        downloads.removeListener(downloadsListener)
        scope.cancel()
    }

    companion object {
        const val SECTION_LIBRARY = "library"
        const val SECTION_DOWNLOADS = "downloads"
    }
}
