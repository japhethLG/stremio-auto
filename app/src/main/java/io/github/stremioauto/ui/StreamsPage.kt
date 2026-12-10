package io.github.stremioauto.ui

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.stremioauto.R
import io.github.stremioauto.data.MetaDetail
import io.github.stremioauto.data.Video
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.math.abs

/**
 * Stremio's episode screen: the show's slim header, "S01E01 - Title", the air date and the episode
 * overview, a divider, then the stream list. On the car the episode info sits on the left and the
 * streams on the right. Also opens for a movie (no [video]) when a page asks for its streams alone.
 */
class StreamsPage(
    private val ctx: Context,
    private val navigator: Navigator,
    private val meta: MetaDetail,
    private val video: Video?,
) : Page {
    override val pageId: String = "streams"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val config = navigator.config
    private val imageLoader = navigator.app.imageLoader
    private val section = StreamsSection(ctx, navigator, scope, meta, video)

    private val list = RecyclerView(ctx).apply {
        tag = "streams:list"
        layoutManager = LinearLayoutManager(ctx)
        clipToPadding = false
        itemAnimator = null
        setPadding(0, 0, 0, ctx.dp(if (config.isCar) 12 else 28))
    }

    private val heading = TextView(ctx).apply {
        tag = "streams:title"
        text = video?.let { episodeHeading(it) } ?: meta.name
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = (if (config.isCar) 16f else 20f) * config.textScale
        weight(700)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun dateView(): TextView? {
        val d = prettyDate(video?.released) ?: return null
        return TextView(ctx).apply {
            text = d
            setTextColor(UiColors.TEXT_MUTED)
            textSize = (if (config.isCar) 12.5f else 14.5f) * config.textScale
            weight(600)
        }
    }

    override val view: View = FrameLayout(ctx).apply {
        tag = "page:streams"
        background = appBackground(ctx)
        if (config.isCar) buildCar(this) else buildPhone(this)
    }

    init {
        section.load()
    }

    private fun buildPhone(root: FrameLayout) {
        val hero = PhoneHero(ctx, config, imageLoader, onBack = { navigator.pop() }, actions = null, compact = true)
        hero.bind(meta, video?.thumbnail ?: meta.background)
        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(18), ctx.dp(14), ctx.dp(18), 0)
            addView(metaLine(ctx, config, meta), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(16) })
            addView(heading)
            dateView()?.let { addView(it, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(4) }) }
            addView(descriptionView(ctx, config, video?.displayOverview ?: meta.description, 5), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(10) })
            addView(dividerView(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(1)).apply {
                topMargin = ctx.dp(20)
            })
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(hero.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(84)))
            addView(info)
        }
        list.adapter = ConcatAdapter(SingleViewAdapter(header, 100), SingleViewAdapter(section.filterBar, 101), section.adapter)
        root.addView(list, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun buildCar(root: FrameLayout) {
        val (img, shade) = carBackdrop(ctx)
        loadTransparent(img, video?.thumbnail ?: meta.background ?: meta.poster, imageLoader)
        root.addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(shade, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val logo = LogoOrTitle(ctx, config, imageLoader, 20f, Gravity.START).apply { bind(meta.name.ifBlank { meta.id }, meta.logo) }
        val back = heroIconButton(ctx, R.drawable.ic_chevron_left, "streams:back", "Back", 48).apply {
            setOnClickListener { navigator.pop() }
        }
        val tall = ctx.resources.displayMetrics.let { it.heightPixels / it.density } >= 600
        val left = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(12), ctx.dp(12))
            addView(back, LinearLayout.LayoutParams(ctx.dp(48), ctx.dp(48)))
            addView(logo.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(52)).apply {
                topMargin = ctx.dp(10)
            })
            addView(heading, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(12) })
            dateView()?.let { addView(it) }
            addView(descriptionView(ctx, config, video?.displayOverview ?: meta.description, if (tall) 6 else 3), LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = ctx.dp(8) })
        }
        list.adapter = section.adapter
        section.onRowsChanged = { reset -> if (reset) list.scrollToPosition(0) }
        val right = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(12), ctx.dp(14), ctx.dp(18), 0)
            addView(section.filterBar)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        root.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 40f))
            addView(right, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 60f))
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override fun onShown() {
        section.onShown()
    }

    override fun scrollBy(dx: Int, dy: Int) {
        if (abs(dx) > abs(dy)) section.scrollTabsBy(dx) else list.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }
}
