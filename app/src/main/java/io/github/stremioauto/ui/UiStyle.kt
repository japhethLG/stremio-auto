package io.github.stremioauto.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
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
    val BG = Color.parseColor("#0B0A12")
    val SURFACE = Color.parseColor("#151324")
    val SURFACE_ELEVATED = Color.parseColor("#1E1B33")
    val SURFACE_ALT = Color.parseColor("#23203A")
    val BORDER = Color.parseColor("#2D294A")
    val BORDER_ACCENT = Color.parseColor("#9B7DFF")
    val SURFACE_SELECTED = Color.parseColor("#7B5BF5")
    val ACCENT = Color.parseColor("#7B5BF5")
    val ACCENT_START = Color.parseColor("#8A6BFF")
    val ACCENT_DARK = Color.parseColor("#5A3CD6")
    val ACCENT_LIGHT = Color.parseColor("#B8A1FF")
    val TEXT_PRIMARY = Color.parseColor("#F7F7FC")
    val TEXT_SECONDARY = Color.parseColor("#B4B1C9")
    val TEXT_MUTED = Color.parseColor("#7A7794")
    val ERROR = Color.parseColor("#FF6B6B")
    val WARNING_BG = Color.parseColor("#2C2115")
    val WARNING_TEXT = Color.parseColor("#FFCA6A")
    val PLACEHOLDER = Color.parseColor("#1C192E")

    val BADGE_GOLD_BG = Color.parseColor("#3A2E0E")
    val BADGE_GOLD_TEXT = Color.parseColor("#FFD54F")
    val BADGE_CYAN_BG = Color.parseColor("#102F3B")
    val BADGE_CYAN_TEXT = Color.parseColor("#4DD0E1")
    val BADGE_GREEN_BG = Color.parseColor("#123322")
    val BADGE_GREEN_TEXT = Color.parseColor("#66E099")
    val BADGE_VIOLET_BG = Color.parseColor("#2A1F4D")
    val BADGE_VIOLET_TEXT = Color.parseColor("#C4B0FF")
    val BADGE_AMBER_BG = Color.parseColor("#3B2810")
    val BADGE_AMBER_TEXT = Color.parseColor("#FFB74D")
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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

fun accentButtonBg(context: Context, radiusDp: Int = 12): GradientDrawable =
    gradientBg(
        colors = intArrayOf(UiColors.ACCENT_START, UiColors.ACCENT_DARK),
        orientation = GradientDrawable.Orientation.TL_BR,
        radiusDp = radiusDp,
        context = context,
        strokeColor = Color.parseColor("#A78BFF"),
        strokeDp = 1,
    )

fun cardBg(context: Context, radiusDp: Int = 12, selected: Boolean = false): GradientDrawable =
    roundedBg(
        fillColor = if (selected) UiColors.SURFACE_ELEVATED else UiColors.SURFACE,
        radiusDp = radiusDp,
        context = context,
        strokeColor = if (selected) UiColors.ACCENT else UiColors.BORDER,
        strokeDp = 1,
    )

fun pillBadge(
    ctx: Context,
    label: String,
    bgColor: Int,
    textColor: Int,
    textSizeSp: Float = 10.5f,
    borderColor: Int? = null,
): TextView = TextView(ctx).apply {
    text = label
    setTextColor(textColor)
    textSize = textSizeSp
    setTypeface(null, Typeface.BOLD)
    includeFontPadding = false
    setSingleLine(true)
    gravity = Gravity.CENTER
    background = roundedBg(bgColor, 10, ctx, strokeColor = borderColor, strokeDp = 1)
    setPadding(ctx.dp(7), ctx.dp(3), ctx.dp(7), ctx.dp(3))
}

fun styleSeekBar(seekBar: SeekBar) {
    seekBar.progressTintList = ColorStateList.valueOf(UiColors.ACCENT)
    seekBar.progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#4DFFFFFF"))
    seekBar.secondaryProgressTintList = ColorStateList.valueOf(Color.parseColor("#66B8A1FF"))
    seekBar.thumbTintList = ColorStateList.valueOf(UiColors.ACCENT_LIGHT)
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
            setPadding(0, ctx.dp(12), 0, 0)
        })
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
            background = accentButtonBg(ctx, 10)
            minimumHeight = ctx.dp(config.minTouchDp)
            setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), ctx.dp(8))
            setOnClickListener { onRetry() }
        })
    }
