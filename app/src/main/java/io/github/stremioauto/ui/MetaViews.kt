package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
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
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import io.github.stremioauto.R
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.ProgressStore
import io.github.stremioauto.data.Video
import io.github.stremioauto.offline.DownloadRecord
import io.github.stremioauto.offline.DownloadStatus
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** "105 min · 2026  [★ 8.5 IMDb]": Stremio's meta line under the logo. */
fun metaLine(ctx: Context, config: UiConfig, meta: MetaDetail): LinearLayout {
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val size = (if (config.isCar) 14.5f else 15.5f) * config.textScale
    val parts = listOfNotNull(
        meta.runtime?.takeIf { it.isNotBlank() },
        meta.displayReleaseInfo,
    )
    parts.forEachIndexed { i, p ->
        if (i > 0) {
            row.addView(TextView(ctx).apply {
                text = "·"
                setTextColor(UiColors.TEXT_MUTED)
                textSize = size
                weight(700)
                setPadding(ctx.dp(if (config.isCar) 8 else 10), 0, ctx.dp(if (config.isCar) 8 else 10), 0)
            })
        }
        row.addView(TextView(ctx).apply {
            text = p
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = size
            weight(700)
            includeFontPadding = false
            setSingleLine(true)
        })
    }
    val rating = meta.formattedRating()
    if (rating != null) {
        val ratingPill = LinearLayout(ctx).apply {
            tag = "detail:rating"
            contentDescription = "IMDb $rating"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(UiColors.BADGE_GOLD_BG, 8, ctx, strokeColor = 0x66F5C518, strokeDp = 1)
            setPadding(ctx.dp(8), ctx.dp(3), ctx.dp(6), ctx.dp(3))
            val starDp = if (config.isCar) 16 else 14
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_star)
                setColorFilter(UiColors.IMDB_YELLOW)
            }, LinearLayout.LayoutParams(ctx.dp(starDp), ctx.dp(starDp)))
            addView(TextView(ctx).apply {
                tag = "detail:rating_value"
                text = rating
                setTextColor(Color.WHITE)
                textSize = size
                weight(800)
                includeFontPadding = false
                setSingleLine(true)
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = ctx.dp(4) })
            addView(imdbBadge(ctx, config.textScale), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = ctx.dp(6) })
        }
        row.addView(ratingPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (parts.isNotEmpty()) marginStart = ctx.dp(12)
        })
    }
    row.visibility = if (row.childCount == 0) View.GONE else View.VISIBLE
    return row
}

fun descriptionView(ctx: Context, config: UiConfig, text: String?, maxLines: Int): TextView = TextView(ctx).apply {
    this.text = text.orEmpty()
    setTextColor(UiColors.TEXT_SECONDARY)
    textSize = (if (config.isCar) 13.5f else 15f) * config.textScale
    setLineSpacing(ctx.dp(if (config.isCar) 3 else 7).toFloat(), 1f)
    this.maxLines = maxLines
    ellipsize = TextUtils.TruncateAt.END
    visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
}

/** DIRECTOR / CAST / WRITER groups of grey chips, as on Stremio's phone detail page. */
fun creditsBlock(ctx: Context, config: UiConfig, meta: MetaDetail): LinearLayout = LinearLayout(ctx).apply {
    orientation = LinearLayout.VERTICAL
    fun group(label: String, names: List<String>) {
        if (names.isEmpty()) return
        addView(sectionHeader(ctx, label, config.textScale), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = ctx.dp(22); bottomMargin = ctx.dp(10) })
        addView(chipRow(ctx, config, names.take(8)), LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
    }
    group("Director", meta.director)
    group("Cast", meta.cast)
    group("Writer", meta.writer)
}

/** A logo image that falls back to the title in bold text when there is no logo or it fails to load. */
class LogoOrTitle(
    private val ctx: Context,
    config: UiConfig,
    private val imageLoader: ImageLoader,
    titleSizeSp: Float,
    private val gravity: Int,
) {
    val logo = ImageView(ctx).apply {
        scaleType = if (gravity == Gravity.CENTER) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.FIT_START
        visibility = View.GONE
    }
    val title = TextView(ctx).apply {
        tag = "detail:title"
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = titleSizeSp * config.textScale
        weight(800)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        this.gravity = gravity
        includeFontPadding = false
    }
    val view = FrameLayout(ctx).apply {
        addView(logo, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(title, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            if (gravity == Gravity.CENTER) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START,
        ))
    }

    fun bind(name: String, logoUrl: String?) {
        title.text = name
        title.visibility = View.VISIBLE
        logo.visibility = View.GONE
        if (!logoUrl.isNullOrBlank()) {
            loadTransparent(logo, logoUrl, imageLoader) { ok ->
                logo.visibility = if (ok) View.VISIBLE else View.GONE
                title.visibility = if (ok) View.GONE else View.VISIBLE
            }
        }
    }
}

