package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import io.github.stremioauto.R
import io.github.stremioauto.data.ContinueWatchingEntry
import io.github.stremioauto.data.formatRatingValue
import io.github.stremioauto.offline.DownloadRecord
import kotlin.math.abs
import kotlin.math.min

/** One poster on a board row, a Discover/Library grid or search results. */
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
    val downloadRecord: DownloadRecord? = null,
)

/** A diamond with a play triangle, drawn in the brand gradient: the app's mark in the top bar and car rail. */
class LogoMarkView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val play = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val diamond = Path()
    private val triangle = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val s = min(w, h).toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = s / 2f
        fill.shader = LinearGradient(cx, cy - r, cx, cy + r, Color.parseColor("#8B6CFF"), Color.parseColor("#2E4FD8"), Shader.TileMode.CLAMP)
        val k = r * 0.16f
        diamond.reset()
        diamond.moveTo(cx, cy - r + k)
        diamond.quadTo(cx, cy - r, cx + k, cy - r + k)
        diamond.lineTo(cx + r - k, cy - k)
        diamond.quadTo(cx + r, cy, cx + r - k, cy + k)
        diamond.lineTo(cx + k, cy + r - k)
        diamond.quadTo(cx, cy + r, cx - k, cy + r - k)
        diamond.lineTo(cx - r + k, cy + k)
        diamond.quadTo(cx - r, cy, cx - r + k, cy - k)
        diamond.lineTo(cx - k, cy - r + k)
        diamond.close()
        val t = r * 0.42f
        triangle.reset()
        triangle.moveTo(cx - t * 0.62f, cy - t)
        triangle.lineTo(cx + t * 0.95f, cy)
        triangle.lineTo(cx - t * 0.62f, cy + t)
        triangle.close()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(diamond, fill)
        canvas.drawPath(triangle, play)
    }
}

/** A FrameLayout whose height is its width times [ratio] (posters 1.5, episode stills 0.5625). */
class AspectFrame(context: Context, private val ratio: Float) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * ratio).toInt().coerceAtLeast(1)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }
}

/** A view built once and shown as the only item of an adapter (page headers inside a RecyclerView). */
class SingleViewAdapter(private val view: View, private val type: Int) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    var shown: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (value) notifyItemInserted(0) else notifyItemRemoved(0)
        }

    override fun getItemCount(): Int = if (shown) 1 else 0
    override fun getItemViewType(position: Int): Int = type
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        (view.parent as? ViewGroup)?.removeView(view)
        if (view.layoutParams !is RecyclerView.LayoutParams) {
            view.layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
        }
        return object : RecyclerView.ViewHolder(view) {}
    }
    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {}
}

/**
 * A poster cell: rounded artwork (no title, like Stremio's default), with a watched tick,
 * a violet progress bar and an optional dismiss button and caption for Continue Watching.
 */
