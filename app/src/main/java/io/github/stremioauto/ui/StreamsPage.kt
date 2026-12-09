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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.data.AddonStreams
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import io.github.stremioauto.data.StreamBadgeKind
import io.github.stremioauto.data.StreamBadgeParser
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.Video
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

class StreamsPage(
    private val ctx: Context,
    private val navigator: Navigator,
    private val meta: MetaDetail,
    private val video: Video?,
) : Page {
    override val pageId: String = "streams"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val repo = navigator.app.repository
    private val imageLoader = navigator.app.imageLoader

    private val videoId: String = meta.streamVideoId(video)
    private val alternateVideoIds: List<String> = meta.fallbackStreamVideoIds(videoId)
    private val episodeLabel: String? = video?.fullLabel()

    private sealed class Row {
        data class Header(val title: String, val tagId: String) : Row()
        data class Entry(
            val stream: StreamItem,
            val addonName: String,
            val addonId: String?,
            val index: Int,
            val isLastPlayed: Boolean = false,
            val serverReachable: Boolean = true,
        ) : Row()
    }

    private data class AddonFilterTab(
        val id: String,
        val label: String,
    )

    private var loadedGroups: List<AddonStreams> = emptyList()
    private var serverReachable: Boolean = true
    private var filterTabs: List<AddonFilterTab> = emptyList()
    private var selectedAddonFilter: String = FILTER_ALL
    private var lastErrors: List<Pair<String, String>> = emptyList()
    private var queriedAddonCount: Int = 0
    private val rows = mutableListOf<Row>()
    private var job: Job? = null

    private val posterThumb = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = roundedBg(UiColors.PLACEHOLDER, 6, ctx)
        clipToOutline = true
    }

    private val titleView = TextView(ctx).apply {
        tag = "streams:title"
        text = buildString {
            append(meta.name.ifBlank { meta.id })
            if (!episodeLabel.isNullOrBlank()) append(" · ").append(episodeLabel)
        }
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 15f * config.textScale
        setTypeface(null, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val countBadge = pillBadge(ctx, "", UiColors.BADGE_VIOLET_BG, UiColors.BADGE_VIOLET_TEXT, textSizeSp = 10.5f * config.textScale).apply {
        visibility = View.GONE
    }

    private val addonFiltersView = RecyclerView(ctx).apply {
        tag = "streams:addon_filters"
        contentDescription = "Filter streams by addon"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(0), ctx.dp(12), ctx.dp(8))
        visibility = View.GONE
    }

    private val headerContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(UiColors.SURFACE)
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
            addView(posterThumb, LinearLayout.LayoutParams(ctx.dp(28), ctx.dp(40)))
            addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = ctx.dp(10)
                marginEnd = ctx.dp(8)
            })
            addView(countBadge)
        }
        addView(topBar)
        addView(addonFiltersView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(View(ctx).apply { setBackgroundColor(UiColors.BORDER) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)))
    }

    private val listView = RecyclerView(ctx).apply {
        tag = "streams:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(16))
    }

    private val loadingOverlay = makeLoadingView(ctx, "Finding streams…")
    private val emptyText = TextView(ctx).apply {
        text = "No streams found for this title"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 15f * config.textScale
        gravity = Gravity.CENTER
        visibility = View.GONE
    }
    private val errorHolder = FrameLayout(ctx).apply { visibility = View.GONE }

    private val contentFrame = FrameLayout(ctx).apply {
        addView(listView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(loadingOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(emptyText, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(errorHolder, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(UiColors.BG)
        tag = "page:streams"
        addView(headerContainer)
        addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val filterAdapter = FilterAdapter()
    private val adapter = Adapter()

    init {
        loadPoster(posterThumb, meta.poster, imageLoader)
        addonFiltersView.adapter = filterAdapter
        listView.adapter = adapter
        load()
    }

    override fun onShown() {
        if (loadedGroups.isEmpty() && job?.isActive != true) {
            load()
        }
    }

    private fun updateHeaderSummary(groups: List<AddonStreams>, pendingCount: Int) {
        val totalCount = groups.sumOf { it.streams.size }
        if (totalCount > 0) {
            val base = if (totalCount == 1) "1 stream" else "$totalCount streams"
            countBadge.text = if (pendingCount > 0) "$base · checking…" else base
            countBadge.visibility = View.VISIBLE
        } else {
            countBadge.visibility = View.GONE
        }

        if (groups.size >= 2) {
            filterTabs = listOf(AddonFilterTab(FILTER_ALL, "All ($totalCount)")) +
                groups.map { g -> AddonFilterTab(g.addon.manifest.id, "${g.addon.manifest.name} (${g.streams.size})") }
            if (selectedAddonFilter != FILTER_ALL && filterTabs.none { it.id == selectedAddonFilter }) {
                selectedAddonFilter = FILTER_ALL
            }
            addonFiltersView.visibility = View.VISIBLE
            filterAdapter.notifyDataSetChanged()
        } else {
            filterTabs = emptyList()
            selectedAddonFilter = FILTER_ALL
            addonFiltersView.visibility = View.GONE
        }
    }

    private fun load() {
        job?.cancel()
        loadedGroups = emptyList()
        lastErrors = emptyList()
        queriedAddonCount = 0
        serverReachable = true
        selectedAddonFilter = FILTER_ALL
        loadingOverlay.visibility = View.VISIBLE
        listView.visibility = View.GONE
        emptyText.visibility = View.GONE
        errorHolder.visibility = View.GONE

        job = scope.launch {
            var serverCheckStarted = false
            var serverCheckJob: Job? = null
            try {
                val finalResult = repo.streamsProgressive(meta.type, videoId, alternateVideoIds) { partial ->
                    queriedAddonCount = partial.queriedAddonCount
                    lastErrors = partial.errors
                    val hasTorrents = partial.groups.any { g -> g.streams.any { it.isTorrent } }
                    if (hasTorrents && !serverCheckStarted) {
                        serverCheckStarted = true
                        serverCheckJob = scope.launch {
                            serverReachable = repo.isStreamingServerReachable()
                            if (loadedGroups.isNotEmpty()) {
                                rebuildRows(resetScroll = false)
                            }
                        }
                    }
                    if (partial.groups.isNotEmpty()) {
                        val isFirst = loadedGroups.isEmpty()
                        loadedGroups = partial.groups
                        updateHeaderSummary(loadedGroups, partial.pendingAddonCount)
                        rebuildRows(resetScroll = isFirst)
                        loadingOverlay.visibility = View.GONE
                        emptyText.visibility = View.GONE
                        errorHolder.visibility = View.GONE
                        listView.visibility = View.VISIBLE
                    }
                }

                serverCheckJob?.join()
                queriedAddonCount = finalResult.queriedAddonCount
                lastErrors = finalResult.errors
                loadedGroups = finalResult.groups
                updateHeaderSummary(loadedGroups, pendingCount = 0)
                rebuildRows(resetScroll = false)

                loadingOverlay.visibility = View.GONE
                if (rows.isEmpty()) {
                    val message = when {
                        queriedAddonCount == 0 ->
                            "No stream addons installed for this title.\nInstall an addon (e.g. Torrentio) in the Addons tab."
                        lastErrors.isNotEmpty() ->
                            "No streams found.\n" + lastErrors.joinToString("\n") { (name, err) -> "$name: $err" }
                        else -> "No streams found for this title"
                    }
                    errorHolder.removeAllViews()
                    errorHolder.addView(makeErrorView(ctx, config, message) { load() })
                    errorHolder.visibility = View.VISIBLE
                } else {
                    listView.visibility = View.VISIBLE
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                loadingOverlay.visibility = View.GONE
                errorHolder.removeAllViews()
                errorHolder.addView(makeErrorView(ctx, config, t.message ?: "Failed to load streams") { load() })
                errorHolder.visibility = View.VISIBLE
            }
        }
    }

    private fun rebuildRows(resetScroll: Boolean = true) {
        rows.clear()
        if (selectedAddonFilter == FILTER_ALL) {
            val remembered = repo.progress.get(videoId)
            val rememberedStream = remembered?.streamJson?.let { StreamItem.fromRawJson(it) }
            if (rememberedStream != null) {
                rows.add(Row.Header("Last played", "last_played"))
                rows.add(
                    Row.Entry(
                        stream = rememberedStream,
                        addonName = remembered.addonName ?: "Saved stream",
                        addonId = null,
                        index = -1,
                        isLastPlayed = true,
                        serverReachable = serverReachable,
                    ),
                )
            }
        }

        var globalIndex = 0
        for (group in loadedGroups) {
            val includeGroup = selectedAddonFilter == FILTER_ALL || group.addon.manifest.id == selectedAddonFilter
            if (includeGroup) {
                rows.add(Row.Header(group.addon.manifest.name, "addon_header:${group.addon.manifest.id}"))
            }
            for (stream in group.streams) {
                val idx = globalIndex++
                if (includeGroup) {
                    rows.add(
                        Row.Entry(
                            stream = stream,
                            addonName = group.addon.manifest.name,
                            addonId = group.addon.manifest.id,
                            index = idx,
                            serverReachable = serverReachable,
                        ),
                    )
                }
            }
        }
        adapter.notifyDataSetChanged()
        if (resetScroll) listView.scrollToPosition(0)
    }

    private fun pickStream(entry: Row.Entry) {
        val raw = entry.stream.rawJsonString()
        val resumeMs = repo.progress.resumePositionMs(videoId, raw)
        val seriesVideos = if (meta.videos.isNotEmpty()) {
            meta.orderedVideos().map { SeriesVideoRef(it.id, it.fullLabel()) }
        } else {
            emptyList()
        }
        if (entry.stream.isTorrent && !entry.serverReachable) {
            navigator.app.settings.torrentServerWarned = true
        }
        config.onStream(
            PlayRequest(
                metaId = meta.id,
                type = meta.type,
                videoId = videoId,
                name = meta.name.ifBlank { meta.id },
                poster = meta.poster,
                episodeLabel = episodeLabel,
                streamJson = raw,
                addonName = entry.addonName,
                addonId = entry.addonId,
                startPositionMs = resumeMs,
                seriesVideos = seriesVideos,
            ),
        )
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy) && addonFiltersView.visibility == View.VISIBLE) {
            addonFiltersView.scrollBy(dx, 0)
        } else {
            listView.scrollBy(0, dy)
        }
    }

    override fun release() {
        scope.cancel()
    }

    private inner class FilterAdapter : RecyclerView.Adapter<FilterVH>() {
        override fun getItemCount(): Int = filterTabs.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FilterVH {
            val tv = TextView(ctx).apply {
                textSize = 11f * config.textScale
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 30 else 28)
                setPadding(ctx.dp(11), ctx.dp(4), ctx.dp(11), ctx.dp(4))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = ctx.dp(6) }
            }
            return FilterVH(tv)
        }

        override fun onBindViewHolder(holder: FilterVH, position: Int) {
            val tab = filterTabs[position]
            val selected = tab.id == selectedAddonFilter
            holder.tv.text = tab.label
            holder.tv.tag = "streams_filter:${tab.id}"
            holder.tv.contentDescription = tab.label
            holder.tv.setTextColor(if (selected) Color.WHITE else UiColors.TEXT_SECONDARY)
            holder.tv.background = if (selected) {
                accentButtonBg(ctx, 16)
            } else {
                roundedBg(UiColors.SURFACE_ELEVATED, 16, ctx, strokeColor = UiColors.BORDER, strokeDp = 1)
            }
            holder.tv.setOnClickListener {
                if (selectedAddonFilter == tab.id) return@setOnClickListener
                selectedAddonFilter = tab.id
                notifyDataSetChanged()
                rebuildRows()
            }
        }
    }

    private class FilterVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size
        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.Entry -> 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = TextView(ctx).apply {
                    setTextColor(UiColors.ACCENT_LIGHT)
                    textSize = 12.5f * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    setPadding(ctx.dp(4), ctx.dp(8), ctx.dp(4), ctx.dp(4))
                }
                HeaderVH(tv)
            } else {
                val root = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = cardBg(ctx, radiusDp = 10)
                    minimumHeight = ctx.dp(config.minTouchDp)
                    setPadding(ctx.dp(0), ctx.dp(0), ctx.dp(10), ctx.dp(0))
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = ctx.dp(5) }
                }
                val accentBar = View(ctx).apply {
                    background = roundedBg(UiColors.ACCENT, 2, ctx)
                }
                val inner = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(0), ctx.dp(6))
                }
                val topLine = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val nameTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 13f * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val pillsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(ctx.dp(6), 0, 0, 0)
                }
                val badgeTv = TextView(ctx).apply {
                    textSize = 9.5f * config.textScale
                    typeface = Typeface.DEFAULT_BOLD
                    includeFontPadding = false
                    setPadding(ctx.dp(7), ctx.dp(3), ctx.dp(7), ctx.dp(3))
                    visibility = View.GONE
                }
                topLine.addView(nameTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                topLine.addView(pillsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                topLine.addView(badgeTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(5)
                })

                val detailTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 11f * config.textScale
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ctx.dp(2), 0, 0)
                }

                inner.addView(topLine)
                inner.addView(detailTv)

                root.addView(accentBar, LinearLayout.LayoutParams(ctx.dp(4), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    topMargin = ctx.dp(6)
                    bottomMargin = ctx.dp(6)
                    marginStart = ctx.dp(4)
                })
                root.addView(inner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                EntryVH(root, accentBar, nameTv, detailTv, badgeTv, pillsRow)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> {
                    val vh = holder as HeaderVH
                    vh.tv.text = row.title
                    vh.tv.tag = row.tagId
                    vh.tv.contentDescription = row.title
                }
                is Row.Entry -> {
                    val vh = holder as EntryVH
                    vh.root.tag = if (row.isLastPlayed) "stream:last_played" else "stream:${row.index}"
                    vh.root.contentDescription = "${row.stream.displayName} ${row.stream.displayDetail}".trim()
                    vh.nameTv.text = row.stream.displayName
                    val detail = row.stream.displayDetail
                    vh.detailTv.text = detail
                    vh.detailTv.visibility = if (detail.isBlank()) View.GONE else View.VISIBLE

                    val barColor = when {
                        row.stream.isTorrent && !row.serverReachable -> UiColors.BADGE_AMBER_TEXT
                        row.stream.isTorrent -> UiColors.BADGE_CYAN_TEXT
                        row.isLastPlayed -> UiColors.ACCENT_LIGHT
                        else -> UiColors.BADGE_GREEN_TEXT
                    }
                    vh.accentBar.background = roundedBg(barColor, 2, ctx)

                    if (row.stream.isTorrent) {
                        vh.badgeTv.visibility = View.VISIBLE
                        vh.badgeTv.tag = "torrent_badge:${row.index}"
                        if (row.serverReachable) {
                            vh.badgeTv.text = "P2P · Built-in"
                            vh.badgeTv.setTextColor(UiColors.BADGE_CYAN_TEXT)
                            vh.badgeTv.background = roundedBg(UiColors.BADGE_CYAN_BG, 8, ctx)
                            vh.root.alpha = 1.0f
                        } else {
                            vh.badgeTv.text = "Needs streaming server"
                            vh.badgeTv.setTextColor(UiColors.WARNING_TEXT)
                            vh.badgeTv.background = roundedBg(UiColors.WARNING_BG, 8, ctx)
                            vh.root.alpha = 0.55f
                        }
                    } else {
                        vh.badgeTv.visibility = View.GONE
                        vh.badgeTv.tag = null
                        vh.root.alpha = 1.0f
                    }

                    vh.pillsRow.removeAllViews()
                    val parsed = StreamBadgeParser.parse(row.stream, row.serverReachable)
                        .filterNot { row.stream.isTorrent && (it.kind == StreamBadgeKind.SOURCE || it.kind == StreamBadgeKind.WARNING) }
                    if (parsed.isNotEmpty()) {
                        vh.pillsRow.visibility = View.VISIBLE
                        parsed.forEach { badge ->
                            val (bg, fg) = when (badge.kind) {
                                StreamBadgeKind.RESOLUTION -> if (badge.label == "4K") {
                                    UiColors.BADGE_GOLD_BG to UiColors.BADGE_GOLD_TEXT
                                } else {
                                    UiColors.BADGE_CYAN_BG to UiColors.BADGE_CYAN_TEXT
                                }
                                StreamBadgeKind.HDR -> UiColors.BADGE_CYAN_BG to UiColors.BADGE_CYAN_TEXT
                                StreamBadgeKind.CODEC, StreamBadgeKind.AUDIO -> UiColors.BADGE_VIOLET_BG to UiColors.BADGE_VIOLET_TEXT
                                StreamBadgeKind.SIZE, StreamBadgeKind.SEEDERS -> UiColors.BADGE_AMBER_BG to UiColors.BADGE_AMBER_TEXT
                                StreamBadgeKind.SOURCE -> UiColors.BADGE_GREEN_BG to UiColors.BADGE_GREEN_TEXT
                                StreamBadgeKind.WARNING -> UiColors.WARNING_BG to UiColors.WARNING_TEXT
                            }
                            val tv = pillBadge(ctx, badge.label, bg, fg, textSizeSp = 9.5f * config.textScale)
                            vh.pillsRow.addView(
                                tv,
                                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                    marginEnd = ctx.dp(5)
                                },
                            )
                        }
                    } else {
                        vh.pillsRow.visibility = View.GONE
                    }

                    vh.root.setOnClickListener { pickStream(row) }
                }
            }
        }
    }

    private class HeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
    private class EntryVH(
        val root: LinearLayout,
        val accentBar: View,
        val nameTv: TextView,
        val detailTv: TextView,
        val badgeTv: TextView,
        val pillsRow: LinearLayout,
    ) : RecyclerView.ViewHolder(root)

    companion object {
        private const val FILTER_ALL = "all"
    }
}
