package io.github.stremioauto.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.SparseArray
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import coil.ImageLoader
import coil.request.ImageRequest
import io.github.stremioauto.R
import io.github.stremioauto.data.PlayRequest

enum class UiModeKind { CAR, PHONE }

data class UiConfig(
    val kind: UiModeKind,
    val onStream: (PlayRequest) -> Unit,
    val onStackChanged: () -> Unit = {},
) {
    val isCar: Boolean get() = kind == UiModeKind.CAR
    val textScale: Float get() = if (isCar) 1.2f else 1.0f
    val minTouchDp: Int get() = if (isCar) 56 else 48
}

/**
 * Stremio's palette, sampled from the official Android app (v2.3): a near-black violet background,
 * #27252D grey surfaces, the #7B5BF5 brand violet, a blue selected-tab pill and the green play dot.
 * Older names are kept and mapped onto it so every screen shares one look.
 */
object UiColors {
    val BG = Color.parseColor("#0C0B11")
    val BG_MID = BG
    val BG_END = BG
    val NAV_BG = Color.parseColor("#010101")
    val SURFACE = Color.parseColor("#1A1920")
    val SURFACE_GLASS = 0xE01A1920.toInt()
    val SURFACE_ELEVATED = Color.parseColor("#27252D")
    val SURFACE_ALT = Color.parseColor("#3C3A42")
    val OUTLINE = Color.parseColor("#4A4959")
    val DIVIDER = Color.parseColor("#201E24")
    val BORDER = OUTLINE
    val BORDER_SUBTLE = DIVIDER
    val BORDER_ACCENT = Color.parseColor("#7B5BF5")
    val SURFACE_SELECTED = Color.parseColor("#7B5BF5")
    val ACCENT = Color.parseColor("#7B5BF5")
    val ACCENT_START = ACCENT
    val ACCENT_DARK = Color.parseColor("#6747E8")
    val ACCENT_LIGHT = Color.parseColor("#A794FF")
    val TAB_SELECTED = Color.parseColor("#1245A6")
    val PLAY_GREEN = Color.parseColor("#22B365")
    val PLAY_GREEN_START = PLAY_GREEN
    val PLAY_GREEN_DARK = Color.parseColor("#1B9554")
    val IMDB_YELLOW = Color.parseColor("#F5C518")
    val TEXT_PRIMARY = Color.parseColor("#F7F7F9")
    val TEXT_SECONDARY = Color.parseColor("#CAC4D0")
    val TEXT_MUTED = Color.parseColor("#8F8B93")
    val ERROR = Color.parseColor("#FF6B6B")
    val WARNING_BG = Color.parseColor("#332412")
    val WARNING_TEXT = Color.parseColor("#FFC566")
    val PLACEHOLDER = Color.parseColor("#1F1E25")
    val SCRIM = 0x99000000.toInt()

    val BADGE_GOLD_BG = Color.parseColor("#2E2709")
    val BADGE_GOLD_TEXT = IMDB_YELLOW
    val BADGE_CYAN_BG = Color.parseColor("#0D2836")
    val BADGE_CYAN_TEXT = Color.parseColor("#5CE1F5")
    val BADGE_GREEN_BG = Color.parseColor("#0E2E1F")
    val BADGE_GREEN_TEXT = Color.parseColor("#4CD38A")
    val BADGE_VIOLET_BG = Color.parseColor("#251E45")
    val BADGE_VIOLET_TEXT = ACCENT_LIGHT
    val BADGE_AMBER_BG = Color.parseColor("#332010")
    val BADGE_AMBER_TEXT = Color.parseColor("#FFB84D")
    val BADGE_HDR_BG = Color.parseColor("#2D183D")
    val BADGE_HDR_TEXT = Color.parseColor("#F48FB1")
    val BADGE_NEUTRAL_BG = SURFACE_ELEVATED
    val BADGE_NEUTRAL_TEXT = TEXT_SECONDARY
}

/** Plus Jakarta Sans (the face Stremio uses) at a given weight, from the variable font in res/font. */
object UiFonts {
    private var family: Typeface? = null
    private val cache = SparseArray<Typeface>()

