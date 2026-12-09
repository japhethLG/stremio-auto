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
import io.github.stremioauto.R
import io.github.stremioauto.data.AddonStreams
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.ParsedStreamCard
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
import io.github.stremioauto.data.StreamBadgeParser
import io.github.stremioauto.data.StreamItem
import io.github.stremioauto.data.StreamSortMode
import io.github.stremioauto.data.Video
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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
        data class Header(val title: String, val tagId: String, val count: Int? = null) : Row()
        data class Entry(
            val stream: StreamItem,
            val addonName: String,
            val addonId: String?,
            val index: Int,
            val parsed: ParsedStreamCard,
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
    private var selectedSortMode: StreamSortMode = StreamSortMode.DEFAULT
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
        text = meta.name.ifBlank { meta.id }
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = (if (config.isCar) 14f else 15.5f) * config.textScale
        setTypeface(null, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    private val episodeSubView = TextView(ctx).apply {
        text = episodeLabel.orEmpty()
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 11.5f * config.textScale
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(0, ctx.dp(2), 0, 0)
        visibility = if (episodeLabel.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private val countBadge = pillBadge(
        ctx = ctx,
        label = "",
        bgColor = UiColors.BADGE_VIOLET_BG,
        textColor = UiColors.BADGE_VIOLET_TEXT,
        textSizeSp = 10f * config.textScale,
        radiusDp = 10,
        padHDp = 8,
        padVDp = 3,
    ).apply {
        visibility = View.GONE
    }

    // Compact sort cycle pill shown inline in the Car topBar to preserve 800x480 vertical budget
    private val carSortCycleBtn = TextView(ctx).apply {
        tag = "streams:sort_cycle"
        contentDescription = "Sort streams"
        text = "Sort: ${selectedSortMode.label}"
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 10.5f * config.textScale
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        setSingleLine(true)
        gravity = Gravity.CENTER
        background = pressableBg(
            roundedBg(UiColors.SURFACE_ELEVATED, 12, ctx, strokeColor = UiColors.BORDER, strokeDp = 1),
            12,
            ctx,
        )
        setPadding(ctx.dp(10), ctx.dp(5), ctx.dp(10), ctx.dp(5))
        visibility = View.GONE
        setOnClickListener {
            val all = StreamSortMode.entries
            selectedSortMode = all[(all.indexOf(selectedSortMode) + 1) % all.size]
            text = "Sort: ${selectedSortMode.label}"
            rebuildRows()
        }
    }

    private val addonFiltersView = RecyclerView(ctx).apply {
        tag = "streams:addon_filters"
        contentDescription = "Filter streams by addon"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(0), ctx.dp(12), ctx.dp(if (config.isCar) 6 else 6))
        visibility = View.GONE
    }

    // Dedicated sort bar shown on Phone portrait beneath addon filters
    private val sortBarView = RecyclerView(ctx).apply {
        tag = "streams:sort_bar"
        contentDescription = "Sort streams"
        layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(0), ctx.dp(12), ctx.dp(8))
        visibility = View.GONE
    }

    private val headerContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(0xCC121022.toInt())
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val vPad = if (config.isCar) 6 else 10
            setPadding(ctx.dp(14), ctx.dp(vPad), ctx.dp(14), ctx.dp(vPad))
            val thumbW = ctx.dp(if (config.isCar) 24 else 32)
            val thumbH = ctx.dp(if (config.isCar) 34 else 46)
            addView(posterThumb, LinearLayout.LayoutParams(thumbW, thumbH))
            addView(
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(titleView)
                    addView(episodeSubView)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = ctx.dp(10)
                    marginEnd = ctx.dp(8)
                },
            )
            if (config.isCar) {
                addView(
                    carSortCycleBtn,
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = ctx.dp(6)
                    },
                )
            }
            addView(countBadge)
        }
        addView(topBar)
        addView(addonFiltersView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        if (!config.isCar) {
            addView(sortBarView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addView(View(ctx).apply { setBackgroundColor(UiColors.BORDER_SUBTLE) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)))
    }

    private val listView = RecyclerView(ctx).apply {
        tag = "streams:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(if (config.isCar) 4 else 8), ctx.dp(12), ctx.dp(20))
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
        background = appBackground(ctx)
        tag = "page:streams"
        addView(headerContainer)
        addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val filterAdapter = FilterAdapter()
    private val sortAdapter = SortAdapter()
    private val adapter = Adapter()

    init {
        loadPoster(posterThumb, meta.poster, imageLoader)
        addonFiltersView.adapter = filterAdapter
        sortBarView.adapter = sortAdapter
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
            if (config.isCar) {
                carSortCycleBtn.visibility = if (totalCount > 1) View.VISIBLE else View.GONE
            } else {
                val wantVisible = if (totalCount > 1) View.VISIBLE else View.GONE
                val changed = sortBarView.visibility != wantVisible
                sortBarView.visibility = wantVisible
                if (changed && wantVisible == View.VISIBLE) {
                    sortAdapter.notifyDataSetChanged()
                }
            }
        } else {
            countBadge.visibility = View.GONE
            carSortCycleBtn.visibility = View.GONE
            sortBarView.visibility = View.GONE
        }

        if (groups.size >= 2) {
            val newTabs = listOf(AddonFilterTab(FILTER_ALL, "All ($totalCount)")) +
                groups.map { g -> AddonFilterTab(g.addon.manifest.id, "${g.addon.manifest.name} (${g.streams.size})") }
            if (newTabs != filterTabs || addonFiltersView.visibility != View.VISIBLE) {
                filterTabs = newTabs
                if (selectedAddonFilter != FILTER_ALL && filterTabs.none { it.id == selectedAddonFilter }) {
                    selectedAddonFilter = FILTER_ALL
                }
                addonFiltersView.visibility = View.VISIBLE
                filterAdapter.notifyDataSetChanged()
            }
        } else if (filterTabs.isNotEmpty() || addonFiltersView.visibility != View.GONE) {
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
        selectedSortMode = StreamSortMode.DEFAULT
        carSortCycleBtn.text = "Sort: ${selectedSortMode.label}"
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
                val rememberedAddon = remembered.addonName ?: "Saved stream"
                rows.add(Row.Header("Last played", "last_played"))
                rows.add(
                    Row.Entry(
                        stream = rememberedStream,
                        addonName = rememberedAddon,
                        addonId = null,
                        index = -1,
                        parsed = StreamBadgeParser.parseCard(rememberedStream, rememberedAddon, serverReachable),
                        isLastPlayed = true,
                        serverReachable = serverReachable,
                    ),
                )
            }
        }

        if (selectedSortMode == StreamSortMode.DEFAULT) {
            var globalIndex = 0
            for (group in loadedGroups) {
                val includeGroup = selectedAddonFilter == FILTER_ALL || group.addon.manifest.id == selectedAddonFilter
                if (includeGroup) {
                    rows.add(
                        Row.Header(
                            title = group.addon.manifest.name,
                            tagId = "addon_header:${group.addon.manifest.id}",
                            count = group.streams.size,
                        ),
                    )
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
                                parsed = StreamBadgeParser.parseCard(stream, group.addon.manifest.name, serverReachable),
                                serverReachable = serverReachable,
                            ),
                        )
                    }
                }
            }
        } else {
            val allEntries = mutableListOf<Row.Entry>()
            var globalIndex = 0
            for (group in loadedGroups) {
                val includeGroup = selectedAddonFilter == FILTER_ALL || group.addon.manifest.id == selectedAddonFilter
                for (stream in group.streams) {
                    val idx = globalIndex++
                    if (includeGroup) {
                        allEntries.add(
                            Row.Entry(
                                stream = stream,
                                addonName = group.addon.manifest.name,
                                addonId = group.addon.manifest.id,
                                index = idx,
                                parsed = StreamBadgeParser.parseCard(stream, group.addon.manifest.name, serverReachable),
                                serverReachable = serverReachable,
                            ),
                        )
                    }
                }
            }
            val cmp = StreamBadgeParser.sortComparator(selectedSortMode)
            allEntries.sortWith { a, b -> cmp.compare(a.parsed, b.parsed) }
            if (allEntries.isNotEmpty()) {
                rows.add(Row.Header("Sorted by ${selectedSortMode.label}", "sort_header:${selectedSortMode.id}", allEntries.size))
                rows.addAll(allEntries)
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
                minHeight = ctx.dp(if (config.isCar) 28 else 30)
                setPadding(ctx.dp(12), ctx.dp(4), ctx.dp(12), ctx.dp(4))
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
                pressableBg(
                    roundedBg(UiColors.SURFACE_ELEVATED, 16, ctx, strokeColor = UiColors.BORDER_SUBTLE, strokeDp = 1),
                    16,
                    ctx,
                )
            }
            holder.tv.setOnClickListener {
                if (selectedAddonFilter == tab.id) return@setOnClickListener
                selectedAddonFilter = tab.id
                notifyDataSetChanged()
                rebuildRows()
            }
        }
    }

    private inner class SortAdapter : RecyclerView.Adapter<FilterVH>() {
        private val modes = StreamSortMode.entries
        override fun getItemCount(): Int = modes.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FilterVH {
            val tv = TextView(ctx).apply {
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(26)
                setPadding(ctx.dp(11), ctx.dp(3), ctx.dp(11), ctx.dp(3))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = ctx.dp(6) }
            }
            return FilterVH(tv)
        }

        override fun onBindViewHolder(holder: FilterVH, position: Int) {
            val mode = modes[position]
            val selected = mode == selectedSortMode
            holder.tv.text = if (position == 0) "Sort: ${mode.label}" else mode.label
            holder.tv.tag = "streams_sort:${mode.id}"
            holder.tv.contentDescription = "Sort by ${mode.label}"
            holder.tv.setTextColor(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            holder.tv.background = pressableBg(
                roundedBg(
                    fillColor = if (selected) UiColors.BADGE_VIOLET_BG else Color.TRANSPARENT,
                    radiusDp = 13,
                    context = ctx,
                    strokeColor = if (selected) UiColors.ACCENT else UiColors.BORDER_SUBTLE,
                    strokeDp = 1,
                ),
                13,
                ctx,
            )
            holder.tv.setOnClickListener {
                if (selectedSortMode == mode) return@setOnClickListener
                selectedSortMode = mode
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
                val container = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    val topPad = if (config.isCar) 4 else 10
                    val botPad = if (config.isCar) 3 else 6
                    setPadding(ctx.dp(2), ctx.dp(topPad), ctx.dp(2), ctx.dp(botPad))
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                    )
                }
                val dot = View(ctx).apply {
                    background = roundedBg(UiColors.ACCENT, 3, ctx)
                }
                val tv = TextView(ctx).apply {
                    setTextColor(UiColors.ACCENT_LIGHT)
                    textSize = (if (config.isCar) 11.5f else 12f) * config.textScale
                    letterSpacing = 0.04f
                    setTypeface(null, Typeface.BOLD)
                    includeFontPadding = false
                }
                val countTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_MUTED)
                    textSize = 11f * config.textScale
                    includeFontPadding = false
                    setPadding(ctx.dp(6), 0, 0, 0)
                }
                container.addView(dot, LinearLayout.LayoutParams(ctx.dp(6), ctx.dp(6)).apply { marginEnd = ctx.dp(7) })
                container.addView(tv)
                container.addView(countTv)
                HeaderVH(container, tv, countTv)
            } else {
                val root = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = cardBg(ctx, radiusDp = 12)
                    minimumHeight = ctx.dp(if (config.isCar) 52 else 68)
                    val vPad = if (config.isCar) 5 else 10
                    val hPad = if (config.isCar) 8 else 10
                    setPadding(ctx.dp(hPad), ctx.dp(vPad), ctx.dp(hPad), ctx.dp(vPad))
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = ctx.dp(if (config.isCar) 5 else 8) }
                }

                // Left Zone: Quality / Play visual badge box
                val qualityBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(ctx.dp(4), ctx.dp(3), ctx.dp(4), ctx.dp(3))
                }
                val qualityPlayIcon = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_play_arrow)
                    visibility = View.GONE
                }
                val qualityMainTv = TextView(ctx).apply {
                    textSize = (if (config.isCar) 12f else 13.5f) * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    includeFontPadding = false
                    setSingleLine(true)
                    gravity = Gravity.CENTER
                }
                val qualitySubTv = TextView(ctx).apply {
                    textSize = (if (config.isCar) 8.5f else 9f) * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    includeFontPadding = false
                    setSingleLine(true)
                    gravity = Gravity.CENTER
                    setPadding(0, ctx.dp(2), 0, 0)
                }
                qualityBox.addView(qualityPlayIcon, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)))
                qualityBox.addView(qualityMainTv)
                qualityBox.addView(qualitySubTv)

                // Right Zone: Structured Title + Spec/Metrics strip + Optional Clean Subtitle
                val contentCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(ctx.dp(10), 0, ctx.dp(if (config.isCar) 2 else 8), 0)
                }

                val nameTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = (if (config.isCar) 12.5f else 13.5f) * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    maxLines = if (config.isCar) 1 else 2
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }

                val metaStrip = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, ctx.dp(if (config.isCar) 3 else 5), 0, 0)
                }

                val detailTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_MUTED)
                    textSize = (if (config.isCar) 10f else 11.5f) * config.textScale
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                    setPadding(0, ctx.dp(if (config.isCar) 2 else 4), 0, 0)
                }

                contentCol.addView(nameTv)
                contentCol.addView(metaStrip)
                contentCol.addView(detailTv)

                val boxW = ctx.dp(if (config.isCar) 58 else 64)
                val boxH = ctx.dp(if (config.isCar) 42 else 48)
                root.addView(qualityBox, LinearLayout.LayoutParams(boxW, boxH))
                root.addView(contentCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                var playDot: FrameLayout? = null
                var playDotIcon: ImageView? = null
                if (!config.isCar) {
                    val icon = ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_play_arrow)
                        setColorFilter(UiColors.PLAY_GREEN_START)
                    }
                    val dot = FrameLayout(ctx).apply {
                        background = roundedBg(0x2222B365, 16, ctx, strokeColor = 0x4422B365, strokeDp = 1)
                        addView(icon, FrameLayout.LayoutParams(ctx.dp(16), ctx.dp(16), Gravity.CENTER))
                    }
                    root.addView(dot, LinearLayout.LayoutParams(ctx.dp(32), ctx.dp(32)))
                    playDot = dot
                    playDotIcon = icon
                }

                EntryVH(
                    root = root,
                    qualityBox = qualityBox,
                    qualityPlayIcon = qualityPlayIcon,
                    qualityMainTv = qualityMainTv,
                    qualitySubTv = qualitySubTv,
                    nameTv = nameTv,
                    metaStrip = metaStrip,
                    detailTv = detailTv,
                    playDot = playDot,
                    playDotIcon = playDotIcon,
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> {
                    val vh = holder as HeaderVH
                    vh.tv.text = row.title.uppercase()
                    vh.tv.tag = row.tagId
                    vh.tv.contentDescription = row.title
                    if (row.count != null) {
                        vh.countTv.text = "· ${row.count}"
                        vh.countTv.visibility = View.VISIBLE
                    } else {
                        vh.countTv.visibility = View.GONE
                    }
                }
                is Row.Entry -> {
                    val vh = holder as EntryVH
                    val p = row.parsed
                    vh.root.tag = if (row.isLastPlayed) "stream:last_played" else "stream:${row.index}"
                    vh.root.contentDescription = "${row.stream.displayName} ${row.stream.displayDetail}".trim()
                    vh.root.alpha = if (p.isOfflineTorrent) 0.55f else 1.0f

                    // 1. Style left Quality / Play box
                    val (qBg, qFg, qStroke) = when {
                        p.isOfflineTorrent -> Triple(UiColors.WARNING_BG, UiColors.WARNING_TEXT, 0x55FFB84D)
                        p.resolution == "4K" -> Triple(UiColors.BADGE_GOLD_BG, UiColors.BADGE_GOLD_TEXT, 0x55FFD452)
                        p.resolution == "1080p" -> Triple(UiColors.BADGE_CYAN_BG, UiColors.BADGE_CYAN_TEXT, 0x445CE1F5)
                        p.resolution == "720p" -> Triple(UiColors.BADGE_VIOLET_BG, UiColors.BADGE_VIOLET_TEXT, 0x44C7B3FF)
                        p.resolution == "480p" -> Triple(UiColors.BADGE_NEUTRAL_BG, UiColors.TEXT_SECONDARY, UiColors.BORDER)
                        row.stream.isTorrent || p.sourceLabel == "Proxy" -> Triple(UiColors.BADGE_CYAN_BG, UiColors.BADGE_CYAN_TEXT, 0x445CE1F5)
                        else -> Triple(UiColors.BADGE_GREEN_BG, UiColors.BADGE_GREEN_TEXT, 0x445CE697)
                    }
                    vh.qualityBox.background = roundedBg(qBg, 10, ctx, strokeColor = qStroke, strokeDp = 1)
                    if (p.resolution != null) {
                        vh.qualityPlayIcon.visibility = View.GONE
                        vh.qualityMainTv.visibility = View.VISIBLE
                        vh.qualityMainTv.text = p.resolution
                        vh.qualityMainTv.setTextColor(qFg)
                    } else {
                        vh.qualityMainTv.visibility = View.GONE
                        vh.qualityPlayIcon.visibility = View.VISIBLE
                        vh.qualityPlayIcon.setColorFilter(qFg)
                    }

                    val subBadgeText = when {
                        p.isOfflineTorrent -> "OFFLINE"
                        p.hdr != null -> p.hdr
                        p.debridTag != null -> p.debridTag
                        row.stream.isTorrent -> "P2P"
                        p.sourceLabel == "Proxy" -> "PROXY"
                        else -> "DIRECT"
                    }
                    vh.qualitySubTv.text = subBadgeText
                    vh.qualitySubTv.setTextColor(if (p.hdr != null) UiColors.BADGE_HDR_TEXT else qFg)
                    vh.qualitySubTv.alpha = if (p.hdr != null) 1f else 0.85f

                    // 2. Clean title & optional subtitle
                    vh.nameTv.text = p.cleanTitle
                    val showSub = !p.cleanSubtitle.isNullOrBlank() && (!config.isCar || p.seeders == null && p.sizeLabel == null)
                    if (showSub) {
                        vh.detailTv.text = p.cleanSubtitle
                        vh.detailTv.visibility = View.VISIBLE
                    } else {
                        vh.detailTv.visibility = View.GONE
                    }

                    // 3. Structured spec & metrics strip
                    vh.metaStrip.removeAllViews()
                    val pillSize = (if (config.isCar) 9f else 10f) * config.textScale
                    fun addChip(label: String, bg: Int, fg: Int, chipTag: String? = null) {
                        val tv = pillBadge(
                            ctx = ctx,
                            label = label,
                            bgColor = bg,
                            textColor = fg,
                            textSizeSp = pillSize,
                            radiusDp = 6,
                            padHDp = 6,
                            padVDp = 2,
                        )
                        if (chipTag != null) tv.tag = chipTag
                        vh.metaStrip.addView(
                            tv,
                            LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply { marginEnd = ctx.dp(5) },
                        )
                    }

                    // Torrent / Source pill (preserving torrent_badge:<index> for E2E)
                    if (row.stream.isTorrent) {
                        if (row.serverReachable) {
                            val label = if (config.isCar) "P2P" else "P2P · Built-in"
                            addChip(label, UiColors.BADGE_CYAN_BG, UiColors.BADGE_CYAN_TEXT, "torrent_badge:${row.index}")
                        } else {
                            addChip("Server offline", UiColors.WARNING_BG, UiColors.WARNING_TEXT, "torrent_badge:${row.index}")
                        }
                    } else if (p.debridTag != null) {
                        addChip("⚡ ${p.debridTag}", UiColors.BADGE_GREEN_BG, UiColors.BADGE_GREEN_TEXT)
                    } else if (p.sourceLabel == "Proxy") {
                        addChip("Proxy", UiColors.BADGE_CYAN_BG, UiColors.BADGE_CYAN_TEXT)
                    } else {
                        addChip("Direct", UiColors.BADGE_GREEN_BG, UiColors.BADGE_GREEN_TEXT)
                    }

                    // Seeders (clean green dot instead of emoji)
                    p.seeders?.let { seeds ->
                        val (sBg, sFg) = if (seeds >= 10) {
                            UiColors.BADGE_GREEN_BG to UiColors.BADGE_GREEN_TEXT
                        } else {
                            UiColors.BADGE_AMBER_BG to UiColors.BADGE_AMBER_TEXT
                        }
                        addChip("● $seeds", sBg, sFg)
                    }

                    // Size
                    p.sizeLabel?.let { size ->
                        addChip(size, UiColors.BADGE_NEUTRAL_BG, UiColors.BADGE_NEUTRAL_TEXT)
                    }

                    // Codec & Audio (cap total chips cleanly)
                    p.codec?.let { codec ->
                        if (vh.metaStrip.childCount < 5) {
                            addChip(codec, UiColors.BADGE_VIOLET_BG, UiColors.BADGE_VIOLET_TEXT)
                        }
                    }
                    p.audio?.let { audio ->
                        if (vh.metaStrip.childCount < 5) {
                            addChip(audio, UiColors.BADGE_VIOLET_BG, UiColors.BADGE_VIOLET_TEXT)
                        }
                    }
                    p.origin?.let { origin ->
                        if (vh.metaStrip.childCount < 5) {
                            addChip(origin, UiColors.SURFACE_ALT, UiColors.TEXT_SECONDARY)
                        }
                    }

                    // Phone right play affordance tint
                    vh.playDot?.let { dot ->
                        if (p.isOfflineTorrent) {
                            dot.background = roundedBg(UiColors.WARNING_BG, 16, ctx, strokeColor = 0x44FFB84D, strokeDp = 1)
                            vh.playDotIcon?.setColorFilter(UiColors.WARNING_TEXT)
                        } else {
                            dot.background = roundedBg(0x2222B365, 16, ctx, strokeColor = 0x4422B365, strokeDp = 1)
                            vh.playDotIcon?.setColorFilter(UiColors.PLAY_GREEN_START)
                        }
                    }

                    vh.root.setOnClickListener { pickStream(row) }
                }
            }
        }
    }

    private class HeaderVH(
        val container: LinearLayout,
        val tv: TextView,
        val countTv: TextView,
    ) : RecyclerView.ViewHolder(container)

    private class EntryVH(
        val root: LinearLayout,
        val qualityBox: LinearLayout,
        val qualityPlayIcon: ImageView,
        val qualityMainTv: TextView,
        val qualitySubTv: TextView,
        val nameTv: TextView,
        val metaStrip: LinearLayout,
        val detailTv: TextView,
        val playDot: FrameLayout?,
        val playDotIcon: ImageView?,
    ) : RecyclerView.ViewHolder(root)

    companion object {
        private const val FILTER_ALL = "all"
    }
}