/** Library (bookmark) and watched (tick) toggles shown at the top right of a detail page. */
class DetailActions(ctx: Context, config: UiConfig, showWatched: Boolean) {
    private val size = if (config.isCar) 48 else 50
    val library: ImageButton = heroIconButton(ctx, R.drawable.ic_bookmark_border, "detail:library", "Toggle library", size)
    val watched: ImageButton = heroIconButton(ctx, R.drawable.ic_check, "detail:watched", "Toggle watched", size).apply {
        visibility = if (showWatched) View.VISIBLE else View.GONE
    }
    /** Both toggles share one translucent pill, like Stremio's share / trailer pair. */
    val view = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        background = roundedBg(0x80000000.toInt(), size / 2, ctx)
        setPadding(ctx.dp(4), 0, ctx.dp(4), 0)
        for (b in listOf(library, watched)) {
            b.background = pressableBg(roundedBg(Color.TRANSPARENT, size / 2, ctx), size / 2, ctx)
        }
        addView(library, LinearLayout.LayoutParams(ctx.dp(size), ctx.dp(size)))
        addView(watched, LinearLayout.LayoutParams(ctx.dp(size), ctx.dp(size)).apply { marginStart = ctx.dp(6) })
    }

    fun setInLibrary(inLib: Boolean) {
        library.setImageResource(if (inLib) R.drawable.ic_bookmark else R.drawable.ic_bookmark_border)
        library.setColorFilter(if (inLib) UiColors.ACCENT_LIGHT else Color.WHITE)
        library.contentDescription = if (inLib) "Remove from library" else "Add to library"
    }

    fun setWatched(isWatched: Boolean) {
        watched.setImageResource(if (isWatched) R.drawable.ic_check_circle else R.drawable.ic_check)
        watched.setColorFilter(if (isWatched) UiColors.PLAY_GREEN else Color.WHITE)
        watched.contentDescription = if (isWatched) "Mark unwatched" else "Mark watched"
    }
}

/**
 * The phone detail hero: full-width backdrop fading into the page, the logo (or title) centred at
 * its foot, a round back button at the top left and [actions] at the top right.
 */
class PhoneHero(
    ctx: Context,
    config: UiConfig,
    private val imageLoader: ImageLoader,
    onBack: () -> Unit,
    actions: View?,
    compact: Boolean,
    showControls: Boolean = true,
) {
    private val bg = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = if (compact) 0.5f else 1f
    }
    val logo = LogoOrTitle(ctx, config, imageLoader, if (compact) 20f else 30f, if (compact) Gravity.START else Gravity.CENTER)
    private val back = heroIconButton(ctx, R.drawable.ic_chevron_left, "detail:back", "Back", 50).apply {
        setOnClickListener { onBack() }
    }
    val view: FrameLayout = if (compact) {
        FrameLayout(ctx).apply {
            addView(bg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(View(ctx).apply(bottomScrim()), FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(back, FrameLayout.LayoutParams(ctx.dp(50), ctx.dp(50), Gravity.CENTER_VERTICAL or Gravity.START).apply {
                marginStart = ctx.dp(12)
            })
            addView(logo.view, FrameLayout.LayoutParams(ctx.dp(150), ctx.dp(34), Gravity.CENTER_VERTICAL or Gravity.START).apply {
                marginStart = ctx.dp(72)
            })
            if (actions != null) {
                addView(actions, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END).apply {
                    marginEnd = ctx.dp(12)
                })
            }
            layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, ctx.dp(84))
        }
    } else {
        AspectFrame(ctx, 0.74f).apply {
            addView(bg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(View(ctx).apply {
                background = gradientBg(
                    intArrayOf(0x660C0B11, 0x000C0B11, 0x000C0B11, 0xCC0C0B11.toInt(), UiColors.BG),
                    GradientDrawable.Orientation.TOP_BOTTOM,
                )
            }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(logo.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(64), Gravity.BOTTOM).apply {
                setMargins(ctx.dp(96), 0, ctx.dp(96), ctx.dp(30))
            })
            if (showControls) addView(back, FrameLayout.LayoutParams(ctx.dp(50), ctx.dp(50), Gravity.TOP or Gravity.START).apply {
                setMargins(ctx.dp(12), ctx.dp(14), 0, 0)
            })
            if (actions != null && showControls) {
                addView(actions, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                    setMargins(0, ctx.dp(14), ctx.dp(12), 0)
                })
            }
        }
    }

    fun bind(meta: MetaDetail, background: String? = null) {
        logo.bind(meta.name.ifBlank { meta.id }, meta.logo)
        loadTransparent(bg, background ?: meta.background ?: meta.poster, imageLoader)
    }

    fun bindPlaceholder(name: String, poster: String?) {
        logo.bind(name, null)
        loadTransparent(bg, poster, imageLoader)
    }
}