    fun family(ctx: Context): Typeface =
        family ?: runCatching { ctx.resources.getFont(R.font.jakarta) }.getOrDefault(Typeface.DEFAULT).also { family = it }

    fun weight(ctx: Context, weight: Int): Typeface =
        cache.get(weight) ?: Typeface.create(family(ctx), weight, false).also { cache.put(weight, it) }
}

fun TextView.weight(weight: Int) {
    typeface = UiFonts.weight(context, weight)
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun Context.dpf(value: Float): Int = (value * resources.displayMetrics.density).toInt()

fun appBackground(@Suppress("UNUSED_PARAMETER") context: Context): GradientDrawable =
    GradientDrawable().apply { setColor(UiColors.BG) }

fun roundedBg(
    fillColor: Int,
    radiusDp: Int,
    context: Context,
    strokeColor: Int? = null,
    strokeDp: Int = 1,
): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) setStroke(context.dp(strokeDp), strokeColor)
    }

fun ovalBg(fillColor: Int): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fillColor)
    }

fun gradientBg(
    colors: IntArray,
    orientation: GradientDrawable.Orientation,
    radiusDp: Int = 0,
    context: Context? = null,
    strokeColor: Int? = null,
    strokeDp: Int = 1,
): GradientDrawable =
    GradientDrawable(orientation, colors).apply {
        shape = GradientDrawable.RECTANGLE
        if (radiusDp > 0 && context != null) {
            cornerRadius = context.dp(radiusDp).toFloat()
        }
        if (strokeColor != null && context != null) {
            setStroke(context.dp(strokeDp), strokeColor)
        }
    }

fun pressableBg(normal: Drawable, radiusDp: Int, context: Context): Drawable =
    RippleDrawable(
        ColorStateList.valueOf(0x24FFFFFF),
        normal,
        roundedBg(Color.WHITE, radiusDp, context),
    )

/** Stremio's flat violet pill button ("Log in / Sign up"). */
fun accentButtonBg(context: Context, radiusDp: Int = 28): Drawable =
    pressableBg(roundedBg(UiColors.ACCENT, radiusDp, context), radiusDp, context)

fun playButtonBg(context: Context, radiusDp: Int = 28): Drawable =
    pressableBg(roundedBg(UiColors.PLAY_GREEN, radiusDp, context), radiusDp, context)

/** Stremio's outlined button ("Uninstall", "Logout") and dropdown frame. */
fun outlinedBg(context: Context, radiusDp: Int = 28, strokeColor: Int = UiColors.OUTLINE): Drawable =
    pressableBg(roundedBg(Color.TRANSPARENT, radiusDp, context, strokeColor = strokeColor, strokeDp = 1), radiusDp, context)

/** Grey Stremio card (stream rows, addon cards). Selected gets a violet outline. */
fun cardBg(context: Context, radiusDp: Int = 16, selected: Boolean = false): Drawable =
    pressableBg(
        roundedBg(
            fillColor = UiColors.SURFACE_ELEVATED,
            radiusDp = radiusDp,
            context = context,
            strokeColor = if (selected) UiColors.ACCENT else null,
            strokeDp = 2,
        ),
        radiusDp,
        context,
    )

/** Stremio's tab pill: solid blue when selected, bare text otherwise ("All", "Season 1"). */
fun tabPillBg(context: Context, selected: Boolean, radiusDp: Int = 28): Drawable =
    pressableBg(
        roundedBg(if (selected) UiColors.TAB_SELECTED else Color.TRANSPARENT, radiusDp, context),
        radiusDp,
        context,
    )

/** Grey rounded chip used for genres and credits. */
fun chipBg(context: Context, radiusDp: Int = 28): Drawable =
    pressableBg(roundedBg(UiColors.SURFACE_ELEVATED, radiusDp, context), radiusDp, context)

/** Uppercase grey label above a group ("DIRECTOR", "CAST", "ACCOUNT"). */
fun sectionHeader(ctx: Context, label: String, textScale: Float = 1f): TextView =
    TextView(ctx).apply {
        text = label.uppercase()
        setTextColor(UiColors.TEXT_MUTED)
        textSize = 13.5f * textScale
        weight(700)
        includeFontPadding = false
    }

