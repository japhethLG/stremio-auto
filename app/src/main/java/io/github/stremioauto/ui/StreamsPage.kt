package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.data.SeriesVideoRef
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

    private val videoId: String = video?.id ?: meta.id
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

    private val rows = mutableListOf<Row>()
    private var job: Job? = null

    private val titleView = TextView(ctx).apply {
        tag = "streams:title"
        text = buildString {
            append(meta.name.ifBlank { meta.id })
            if (!episodeLabel.isNullOrBlank()) append(" · ").append(episodeLabel)
        }
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 16f * config.textScale
        setTypeface(null, Typeface.BOLD)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(8))
    }

    private val listView = RecyclerView(ctx).apply {
        tag = "streams:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        setPadding(ctx.dp(12), ctx.dp(4), ctx.dp(12), ctx.dp(16))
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
        addView(titleView)
        addView(contentFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val adapter = Adapter()

    init {
        listView.adapter = adapter
        load()
    }

    private fun load() {
        job?.cancel()
        loadingOverlay.visibility = View.VISIBLE
        listView.visibility = View.GONE
        emptyText.visibility = View.GONE
        errorHolder.visibility = View.GONE

        job = scope.launch {
            try {
                val streamsDef = async { repo.streams(meta.type, videoId) }
                val serverDef = async { repo.isStreamingServerReachable() }
                val groups = streamsDef.await()
                val serverOk = serverDef.await()

                rows.clear()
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
                            serverReachable = serverOk,
                        ),
                    )
                }

                var globalIndex = 0
                for (group in groups) {
                    rows.add(Row.Header(group.addon.manifest.name, "addon_header:${group.addon.manifest.id}"))
                    for (stream in group.streams) {
                        rows.add(
                            Row.Entry(
                                stream = stream,
                                addonName = group.addon.manifest.name,
                                addonId = group.addon.manifest.id,
                                index = globalIndex++,
                                serverReachable = serverOk,
                            ),
                        )
                    }
                }

                adapter.notifyDataSetChanged()
                loadingOverlay.visibility = View.GONE
                if (rows.isEmpty()) {
                    emptyText.visibility = View.VISIBLE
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
        listView.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }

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
                    textSize = 13f * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    setPadding(ctx.dp(4), ctx.dp(12), ctx.dp(4), ctx.dp(6))
                }
                HeaderVH(tv)
            } else {
                val root = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(UiColors.SURFACE, 8, ctx)
                    minimumHeight = ctx.dp(config.minTouchDp)
                    setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = ctx.dp(8) }
                }
                val topLine = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val nameTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 14.5f * config.textScale
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val badgeTv = TextView(ctx).apply {
                    text = "Needs streaming server"
                    setTextColor(UiColors.WARNING_TEXT)
                    textSize = 11f * config.textScale
                    background = roundedBg(UiColors.WARNING_BG, 6, ctx)
                    setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(8), ctx.dp(3))
                    visibility = View.GONE
                }
                topLine.addView(nameTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                topLine.addView(badgeTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                })
                val detailTv = TextView(ctx).apply {
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 12.5f * config.textScale
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ctx.dp(4), 0, 0)
                }
                root.addView(topLine)
                root.addView(detailTv)
                EntryVH(root, nameTv, detailTv, badgeTv)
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

                    if (row.stream.isTorrent) {
                        vh.badgeTv.visibility = View.VISIBLE
                        vh.badgeTv.tag = "torrent_badge:${row.index}"
                        vh.root.alpha = if (row.serverReachable) 1.0f else 0.55f
                    } else {
                        vh.badgeTv.visibility = View.GONE
                        vh.root.alpha = 1.0f
                    }
                    vh.root.setOnClickListener { pickStream(row) }
                }
            }
        }
    }

    private class HeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
    private class EntryVH(val root: LinearLayout, val nameTv: TextView, val detailTv: TextView, val badgeTv: TextView) : RecyclerView.ViewHolder(root)
}