/** Full-bleed dimmed backdrop behind a car page's split layout. */
fun carBackdrop(ctx: Context): Pair<ImageView, View> {
    val img = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0.45f
    }
    val shade = View(ctx).apply {
        background = gradientBg(
            intArrayOf(0xF20C0B11.toInt(), 0xD90C0B11.toInt(), 0xB30C0B11.toInt()),
            GradientDrawable.Orientation.LEFT_RIGHT,
        )
    }
    return img to shade
}

/** "Dec 3, 2026" from an ISO date. */
fun prettyDate(iso: String?): String? {
    val d = iso?.take(10) ?: return null
    return runCatching {
        LocalDate.parse(d).format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US))
    }.getOrNull()
}

/** "S01E01 - Episode 1", the heading of Stremio's episode screen. */
fun episodeHeading(ep: Video): String {
    val code = if (ep.seasonNumber == 0) "S00E%02d".format(ep.episodeNumber) else "S%02dE%02d".format(ep.seasonNumber, ep.episodeNumber)
    val t = ep.displayTitle.takeIf { it != ep.id && it.isNotBlank() }
    return if (t != null) "$code - $t" else code
}

/** Stremio's episode rows: a still on the left; "1. Title", the air date and the overview on the right. */
class EpisodesAdapter(
    private val ctx: Context,
    private val config: UiConfig,
    private val imageLoader: ImageLoader,
    private val progress: ProgressStore,
    private val fallbackThumb: () -> String?,
    private val onClick: (Video) -> Unit,
    private val onToggleWatched: (Video) -> Unit,
    private val downloadStatus: (String) -> DownloadRecord? = { null },
) : RecyclerView.Adapter<EpisodesAdapter.VH>() {
    var episodes: List<Video> = emptyList()
    private val hPad get() = if (config.isCar) 0 else 18

    override fun getItemCount(): Int = episodes.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val thumbW = ctx.dp(if (config.isCar) 132 else 120)
        val still = FrameLayout(ctx).apply {
            background = roundedBg(UiColors.PLACEHOLDER, 8, ctx)
            clipToOutline = true
        }
        val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val tick = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(Color.WHITE)
            background = ovalBg(UiColors.ACCENT)
            setPadding(ctx.dp(3), ctx.dp(3), ctx.dp(3), ctx.dp(3))
            visibility = View.GONE
        }
        val track = FrameLayout(ctx).apply { setBackgroundColor(0x66FFFFFF); visibility = View.GONE }
        val fill = View(ctx).apply { setBackgroundColor(UiColors.ACCENT) }
        track.addView(fill, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))
        still.addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        still.addView(tick, FrameLayout.LayoutParams(ctx.dp(20), ctx.dp(20), Gravity.TOP or Gravity.END).apply {
            setMargins(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(5))
        })
        still.addView(track, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(3), Gravity.BOTTOM))

        val title = TextView(ctx).apply {
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = (if (config.isCar) 14f else 16.5f) * config.textScale
            weight(700)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val date = TextView(ctx).apply {
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = (if (config.isCar) 12.5f else 15f) * config.textScale
            maxLines = 1
            includeFontPadding = false
        }
        val overview = TextView(ctx).apply {
            setTextColor(UiColors.TEXT_MUTED)
            textSize = (if (config.isCar) 12.5f else 15f) * config.textScale
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, ctx.dp(6), 0, 0)
        }
        val dlBadge = TextView(ctx).apply {
            textSize = 10.5f * config.textScale
            weight(700)
            includeFontPadding = false
            setSingleLine(true)
            setPadding(ctx.dp(6), ctx.dp(2), ctx.dp(6), ctx.dp(2))
            visibility = View.GONE
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(16), ctx.dp(2), 0, 0)
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(dlBadge, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(6)
                })
                addView(date, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(8)
                })
            })
            addView(overview)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pressableBg(roundedBg(Color.TRANSPARENT, 10, ctx), 10, ctx)
            setPadding(ctx.dp(hPad), ctx.dp(if (config.isCar) 7 else 10), ctx.dp(hPad), ctx.dp(if (config.isCar) 7 else 10))
            minimumHeight = ctx.dp(config.minTouchDp)
            addView(still, LinearLayout.LayoutParams(thumbW, (thumbW * 0.58f).toInt()))
            addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
        }
        return VH(root, img, tick, track, fill, title, dlBadge, date, overview, thumbW)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ep = episodes[position]
        holder.root.tag = "episode:${ep.id}"
        holder.root.contentDescription = "episode:${ep.id} ${ep.fullLabel()}"
        val name = ep.displayTitle.takeIf { it != ep.id } ?: "Episode ${ep.episodeNumber}"
        holder.title.text = "${ep.episodeNumber}. $name"
        val date = prettyDate(ep.released)
        holder.date.text = date.orEmpty()
        holder.date.visibility = if (date == null) View.GONE else View.VISIBLE
        val ov = ep.displayOverview
        holder.overview.text = ov.orEmpty()
        holder.overview.visibility = if (ov.isNullOrBlank()) View.GONE else View.VISIBLE
        loadPoster(holder.img, ep.thumbnail ?: fallbackThumb(), imageLoader)

        val dl = downloadStatus(ep.id)
        if (dl != null) {
            holder.dlBadge.visibility = View.VISIBLE
            if (dl.status == DownloadStatus.COMPLETED) {
                holder.dlBadge.text = "Offline"
                holder.dlBadge.setTextColor(UiColors.BADGE_GREEN_TEXT)
                holder.dlBadge.background = roundedBg(UiColors.BADGE_GREEN_BG, 6, ctx)
            } else {
                holder.dlBadge.text = "${dl.progressPercent}%"
                holder.dlBadge.setTextColor(UiColors.BADGE_CYAN_TEXT)
                holder.dlBadge.background = roundedBg(0xCC102F3B.toInt(), 6, ctx)
            }
        } else {
            holder.dlBadge.visibility = View.GONE
        }
        holder.tick.visibility = if (progress.isVideoWatched(ep.id)) View.VISIBLE else View.GONE
        val p = progress.get(ep.id)
        val frac = if (p != null && p.durationMs > 0L) (p.positionMs.toFloat() / p.durationMs).coerceIn(0f, 1f) else 0f
        if (frac > 0.01f) {
            holder.track.visibility = View.VISIBLE
            holder.fill.layoutParams = FrameLayout.LayoutParams((holder.thumbW * frac).toInt().coerceAtLeast(ctx.dp(4)), FrameLayout.LayoutParams.MATCH_PARENT)
        } else {
            holder.track.visibility = View.GONE
        }
        holder.root.setOnClickListener { onClick(ep) }
        holder.root.setOnLongClickListener {
            onToggleWatched(ep)
            true
        }
    }

    class VH(
        val root: LinearLayout,
        val img: ImageView,
        val tick: ImageView,
        val track: FrameLayout,
        val fill: View,
        val title: TextView,
        val dlBadge: TextView,
        val date: TextView,
        val overview: TextView,
        val thumbW: Int,
    ) : RecyclerView.ViewHolder(root)
}

