package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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
    val BG = Color.parseColor("#0F0E17")
    val SURFACE = Color.parseColor("#1B1928")
    val SURFACE_ALT = Color.parseColor("#262338")
    val SURFACE_SELECTED = Color.parseColor("#7B5BF5")
    val ACCENT = Color.parseColor("#7B5BF5")
    val ACCENT_LIGHT = Color.parseColor("#B49BFF")
    val TEXT_PRIMARY = Color.parseColor("#F5F5FA")
    val TEXT_SECONDARY = Color.parseColor("#B0AEC4")
    val TEXT_MUTED = Color.parseColor("#75738A")
    val ERROR = Color.parseColor("#EF5350")
    val WARNING_BG = Color.parseColor("#3B2C12")
    val WARNING_TEXT = Color.parseColor("#FFCA6A")
    val PLACEHOLDER = Color.parseColor("#242136")
}

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun roundedBg(fillColor: Int, radiusDp: Int, context: Context, strokeColor: Int? = null, strokeDp: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) setStroke(context.dp(strokeDp), strokeColor)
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
        addView(ProgressBar(ctx))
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
            background = roundedBg(UiColors.ACCENT, 8, ctx)
            minimumHeight = ctx.dp(config.minTouchDp)
            setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), ctx.dp(8))
            setOnClickListener { onRetry() }
        })
    }