class PosterCell(ctx: Context, private val config: UiConfig) {
    val frame = AspectFrame(ctx, 1.5f).apply {
        background = roundedBg(UiColors.PLACEHOLDER, 12, ctx)
        clipToOutline = true
    }
    val image = ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
    private val ratingText = TextView(ctx).apply {
        setTextColor(Color.WHITE)
        textSize = 11f * config.textScale
        weight(800)
        includeFontPadding = false
        setSingleLine(true)
    }
    private val ratingBadge = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundedBg(0xCC0C0B11.toInt(), 8, ctx, strokeColor = 0x55F5C518, strokeDp = 1)
        setPadding(ctx.dp(5), ctx.dp(2), ctx.dp(6), ctx.dp(2))
        val starDp = if (config.isCar) 13 else 11
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_star)
            setColorFilter(UiColors.IMDB_YELLOW)
        }, LinearLayout.LayoutParams(ctx.dp(starDp), ctx.dp(starDp)))
        addView(ratingText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = ctx.dp(3) })
        visibility = View.GONE
    }
    private val watched = ImageView(ctx).apply {
        setImageResource(R.drawable.ic_check)
        setColorFilter(Color.WHITE)
        background = ovalBg(UiColors.ACCENT)
        setPadding(ctx.dp(3), ctx.dp(3), ctx.dp(3), ctx.dp(3))
        visibility = View.GONE
    }
    val dismiss = ImageButton(ctx).apply {
        setImageResource(R.drawable.ic_close)
        setColorFilter(Color.WHITE)
        contentDescription = "Dismiss from Continue Watching"
        background = ovalBg(0xB3000000.toInt())
        setPadding(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(5))
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = View.GONE
    }
    private val barTrack = FrameLayout(ctx).apply {
        setBackgroundColor(0x66FFFFFF)
        visibility = View.GONE
    }
    private val barFill = View(ctx).apply { setBackgroundColor(UiColors.ACCENT) }
    val caption = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 13f * config.textScale
        weight(600)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(ctx.dp(2), ctx.dp(8), ctx.dp(2), 0)
        visibility = View.GONE
    }
    val subCaption = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_MUTED)
        textSize = 11.5f * config.textScale
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(ctx.dp(2), ctx.dp(3), ctx.dp(2), 0)
        visibility = View.GONE
    }
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(caption)
        addView(subCaption)
    }

    init {
        frame.addView(image, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(ratingBadge, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        ).apply {
            setMargins(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
        })
        frame.addView(watched, FrameLayout.LayoutParams(ctx.dp(22), ctx.dp(22), Gravity.TOP or Gravity.END).apply {
            setMargins(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
        })
        val d = if (config.isCar) 34 else 30
        frame.addView(dismiss, FrameLayout.LayoutParams(ctx.dp(d), ctx.dp(d), Gravity.TOP or Gravity.END).apply {
            setMargins(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
        })
        barTrack.addView(barFill, FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(barTrack, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, ctx.dp(4), Gravity.BOTTOM))
    }

    fun bind(
        item: BoardCardItem,
        imageLoader: ImageLoader,
        isWatched: Boolean,
        showCaption: Boolean,
        onClick: () -> Unit,
        onDismiss: (() -> Unit)?,
    ) {
        root.tag = "poster:${item.id}"
        root.contentDescription = "poster:${item.id} ${item.name}"
        loadPoster(image, item.poster, imageLoader)
        val rating = formatRatingValue(item.imdbRating)
        if (rating != null) {
            ratingText.text = rating
            ratingBadge.tag = "poster_rating:${item.id}"
            ratingBadge.contentDescription = "IMDb $rating"
            ratingBadge.visibility = View.VISIBLE
        } else {
            ratingBadge.tag = null
            ratingBadge.contentDescription = null
            ratingBadge.visibility = View.GONE
        }
        watched.visibility = if (isWatched && onDismiss == null) View.VISIBLE else View.GONE
        if (onDismiss != null) {
            dismiss.visibility = View.VISIBLE
            dismiss.tag = "cw_dismiss:${item.continueEntry?.videoId ?: item.id}"
            dismiss.setOnClickListener { onDismiss() }
        } else {
            dismiss.visibility = View.GONE
        }
        if (item.progressFraction > 0.01f) {
            barTrack.visibility = View.VISIBLE
            val frac = item.progressFraction
            barTrack.post {
                barFill.layoutParams = FrameLayout.LayoutParams(
                    (barTrack.width * frac).toInt().coerceAtLeast(root.context.dp(4)),
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
        } else {
            barTrack.visibility = View.GONE
        }
        if (showCaption) {
            caption.text = item.name
            caption.visibility = View.VISIBLE
            val sub = item.subtitle
            subCaption.text = sub.orEmpty()
            subCaption.visibility = if (sub.isNullOrBlank()) View.GONE else View.VISIBLE
        } else {
            caption.visibility = View.GONE
            subCaption.visibility = View.GONE
        }
        root.setOnClickListener { onClick() }
    }
}

/** Poster width on a board row: about three per phone screen, sized to the height on a car screen. */
fun rowPosterWidthPx(ctx: Context, config: UiConfig, rowWidthPx: Int): Int {
    if (config.isCar) return ctx.dp(112)
    val gap = ctx.dp(14)
    return ((rowWidthPx - ctx.dp(16)) / 2.85f - gap).toInt().coerceIn(ctx.dp(96), ctx.dp(170))
}

/** A board row: "Popular - Movie" with SEE ALL, over a horizontal strip of posters. */
class CatalogRowModel(
    val key: String,
    val title: String,
    val showSeeAll: Boolean,
    var items: List<BoardCardItem>? = null,
    var loading: Boolean = false,
    var failed: Boolean = false,
    var scrollState: android.os.Parcelable? = null,
)

/**
 * The vertical list of board rows used by Home and Search. Rows that are not yet loaded call
 * [onNeedItems] when they are first bound, so only rows scrolled into view fetch their catalog.
 */
class CatalogRowsAdapter(
    private val ctx: Context,
    private val config: UiConfig,
    private val imageLoader: ImageLoader,
    private val isWatched: (String) -> Boolean,
    private val onNeedItems: (CatalogRowModel) -> Unit,
    private val onItemClick: (BoardCardItem) -> Unit,
    private val onSeeAll: (CatalogRowModel) -> Unit,
    private val onDismiss: ((BoardCardItem) -> Unit)? = null,
) : RecyclerView.Adapter<CatalogRowsAdapter.RowVH>() {
    var rows: List<CatalogRowModel> = emptyList()
    private val posterPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 40) }

    override fun getItemCount(): Int = rows.size

    private var attachedList: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        attachedList = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedList === recyclerView) attachedList = null
    }

    /** Rebinds [model]'s row; deferred when it lands mid-layout (a row loading from cache during bind). */
    fun rowChanged(model: CatalogRowModel) {
        val list = attachedList
        if (list != null && list.isComputingLayout) {
            list.post { rowChanged(model) }
            return
        }
        val i = rows.indexOf(model)
        if (i >= 0) notifyItemChanged(i)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
        val title = TextView(ctx).apply {
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = (if (config.isCar) 16f else 17f) * config.textScale
            weight(700)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val seeAll = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pressableBg(roundedBg(Color.TRANSPARENT, 16, ctx), 16, ctx)
            setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(2), ctx.dp(6))
            addView(TextView(ctx).apply {
                text = "SEE ALL"
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 12.5f * config.textScale
                weight(700)
                includeFontPadding = false
            })
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_chevron_right)
                setColorFilter(UiColors.TEXT_SECONDARY)
            }, LinearLayout.LayoutParams(ctx.dp(22), ctx.dp(22)).apply { marginStart = ctx.dp(6) })
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(10), 0, ctx.dp(10), ctx.dp(if (config.isCar) 8 else 12))
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(seeAll)
        }
        val strip = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false).apply {
                initialPrefetchItemCount = 4
            }
            setRecycledViewPool(posterPool)
            clipToPadding = false
            setPadding(ctx.dp(10), 0, ctx.dp(10), 0)
            itemAnimator = null
            isNestedScrollingEnabled = false
        }
        val spinner = FrameLayout(ctx).apply {
            addView(ProgressBar(ctx).apply {
                indeterminateTintList = android.content.res.ColorStateList.valueOf(UiColors.TEXT_SECONDARY)
            }, FrameLayout.LayoutParams(ctx.dp(44), ctx.dp(44), Gravity.CENTER_VERTICAL or Gravity.START).apply {
                marginStart = ctx.dp(24)
            })
            visibility = View.GONE
        }
        val message = TextView(ctx).apply {
            setTextColor(UiColors.TEXT_MUTED)
            textSize = 13.5f * config.textScale
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(8))
            visibility = View.GONE
        }
        val body = FrameLayout(ctx).apply {
            addView(strip, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
            addView(spinner, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(message, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(if (config.isCar) 10 else 14), 0, ctx.dp(if (config.isCar) 10 else 18))
            layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
            addView(header)
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        return RowVH(root, title, seeAll, strip, spinner, message, body)
    }

    override fun onBindViewHolder(holder: RowVH, position: Int) {
        val model = rows[position]
        holder.boundModel = model
        holder.root.tag = "row:${model.key}"
        holder.title.text = model.title
        holder.strip.tag = "row_strip:${model.key}"
        holder.seeAll.visibility = if (model.showSeeAll) View.VISIBLE else View.GONE
        holder.seeAll.tag = "see_all:${model.key}"
        holder.seeAll.contentDescription = "See all ${model.title}"
        holder.seeAll.setOnClickListener { onSeeAll(model) }

        val rowWidth = holder.root.width.takeIf { it > 0 } ?: ctx.resources.displayMetrics.widthPixels
        val posterW = rowPosterWidthPx(ctx, config, rowWidth)
        val captioned = model.items?.any { it.continueEntry != null } == true
        val posterH = (posterW * 1.5f).toInt() + if (captioned) ctx.dp(40) else 0
        holder.body.minimumHeight = posterH

        val items = model.items
        when {
            items == null -> {
                holder.strip.visibility = View.INVISIBLE
                holder.message.visibility = View.GONE
                holder.spinner.visibility = View.VISIBLE
                holder.spinner.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, posterH)
                if (!model.loading && !model.failed) onNeedItems(model)
            }
            items.isEmpty() -> {
                holder.strip.visibility = View.GONE
                holder.spinner.visibility = View.GONE
                holder.message.visibility = View.VISIBLE
                holder.message.text = if (model.failed) "Couldn't load this catalog" else "Nothing here"
                holder.body.minimumHeight = 0
            }
            else -> {
                holder.spinner.visibility = View.GONE
                holder.message.visibility = View.GONE
                holder.strip.visibility = View.VISIBLE
                if (holder.boundItems !== items) {
                    holder.strip.adapter = PosterStripAdapter(items, posterW, captioned)
                    holder.boundItems = items
                    model.scrollState?.let { holder.strip.layoutManager?.onRestoreInstanceState(it) }
                }
            }
        }
    }

    override fun onViewRecycled(holder: RowVH) {
        holder.boundModel?.scrollState = holder.strip.layoutManager?.onSaveInstanceState()
        holder.boundModel = null
        holder.boundItems = null
    }

    /**
     * The visible row whose middle is closest to the list's middle and that can still scroll in
     * [direction] (sign of dx): where a car's horizontal swipe goes.
     */
    fun centerRowStrip(list: RecyclerView, direction: Int = 0): RecyclerView? {
        val mid = list.height / 2
        var best: RecyclerView? = null
        var bestDist = Int.MAX_VALUE
        for (i in 0 until list.childCount) {
            val child = list.getChildAt(i)
            val vh = list.getChildViewHolder(child) as? RowVH ?: continue
            if (vh.strip.visibility != View.VISIBLE) continue
            if (direction != 0 && !vh.strip.canScrollHorizontally(direction)) continue
            val d = abs((child.top + child.bottom) / 2 - mid)
            if (d < bestDist) {
                bestDist = d
                best = vh.strip
            }
        }
        return best
    }

    class RowVH(
        val root: LinearLayout,
        val title: TextView,
        val seeAll: View,
        val strip: RecyclerView,
        val spinner: View,
        val message: TextView,
        val body: FrameLayout,
    ) : RecyclerView.ViewHolder(root) {
        var boundModel: CatalogRowModel? = null
        var boundItems: List<BoardCardItem>? = null
    }

    private inner class PosterStripAdapter(
        private val items: List<BoardCardItem>,
        private val posterW: Int,
        private val captioned: Boolean,
    ) : RecyclerView.Adapter<PosterVH>() {
        override fun getItemCount(): Int = items.size
        override fun getItemViewType(position: Int): Int = 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PosterVH {
            val cell = PosterCell(ctx, config)
            cell.root.layoutParams = RecyclerView.LayoutParams(posterW, RecyclerView.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(if (config.isCar) 12 else 14)
            }
            return PosterVH(cell)
        }

        override fun onBindViewHolder(holder: PosterVH, position: Int) {
            val item = items[position]
            val lp = holder.cell.root.layoutParams
            if (lp.width != posterW) {
                lp.width = posterW
                holder.cell.root.layoutParams = lp
            }
            holder.cell.bind(
                item = item,
                imageLoader = imageLoader,
                isWatched = isWatched(item.id),
                showCaption = captioned,
                onClick = { onItemClick(item) },
                onDismiss = if (item.continueEntry != null && onDismiss != null) ({ onDismiss.invoke(item) }) else null,
            )
        }
    }

    private class PosterVH(val cell: PosterCell) : RecyclerView.ViewHolder(cell.root)
}