/**
 * The bar pinned over a phone detail page: back and [actions] always, plus a backdrop and a small
 * logo that fade in once the hero has scrolled away (Stremio's collapsing header).
 */
class PinnedDetailBar(ctx: Context, config: UiConfig, imageLoader: ImageLoader, onBack: () -> Unit, actions: View?) {
    private val bg = View(ctx).apply {
        setBackgroundColor(UiColors.BG)
        alpha = 0f
    }
    val logo = LogoOrTitle(ctx, config, imageLoader, 18f, Gravity.START).apply { view.alpha = 0f }
    val heightPx = ctx.dp(78)
    val view = FrameLayout(ctx).apply {
        tag = "detail:topbar"
        addView(bg, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(heroIconButton(ctx, R.drawable.ic_chevron_left, "detail:back", "Back", 50).apply {
            setOnClickListener { onBack() }
        }, FrameLayout.LayoutParams(ctx.dp(50), ctx.dp(50), Gravity.CENTER_VERTICAL or Gravity.START).apply {
            marginStart = ctx.dp(12)
        })
        addView(logo.view, FrameLayout.LayoutParams(ctx.dp(150), ctx.dp(34), Gravity.CENTER_VERTICAL or Gravity.START).apply {
            marginStart = ctx.dp(76)
        })
        if (actions != null) {
            addView(actions, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END).apply {
                marginEnd = ctx.dp(12)
            })
        }
    }

    /** [scrollY] is how far the list has scrolled; [heroHeight] the hero's height. */
    fun onScrolled(scrollY: Int, heroHeight: Int) {
        val start = (heroHeight - heightPx * 2).coerceAtLeast(0)
        val t = ((scrollY - start).toFloat() / heightPx).coerceIn(0f, 1f)
        bg.alpha = t * 0.96f
        logo.view.alpha = t
    }
}
