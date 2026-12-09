package io.github.stremioauto.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import coil.ImageLoader
import coil.request.ImageRequest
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

object UiColors {
    val BG = Color.parseColor("#0A0912")
    val BG_MID = Color.parseColor("#110F22")
    val BG_END = Color.parseColor("#171330")
    val SURFACE = Color.parseColor("#131123")
    val SURFACE_GLASS = 0xCC16142A.toInt()
    val SURFACE_ELEVATED = Color.parseColor("#1B1831")
    val SURFACE_ALT = Color.parseColor("#231F3D")
    val BORDER = 0x1FFFFFFF
    val BORDER_SUBTLE = 0x14FFFFFF
    val BORDER_ACCENT = 0x809B7DFF.toInt()
    val SURFACE_SELECTED = Color.parseColor("#7B5BF5")
    val ACCENT = Color.parseColor("#7B5BF5")
    val ACCENT_START = Color.parseColor("#8D70FF")
    val ACCENT_DARK = Color.parseColor("#5D3EDB")
    val ACCENT_LIGHT = Color.parseColor("#C4B3FF")
    val PLAY_GREEN = Color.parseColor("#22B365")
    val PLAY_GREEN_START = Color.parseColor("#28C773")
    val PLAY_GREEN_DARK = Color.parseColor("#179150")
    val TEXT_PRIMARY = Color.parseColor("#F8F8FD")
    val TEXT_SECONDARY = Color.parseColor("#ABA8C4")
    val TEXT_MUTED = Color.parseColor("#73708F")
    val ERROR = Color.parseColor("#FF6B6B")
    val WARNING_BG = Color.parseColor("#302112")
    val WARNING_TEXT = Color.parseColor("#FFC566")
    val PLACEHOLDER = Color.parseColor("#18162B")

    val BADGE_GOLD_BG = Color.parseColor("#2E240B")
    val BADGE_GOLD_TEXT = Color.parseColor("#FFD452")
    val BADGE_CYAN_BG = Color.parseColor("#0D2836")
    val BADGE_CYAN_TEXT = Color.parseColor("#5CE1F5")
    val BADGE_GREEN_BG = Color.parseColor("#0E2E1F")
    val BADGE_GREEN_TEXT = Color.parseColor("#5CE697")
    val BADGE_VIOLET_BG = Color.parseColor("#241A47")
    val BADGE_VIOLET_TEXT = Color.parseColor("#C7B3FF")
    val BADGE_AMBER_BG = Color.parseColor("#332010")
    val BADGE_AMBER_TEXT = Color.parseColor("#FFB84D")
    val BADGE_HDR_BG = Color.parseColor("#2D183D")
    val BADGE_HDR_TEXT = Color.parseColor("#F48FB1")
    val BADGE_NEUTRAL_BG = Color.parseColor("#1D1A30")
    val BADGE_NEUTRAL_TEXT = Color.parseColor("#C8C5DF")
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun appBackground(context: Context): GradientDrawable =
    gradientBg(
        colors = intArrayOf(UiColors.BG, UiColors.BG_MID, UiColors.BG_END),
        orientation = GradientDrawable.Orientation.TL_BR,
        context = context,
    )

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
        ColorStateList.valueOf(0x28FFFFFF),
        normal,
        roundedBg(Color.WHITE, radiusDp, context),
    )

fun accentButtonBg(context: Context, radiusDp: Int = 12): Drawable =
    pressableBg(
        gradientBg(
            colors = intArrayOf(UiColors.ACCENT_START, UiColors.ACCENT_DARK),
            orientation = GradientDrawable.Orientation.TL_BR,
            radiusDp = radiusDp,
            context = context,
            strokeColor = 0x44FFFFFF,
            strokeDp = 1,
        ),
        radiusDp,
        context,
    )

fun playButtonBg(context: Context, radiusDp: Int = 14): Drawable =
    pressableBg(
        gradientBg(
            colors = intArrayOf(UiColors.PLAY_GREEN_START, UiColors.PLAY_GREEN_DARK),
            orientation = GradientDrawable.Orientation.TL_BR,
            radiusDp = radiusDp,
            context = context,
            strokeColor = 0x55FFFFFF,
            strokeDp = 1,
        ),
        radiusDp,
        context,
    )

fun cardBg(context: Context, radiusDp: Int = 12, selected: Boolean = false): Drawable =
    pressableBg(
        roundedBg(
            fillColor = if (selected) Color.parseColor("#211D3E") else Color.parseColor("#16142A"),
            radiusDp = radiusDp,
            context = context,
            strokeColor = if (selected) UiColors.ACCENT else UiColors.BORDER_SUBTLE,
            strokeDp = 1,
        ),
        radiusDp,
        context,
    )

fun sectionHeader(ctx: Context, label: String, textScale: Float = 1f): TextView =
    TextView(ctx).apply {
        text = label.uppercase()
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 11.5f * textScale
        letterSpacing = 0.06f
        setTypeface(null, Typeface.BOLD)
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
    setTypeface(null, Typeface.BOLD)
    includeFontPadding = false
    setSingleLine(true)
    gravity = Gravity.CENTER
    background = roundedBg(bgColor, radiusDp, ctx, strokeColor = borderColor, strokeDp = 1)
    setPadding(ctx.dp(padHDp), ctx.dp(padVDp), ctx.dp(padHDp), ctx.dp(padVDp))
}

fun styleSeekBar(seekBar: SeekBar) {
    seekBar.progressTintList = ColorStateList.valueOf(UiColors.ACCENT_START)
    seekBar.progressBackgroundTintList = ColorStateList.valueOf(0x3DFFFFFF)
    seekBar.secondaryProgressTintList = ColorStateList.valueOf(0x55C4B3FF)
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

fun makeLoadingView(ctx: Context, label: String = "Loading…"): LinearLayout =
    LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
        addView(ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(UiColors.ACCENT_LIGHT)
        })
        addView(TextView(ctx).apply {
            text = label
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 15f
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
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 15f * config.textScale
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, ctx.dp(16))
        })
        addView(Button(ctx).apply {
            text = "Retry"
            tag = "action:retry"
            contentDescription = "Retry"
            setTextColor(Color.WHITE)
            textSize = 14f * config.textScale
            setTypeface(null, Typeface.BOLD)
            isAllCaps = false
            background = accentButtonBg(ctx, 12)
            minimumHeight = ctx.dp(config.minTouchDp)
            setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), ctx.dp(8))
            setOnClickListener { onRetry() }
        })
    }