/** One choice in a dropdown. [tag] is the view tag of its row in the open panel. */
data class DropdownOption(val value: String, val label: String, val tag: String)

/**
 * Stremio's outlined dropdown ("Movies ▾"). The list opens as a panel inside [host] rather than a
 * popup window, because touches on the car screen are dispatched into the page's view tree.
 */
class Dropdown(
    private val ctx: Context,
    private val config: UiConfig,
    private val host: FrameLayout,
    val key: String,
    private val onSelected: (DropdownOption) -> Unit,
) {
    var options: List<DropdownOption> = emptyList()
        private set
    var selected: String? = null
        private set
    private var panel: View? = null
    private var panelScroll: ScrollView? = null

    private val label = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = (if (config.isCar) 14f else 15.5f) * config.textScale
        weight(700)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }

    val button: LinearLayout = LinearLayout(ctx).apply {
        tag = "dropdown:$key"
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = outlinedBg(ctx, 10)
        minimumHeight = ctx.dp(if (config.isCar) 44 else 42)
        setPadding(ctx.dp(16), ctx.dp(6), ctx.dp(10), ctx.dp(6))
        addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(ImageView(ctx).apply {
            setImageResource(R.drawable.ic_arrow_drop_down)
            setColorFilter(UiColors.TEXT_PRIMARY)
        }, LinearLayout.LayoutParams(ctx.dp(24), ctx.dp(24)))
        setOnClickListener { if (isOpen) close() else open() }
    }

    val isOpen: Boolean get() = panel != null

    fun setOptions(opts: List<DropdownOption>, selectedValue: String?) {
        options = opts
        selected = selectedValue ?: opts.firstOrNull()?.value
        label.text = opts.firstOrNull { it.value == selected }?.label ?: opts.firstOrNull()?.label.orEmpty()
        button.contentDescription = "${key}: ${label.text}"
        if (isOpen) close()
    }

    fun open() {
        DropdownRegistry.closeAll(host)
        if (options.isEmpty()) return
        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ctx.dp(6), 0, ctx.dp(6))
        }
        for (opt in options) {
            val isSel = opt.value == selected
            list.addView(LinearLayout(ctx).apply {
                tag = opt.tag
                contentDescription = opt.label
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pressableBg(roundedBg(Color.TRANSPARENT, 0, ctx), 0, ctx)
                minimumHeight = ctx.dp(config.minTouchDp)
                setPadding(ctx.dp(18), ctx.dp(4), ctx.dp(14), ctx.dp(4))
                addView(TextView(ctx).apply {
                    text = opt.label
                    setTextColor(if (isSel) UiColors.TEXT_PRIMARY else UiColors.TEXT_SECONDARY)
                    textSize = 15f * config.textScale
                    weight(if (isSel) 700 else 500)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (isSel) {
                    addView(ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_check)
                        setColorFilter(UiColors.ACCENT_LIGHT)
                    }, LinearLayout.LayoutParams(ctx.dp(20), ctx.dp(20)))
                }
                setOnClickListener {
                    close()
                    if (opt.value != selected) {
                        selected = opt.value
                        label.text = opt.label
                        button.contentDescription = "${key}: ${opt.label}"
                        onSelected(opt)
                    }
                }
            })
        }
        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            addView(list)
        }
        val card = FrameLayout(ctx).apply {
            background = roundedBg(UiColors.SURFACE_ELEVATED, 12, ctx, strokeColor = UiColors.OUTLINE, strokeDp = 1)
            elevation = ctx.dp(12).toFloat()
            clipToOutline = true
            addView(scroll)
        }
        val scrim = FrameLayout(ctx).apply {
            tag = "dropdown_panel:$key"
            isClickable = true
            setOnClickListener { close() }
        }
        val hostLoc = IntArray(2).also { host.getLocationInWindow(it) }
        val btnLoc = IntArray(2).also { button.getLocationInWindow(it) }
        val left = btnLoc[0] - hostLoc[0]
        val top = btnLoc[1] - hostLoc[1] + button.height + ctx.dp(6)
        val width = button.width.coerceAtLeast(ctx.dp(180)).coerceAtMost(host.width - ctx.dp(16))
        val maxH = (host.height - top - ctx.dp(12)).coerceAtLeast(ctx.dp(160))
        val wantedH = options.size * ctx.dp(config.minTouchDp) + ctx.dp(12)
        scrim.addView(card, FrameLayout.LayoutParams(width, min(wantedH, maxH)).apply {
            leftMargin = left.coerceIn(ctx.dp(8), (host.width - width - ctx.dp(8)).coerceAtLeast(ctx.dp(8)))
            topMargin = top
        })
        host.addView(scrim, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        panel = scrim
        panelScroll = scroll
        DropdownRegistry.register(host, this)
        val selIndex = options.indexOfFirst { it.value == selected }
        if (selIndex > 3) scroll.post { scroll.scrollTo(0, (selIndex - 2) * ctx.dp(config.minTouchDp)) }
    }

    fun close() {
        panel?.let { host.removeView(it) }
        panel = null
        panelScroll = null
        DropdownRegistry.unregister(host, this)
    }

    /** Scrolls the open list; returns false when closed so the page scrolls instead. */
    fun scrollBy(dy: Int): Boolean {
        val s = panelScroll ?: return false
        s.scrollBy(0, dy)
        return true
    }
}