fun pillBadge(
    ctx: Context,
    label: String,
    bgColor: Int,
    textColor: Int,
    textSizeSp: Float = 10.5f,
    borderColor: Int? = null,
    radiusDp: Int = 8,
    padHDp: Int = 7,
    padVDp: Int = 3,
): TextView = TextView(ctx).apply {
    text = label
    setTextColor(textColor)
    textSize = textSizeSp
    weight(700)
    includeFontPadding = false
    setSingleLine(true)
    gravity = Gravity.CENTER
    background = roundedBg(bgColor, radiusDp, ctx, strokeColor = borderColor, strokeDp = 1)
    setPadding(ctx.dp(padHDp), ctx.dp(padVDp), ctx.dp(padHDp), ctx.dp(padVDp))
}

/** The yellow IMDb tag after a rating. */
fun imdbBadge(ctx: Context, textScale: Float = 1f): TextView = TextView(ctx).apply {
    text = "IMDb"
    setTextColor(Color.BLACK)
    textSize = 11.5f * textScale
    weight(800)
    includeFontPadding = false
    background = roundedBg(UiColors.IMDB_YELLOW, 3, ctx)
    setPadding(ctx.dp(4), ctx.dp(2), ctx.dp(4), ctx.dp(2))
}

fun styleSeekBar(seekBar: SeekBar) {
    seekBar.progressTintList = ColorStateList.valueOf(UiColors.ACCENT)
    seekBar.progressBackgroundTintList = ColorStateList.valueOf(0x3DFFFFFF)
    seekBar.secondaryProgressTintList = ColorStateList.valueOf(0x55A794FF)
    seekBar.thumbTintList = ColorStateList.valueOf(Color.WHITE)
}

fun loadPoster(imageView: ImageView, url: String?, imageLoader: ImageLoader) {
    val placeholder = ColorDrawable(UiColors.PLACEHOLDER)
    if (url.isNullOrBlank()) {
        imageView.setImageDrawable(placeholder)
        return
    }
    val req = ImageRequest.Builder(imageView.context)
        .data(url)
        .placeholder(placeholder)
        .error(placeholder)
        .target(imageView)
        .build()
    imageLoader.enqueue(req)
}

/** Loads an image that should stay empty (not grey) while loading or when missing: logos, backdrops. */
fun loadTransparent(imageView: ImageView, url: String?, imageLoader: ImageLoader, onResult: (Boolean) -> Unit = {}) {
    if (url.isNullOrBlank()) {
        imageView.setImageDrawable(null)
        onResult(false)
        return
    }
    val req = ImageRequest.Builder(imageView.context)
        .data(url)
        .target(
            onSuccess = { d -> imageView.setImageDrawable(d); onResult(true) },
            onError = { imageView.setImageDrawable(null); onResult(false) },
        )
        .build()
    imageLoader.enqueue(req)
}

fun makeLoadingView(ctx: Context, label: String = "Loading…"): LinearLayout =
    LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
        addView(ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(UiColors.TEXT_SECONDARY)
        })
        addView(TextView(ctx).apply {
            text = label
            setTextColor(UiColors.TEXT_MUTED)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, ctx.dp(12), 0, 0)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

fun makeErrorView(ctx: Context, config: UiConfig, message: String, onRetry: () -> Unit): LinearLayout =
    LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
        addView(TextView(ctx).apply {
            text = message
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 15f * config.textScale
            weight(600)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, ctx.dp(18))
        })
        addView(Button(ctx).apply {
            text = "Retry"
            tag = "action:retry"
            contentDescription = "Retry"
            setTextColor(Color.WHITE)
            textSize = 15f * config.textScale
            weight(700)
            isAllCaps = false
            stateListAnimator = null
            background = accentButtonBg(ctx)
            minimumHeight = ctx.dp(config.minTouchDp)
            setPadding(ctx.dp(32), ctx.dp(8), ctx.dp(32), ctx.dp(8))
            setOnClickListener { onRetry() }
        })
    }
