package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The stream list under a movie or an episode, as in Stremio: addon tabs ("All", then each addon),
 * then one grey card per stream with a green play dot, the stream's name and its description.
 * Owns loading (progressively, addon by addon), the streaming-server check and playback hand-off;
 * the page places [filterBar] and [adapter] where its layout wants them.
 */
class StreamsSection(
    private val ctx: Context,
    private val navigator: Navigator,
    private val scope: CoroutineScope,
    private val meta: MetaDetail,
    private val video: Video?,
) {
    private val config = navigator.config
    private val repo = navigator.app.repository

    val videoId: String = meta.streamVideoId(video)
    private val alternateVideoIds: List<String> = meta.fallbackStreamVideoIds(videoId)
    private val episodeLabel: String? = video?.fullLabel()

    private sealed class Row {
        data class Header(val title: String, val tagId: String) : Row()
        data class Entry(
            val stream: StreamItem,
            val addonName: String,
            val addonId: String?,
            val index: Int,
            val parsed: ParsedStreamCard,
            val isLastPlayed: Boolean = false,
            val serverReachable: Boolean = true,
        ) : Row()
        data class Status(val kind: StatusKind, val text: String) : Row()
    }

    private enum class StatusKind { LOADING, MESSAGE, ERROR }

    private var loadedGroups: List<AddonStreams> = emptyList()
    private var serverReachable = true
    private var selectedAddon = FILTER_ALL
    private var sortMode = StreamSortMode.DEFAULT
    private val rows = mutableListOf<Row>()
    private var job: Job? = null

    /** Fires after rows change, so a car pane can reset its scroll on a new filter. */
    var onRowsChanged: (resetScroll: Boolean) -> Unit = {}

    private val tabs = TabPills(ctx, config, "streams_filter:") { id ->
        selectedAddon = id
        rebuildRows(resetScroll = true)
    }

    private val sortPill = TextView(ctx).apply {
        tag = "streams:sort_cycle"
        contentDescription = "Sort streams"
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = (if (config.isCar) 13f else 14f) * config.textScale
        weight(600)
        includeFontPadding = false
        setSingleLine(true)
        gravity = Gravity.CENTER
        background = outlinedBg(ctx, 22)
        minHeight = ctx.dp(if (config.isCar) 40 else 40)
        setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(14), ctx.dp(4))
        visibility = View.GONE
        setOnClickListener {
            val all = StreamSortMode.entries
            sortMode = all[(all.indexOf(sortMode) + 1) % all.size]
            updateSortLabel()
            rebuildRows(resetScroll = true)
        }
    }

    /** "All | Addon A | Addon B" with the sort toggle at the end. */
    val filterBar: LinearLayout = LinearLayout(ctx).apply {
        tag = "streams:addon_filters"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val hPad = if (config.isCar) 0 else 14
        setPadding(ctx.dp(hPad), ctx.dp(if (config.isCar) 4 else 18), ctx.dp(hPad), ctx.dp(if (config.isCar) 8 else 12))
        addView(tabs.view, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(sortPill, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(8)
        })
    }

    val adapter = Adapter()

    val totalStreams: Int get() = loadedGroups.sumOf { it.streams.size }

    fun scrollTabsBy(dx: Int) {
        tabs.view.scrollBy(dx, 0)
    }

    private fun updateSortLabel() {
        sortPill.text = if (sortMode == StreamSortMode.DEFAULT) "Sort" else "Sort: ${sortMode.label}"
    }

    fun loadIfNeeded() {
        if (loadedGroups.isEmpty() && job?.isActive != true) load()
    }

    /** On returning to the page: load if nothing is there yet, else refresh "Last played". */
    fun onShown() {
        if (loadedGroups.isEmpty() && job?.isActive != true) load()
        else if (job?.isActive != true) rebuildRows(resetScroll = false)
    }

    fun load() {
        job?.cancel()
        loadedGroups = emptyList()
        serverReachable = true
        selectedAddon = FILTER_ALL
        sortMode = StreamSortMode.DEFAULT
        updateSortLabel()
        updateTabs()
        setStatus(StatusKind.LOADING, "Finding streams…")

        job = scope.launch {
            var serverCheckStarted = false
            var serverCheckJob: Job? = null
            try {
                val result = repo.streamsProgressive(meta.type, videoId, alternateVideoIds) { partial ->
                    val hasTorrents = partial.groups.any { g -> g.streams.any { it.isTorrent } }
                    if (hasTorrents && !serverCheckStarted) {
                        serverCheckStarted = true
                        serverCheckJob = scope.launch {
                            serverReachable = repo.isStreamingServerReachable()
                            if (loadedGroups.isNotEmpty()) rebuildRows(resetScroll = false)
                        }
                    }
                    if (partial.groups.isNotEmpty()) {
                        val first = loadedGroups.isEmpty()
                        loadedGroups = partial.groups
                        updateTabs()
                        rebuildRows(resetScroll = first)
                    }
                }
                serverCheckJob?.join()
                loadedGroups = result.groups
                updateTabs()
                rebuildRows(resetScroll = false)
                if (rows.none { it is Row.Entry }) {
                    val msg = when {
                        result.queriedAddonCount == 0 ->
                            "No stream addons installed for this title.\nInstall one (e.g. Torrentio) in Addons on your phone."
                        result.errors.isNotEmpty() ->
                            "No streams were found\n" + result.errors.joinToString("\n") { (name, err) -> "$name: $err" }
                        else -> "No streams were found"
                    }
                    setStatus(if (result.errors.isEmpty() && result.queriedAddonCount > 0) StatusKind.MESSAGE else StatusKind.ERROR, msg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                setStatus(StatusKind.ERROR, t.message ?: "Failed to load streams")
            }
        }
    }

    private fun setStatus(kind: StatusKind, text: String) {
        rows.clear()
        rows.add(Row.Status(kind, text))
        adapter.notifyDataSetChanged()
        onRowsChanged(true)
    }

    private fun updateTabs() {
        val total = totalStreams
        val newTabs = listOf(TabPills.Tab(FILTER_ALL, "All")) +
            if (loadedGroups.size >= 2) loadedGroups.map { g -> TabPills.Tab(g.addon.manifest.id, g.addon.manifest.name) } else emptyList()
        if (selectedAddon != FILTER_ALL && newTabs.none { it.id == selectedAddon }) selectedAddon = FILTER_ALL
        if (newTabs != tabs.tabs || tabs.selected != selectedAddon) tabs.set(newTabs, selectedAddon)
        sortPill.visibility = if (total > 1) View.VISIBLE else View.GONE
    }

    private fun entryFor(stream: StreamItem, group: AddonStreams, index: Int) = Row.Entry(
        stream = stream,
        addonName = group.addon.manifest.name,
        addonId = group.addon.manifest.id,
        index = index,
        parsed = StreamBadgeParser.parseCard(stream, group.addon.manifest.name, serverReachable),
        serverReachable = serverReachable,
    )

    private fun rebuildRows(resetScroll: Boolean) {
        rows.clear()
        if (selectedAddon == FILTER_ALL) {
            val remembered = repo.progress.get(videoId)
            val rememberedStream = remembered?.streamJson?.let { StreamItem.fromRawJson(it) }
            if (rememberedStream != null) {
                val addonName = remembered.addonName ?: "Saved stream"
                rows.add(Row.Header("Last played", "last_played"))
                rows.add(
                    Row.Entry(
                        stream = rememberedStream,
                        addonName = addonName,
                        addonId = null,
                        index = -1,
                        parsed = StreamBadgeParser.parseCard(rememberedStream, addonName, serverReachable),
                        isLastPlayed = true,
                        serverReachable = serverReachable,
                    ),
                )
            }
        }
        if (sortMode == StreamSortMode.DEFAULT) {
            var globalIndex = 0
            for (group in loadedGroups) {
                val include = selectedAddon == FILTER_ALL || group.addon.manifest.id == selectedAddon
                if (include) rows.add(Row.Header(group.addon.manifest.name, "addon_header:${group.addon.manifest.id}"))
                for (stream in group.streams) {
                    val idx = globalIndex++
                    if (include) rows.add(entryFor(stream, group, idx))
                }
            }
        } else {
            val entries = mutableListOf<Row.Entry>()
            var globalIndex = 0
            for (group in loadedGroups) {
                val include = selectedAddon == FILTER_ALL || group.addon.manifest.id == selectedAddon
                for (stream in group.streams) {
                    val idx = globalIndex++
                    if (include) entries.add(entryFor(stream, group, idx))
                }
            }
            val cmp = StreamBadgeParser.sortComparator(sortMode)
            entries.sortWith { a, b -> cmp.compare(a.parsed, b.parsed) }
            if (entries.isNotEmpty()) {
                rows.add(Row.Header("Sorted by ${sortMode.label}", "sort_header:${sortMode.id}"))
                rows.addAll(entries)
            }
        }
        if (rows.isEmpty() && job?.isActive == true) rows.add(Row.Status(StatusKind.LOADING, "Finding streams…"))
        adapter.notifyDataSetChanged()
        onRowsChanged(resetScroll)
    }

    private fun pick(entry: Row.Entry) {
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

    inner class Adapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is Row.Header -> 0
            is Row.Entry -> 1
            is Row.Status -> 2
        }

        private val hPad get() = if (config.isCar) 0 else 14

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder = when (viewType) {
            0 -> {
                val tv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_MUTED)
                    textSize = (if (config.isCar) 12.5f else 13f) * config.textScale
                    weight(700)
                    letterSpacing = 0.02f
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(ctx.dp(hPad + 4), ctx.dp(if (config.isCar) 8 else 12), ctx.dp(hPad), ctx.dp(if (config.isCar) 8 else 10))
                    layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
                }
                object : RecyclerView.ViewHolder(tv) {}
            }
            1 -> EntryVH(buildCard())
            else -> {
                val box = FrameLayout(ctx).apply {
                    minimumHeight = ctx.dp(if (config.isCar) 160 else 200)
                    layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
                }
                object : RecyclerView.ViewHolder(box) {}
            }
        }

        private fun buildCard(): CardViews {
            val playDot = FrameLayout(ctx).apply {
                background = ovalBg(UiColors.PLAY_GREEN)
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_play_arrow)
                    setColorFilter(Color.WHITE)
                }, FrameLayout.LayoutParams(ctx.dp(18), ctx.dp(18), Gravity.CENTER))
            }
            val name = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = (if (config.isCar) 14.5f else 16.5f) * config.textScale
                weight(700)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            val tag = TextView(ctx).apply {
                textSize = (if (config.isCar) 11.5f else 12f) * config.textScale
                weight(700)
                includeFontPadding = false
                setSingleLine(true)
                setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
                visibility = View.GONE
            }
            val top = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(playDot, LinearLayout.LayoutParams(ctx.dp(30), ctx.dp(30)).apply { marginEnd = ctx.dp(14) })
                addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(tag, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                })
            }
            val desc = TextView(ctx).apply {
                setTextColor(UiColors.TEXT_MUTED)
                textSize = (if (config.isCar) 12.5f else 14.5f) * config.textScale
                maxLines = if (config.isCar) 2 else 4
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(ctx.dp(2).toFloat(), 1f)
                setPadding(0, ctx.dp(if (config.isCar) 6 else 10), 0, 0)
            }
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                val p = if (config.isCar) 14 else 18
                setPadding(ctx.dp(p), ctx.dp(if (config.isCar) 12 else 16), ctx.dp(p), ctx.dp(if (config.isCar) 12 else 16))
                minimumHeight = ctx.dp(config.minTouchDp)
                addView(top)
                addView(desc)
                layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = ctx.dp(hPad)
                    rightMargin = ctx.dp(hPad)
                    bottomMargin = ctx.dp(if (config.isCar) 8 else 12)
                }
            }
            return CardViews(root, playDot, name, tag, desc)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> {
                    val tv = holder.itemView as TextView
                    tv.text = row.title.uppercase()
                    tv.tag = row.tagId
                    tv.contentDescription = row.title
                    tv.setTextColor(if (row.tagId == "last_played") UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
                }
                is Row.Entry -> bindEntry((holder as EntryVH).v, row)
                is Row.Status -> {
                    val box = holder.itemView as FrameLayout
                    box.removeAllViews()
                    val child = when (row.kind) {
                        StatusKind.LOADING -> makeLoadingView(ctx, row.text)
                        StatusKind.MESSAGE -> TextView(ctx).apply {
                            text = row.text
                            setTextColor(UiColors.ACCENT_LIGHT)
                            textSize = 16f * config.textScale
                            gravity = Gravity.CENTER
                            setPadding(ctx.dp(16), ctx.dp(20), ctx.dp(16), ctx.dp(20))
                        }
                        StatusKind.ERROR -> makeErrorView(ctx, config, row.text) { load() }.also { v ->
                            (v.getChildAt(0) as? TextView)?.setTextColor(UiColors.ACCENT_LIGHT)
                        }
                    }
                    box.addView(child, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                }
            }
        }

        private fun bindEntry(v: CardViews, row: Row.Entry) {
            val p = row.parsed
            v.root.tag = if (row.isLastPlayed) "stream:last_played" else "stream:${row.index}"
            v.root.contentDescription = "${row.stream.displayName} ${row.stream.displayDetail}".trim()
            v.root.background = cardBg(ctx, 16, selected = row.isLastPlayed)
            v.root.alpha = if (p.isOfflineTorrent) 0.55f else 1f
            v.name.text = row.stream.displayName.trim()
            val detail = row.stream.displayDetail.trim()
            v.desc.text = detail
            v.desc.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
            v.playDot.background = ovalBg(if (p.isOfflineTorrent) UiColors.SURFACE_ALT else UiColors.PLAY_GREEN)
            if (row.stream.isTorrent) {
                v.tag.visibility = View.VISIBLE
                v.tag.tag = "torrent_badge:${row.index}"
                if (row.serverReachable) {
                    v.tag.text = "P2P"
                    v.tag.setTextColor(UiColors.TEXT_SECONDARY)
                    v.tag.background = roundedBg(UiColors.SURFACE_ALT, 6, ctx)
                } else {
                    v.tag.text = "Server offline"
                    v.tag.setTextColor(UiColors.WARNING_TEXT)
                    v.tag.background = roundedBg(UiColors.WARNING_BG, 6, ctx)
                }
            } else {
                v.tag.visibility = View.GONE
                v.tag.tag = null
            }
            v.root.setOnClickListener { pick(row) }
        }
    }

    private class CardViews(
        val root: LinearLayout,
        val playDot: FrameLayout,
        val name: TextView,
        val tag: TextView,
        val desc: TextView,
    )

    private class EntryVH(val v: CardViews) : RecyclerView.ViewHolder(v.root)

    companion object {
        private const val FILTER_ALL = "all"
    }
}