/** Keeps at most one dropdown open per page. */
object DropdownRegistry {
    private val open = HashMap<FrameLayout, Dropdown>()
    fun register(host: FrameLayout, d: Dropdown) { open[host] = d }
    fun unregister(host: FrameLayout, d: Dropdown) { if (open[host] === d) open.remove(host) }
    fun closeAll(host: FrameLayout) { open[host]?.close() }
    fun openIn(host: FrameLayout): Dropdown? = open[host]
}

/** A strip of Stremio tab pills (blue when selected). */
class TabPills(
    private val ctx: Context,
    private val config: UiConfig,
    private val tagPrefix: String,
    private val onSelect: (String) -> Unit,
) {
    data class Tab(val id: String, val label: String)

    private val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val view: HorizontalScrollView = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        addView(row)
    }
    var tabs: List<Tab> = emptyList()
        private set
    var selected: String? = null
        private set

    fun set(newTabs: List<Tab>, selectedId: String?) {
        tabs = newTabs
        selected = selectedId
        rebuild()
    }

    fun select(id: String) {
        selected = id
        rebuild()
    }

    private fun rebuild() {
        row.removeAllViews()
        for (t in tabs) {
            val isSel = t.id == selected
            row.addView(TextView(ctx).apply {
                text = t.label
                tag = "$tagPrefix${t.id}"
                contentDescription = t.label
                setTextColor(if (isSel) Color.WHITE else UiColors.TEXT_SECONDARY)
                textSize = (if (config.isCar) 14.5f else 16f) * config.textScale
                weight(if (isSel) 700 else 600)
                includeFontPadding = false
                setSingleLine(true)
                gravity = Gravity.CENTER
                minHeight = ctx.dp(if (config.isCar) 44 else 46)
                minWidth = ctx.dp(if (config.isCar) 64 else 72)
                setPadding(ctx.dp(22), ctx.dp(6), ctx.dp(22), ctx.dp(6))
                background = tabPillBg(ctx, isSel)
                setOnClickListener {
                    if (selected != t.id) {
                        selected = t.id
                        rebuild()
                        onSelect(t.id)
                    }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = ctx.dp(8)
            })
        }
    }
}

