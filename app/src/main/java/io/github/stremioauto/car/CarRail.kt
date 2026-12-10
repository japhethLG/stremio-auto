package io.github.stremioauto.car

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.stremioauto.R
import io.github.stremioauto.ui.BrowseTab
import io.github.stremioauto.ui.LogoMarkView
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.weight

/**
 * The left navigation rail of Stremio's landscape layout: the logo, then Search, Home, Discover
 * and Library. Shown on the section roots; detail and stream pages take the full width.
 */
class CarRail(
    private val ctx: Context,
    onSearch: () -> Unit,
    private val onTab: (BrowseTab) -> Unit,
) {
    private val items = mutableMapOf<BrowseTab, Pair<ImageView, TextView>>()

    val view: LinearLayout = LinearLayout(ctx).apply {
        tag = "car:rail"
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundColor(UiColors.NAV_BG)
        setPadding(ctx.dp(6), ctx.dp(14), ctx.dp(6), ctx.dp(10))
        addView(LogoMarkView(ctx), LinearLayout.LayoutParams(ctx.dp(40), ctx.dp(40)).apply { bottomMargin = ctx.dp(14) })
        addView(item("rail:search", R.drawable.ic_search, "Search", null) { onSearch() })
        addView(item("rail:home", R.drawable.ic_home, "Home", BrowseTab.HOME) { onTab(BrowseTab.HOME) })
        addView(item("rail:discover", R.drawable.ic_nav_discover, "Discover", BrowseTab.DISCOVER) { onTab(BrowseTab.DISCOVER) })
        addView(item("rail:library", R.drawable.ic_nav_library, "Library", BrowseTab.LIBRARY) { onTab(BrowseTab.LIBRARY) })
    }

    private fun item(tagName: String, iconRes: Int, label: String, tab: BrowseTab?, onClick: () -> Unit): View {
        val icon = ImageView(ctx).apply {
            setImageResource(iconRes)
            setColorFilter(UiColors.TEXT_MUTED)
        }
        val tv = TextView(ctx).apply {
            text = label
            textSize = 11.5f
            setTextColor(UiColors.TEXT_MUTED)
            weight(600)
            gravity = Gravity.CENTER
            setSingleLine(true)
            includeFontPadding = false
            setPadding(0, ctx.dp(4), 0, 0)
        }
        if (tab != null) items[tab] = icon to tv
        return LinearLayout(ctx).apply {
            tag = tagName
            contentDescription = label
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = ctx.dp(60)
            background = pressableBg(roundedBg(Color.TRANSPARENT, 14, ctx), 14, ctx)
            addView(icon, LinearLayout.LayoutParams(ctx.dp(26), ctx.dp(26)))
            addView(tv)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ctx.dp(4)
            }
        }
    }

    fun select(tab: BrowseTab) {
        for ((t, v) in items) {
            val sel = t == tab
            v.first.setColorFilter(if (sel) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            v.second.setTextColor(if (sel) UiColors.TEXT_PRIMARY else UiColors.TEXT_MUTED)
            v.second.weight(if (sel) 700 else 600)
        }
    }
}