/** A horizontally scrolling row of grey chips (genres, cast). */
fun chipRow(ctx: Context, config: UiConfig, labels: List<String>, tagPrefix: String? = null): HorizontalScrollView {
    val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    for (l in labels) {
        row.addView(TextView(ctx).apply {
            text = l
            if (tagPrefix != null) tag = "$tagPrefix$l"
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = (if (config.isCar) 13f else 14.5f) * config.textScale
            weight(500)
            includeFontPadding = false
            setSingleLine(true)
            gravity = Gravity.CENTER
            background = roundedBg(UiColors.SURFACE_ELEVATED, 28, ctx)
            val ph = if (config.isCar) 14 else 17
            val pv = if (config.isCar) 7 else 9
            setPadding(ctx.dp(ph), ctx.dp(pv), ctx.dp(ph), ctx.dp(pv))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = ctx.dp(if (config.isCar) 8 else 10)
        })
    }
    return HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(ctx.dp(32))
        addView(row)
    }
}

/** A round translucent icon button, as on Stremio's detail hero (back, library, watched). */
fun heroIconButton(ctx: Context, iconRes: Int, tagName: String, desc: String, sizeDp: Int = 44): ImageButton =
    ImageButton(ctx).apply {
        tag = tagName
        contentDescription = desc
        setImageResource(iconRes)
        setColorFilter(Color.WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = pressableBg(roundedBg(0x80000000.toInt(), sizeDp / 2, ctx), sizeDp / 2, ctx)
        val p = ctx.dp(sizeDp / 4)
        setPadding(p, p, p, p)
    }

/** A thin full-width divider line. */
fun dividerView(ctx: Context): View = View(ctx).apply { setBackgroundColor(UiColors.DIVIDER) }

/** Bottom-fading scrim over a backdrop image. */
fun bottomScrim(): View.() -> Unit = {
    background = gradientBg(
        colors = intArrayOf(0x000C0B11, 0x800C0B11.toInt(), UiColors.BG),
        orientation = GradientDrawable.Orientation.TOP_BOTTOM,
    )
}
