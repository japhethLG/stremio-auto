package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.stremioauto.data.AddonDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AddonsPage(
    private val ctx: Context,
    private val navigator: Navigator,
) : Page {
    override val pageId: String = "addons"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repo = navigator.app.repository
    private var loadJob: Job? = null

    private val urlInput = EditText(ctx).apply {
        tag = "addons:url_input"
        hint = "https://.../manifest.json"
        contentDescription = "Addon manifest URL"
        setHintTextColor(UiColors.TEXT_MUTED)
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 14f
        isSingleLine = true
        background = roundedBg(UiColors.SURFACE_ELEVATED, 10, ctx, strokeColor = UiColors.BORDER, strokeDp = 1)
        setPadding(ctx.dp(12), ctx.dp(10), ctx.dp(12), ctx.dp(10))
    }

    private val statusTv = TextView(ctx).apply {
        tag = "addons:status"
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 12.5f
        setPadding(0, ctx.dp(8), 0, 0)
        visibility = View.GONE
    }

    private val addBtn = Button(ctx).apply {
        tag = "addons:add_btn"
        text = "Install"
        contentDescription = "Install addon"
        setTextColor(Color.WHITE)
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = accentButtonBg(ctx, 10)
        setPadding(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8))
        setOnClickListener {
            val url = urlInput.text.toString().trim()
            statusTv.visibility = View.GONE
            scope.launch {
                try {
                    val added = repo.addAddonByUrl(url)
                    urlInput.setText("")
                    statusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
                    statusTv.text = "Installed ${added.manifest.name}"
                    statusTv.visibility = View.VISIBLE
                    loadAddons()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    statusTv.setTextColor(UiColors.ERROR)
                    statusTv.text = t.message ?: "Failed to install addon"
                    statusTv.visibility = View.VISIBLE
                }
            }
        }
    }

    private val listContainer = LinearLayout(ctx).apply {
        tag = "addons:list"
        orientation = LinearLayout.VERTICAL
    }

    private val resetBtn = Button(ctx).apply {
        tag = "addons:reset_btn"
        text = "Reset to account / defaults"
        contentDescription = "Reset addons"
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = roundedBg(UiColors.SURFACE_ELEVATED, 10, ctx, strokeColor = UiColors.BORDER, strokeDp = 1)
        setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))
        setOnClickListener {
            repo.resetAddons()
            statusTv.visibility = View.GONE
            loadAddons()
        }
    }

    private val scrollView = ScrollView(ctx).apply {
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(24))

            // Install card
            val installCard = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(ctx, radiusDp = 12)
                setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
                addView(TextView(ctx).apply {
                    text = "Install Addon by URL"
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, 0, 0, ctx.dp(8))
                })
                val inputRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(urlInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(addBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = ctx.dp(8)
                    })
                }
                addView(inputRow)
                addView(statusTv)
            }
            addView(installCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ctx.dp(14)
            })

            addView(TextView(ctx).apply {
                text = "Installed Addons"
                setTextColor(UiColors.ACCENT_LIGHT)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setPadding(ctx.dp(2), 0, ctx.dp(2), ctx.dp(8))
            })
            addView(listContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = ctx.dp(10)
            })
        }
        addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override val view: View = LinearLayout(ctx).apply {
        tag = "page:addons"
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(UiColors.BG)
        addView(scrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    override fun onShown() {
        loadAddons()
    }

    private fun loadAddons() {
        loadJob?.cancel()
        if (listContainer.childCount == 0) {
            listContainer.addView(TextView(ctx).apply {
                text = "Loading addons…"
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 13.5f
                setPadding(ctx.dp(4), ctx.dp(8), ctx.dp(4), ctx.dp(8))
            })
        }
        loadJob = scope.launch {
            val addons = try {
                repo.addons(forceRefresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                navigator.app.settings.customAddons()
            }
            listContainer.removeAllViews()
            if (addons.isEmpty()) {
                listContainer.addView(TextView(ctx).apply {
                    text = "No addons installed. Paste a manifest URL above to add one."
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 13.5f
                    setPadding(ctx.dp(4), ctx.dp(10), ctx.dp(4), ctx.dp(10))
                })
                return@launch
            }
            addons.forEach { addon ->
                listContainer.addView(buildAddonCard(addon))
            }
        }
    }

    private fun buildAddonCard(addon: AddonDescriptor): View {
        val m = addon.manifest
        return LinearLayout(ctx).apply {
            tag = "addons:card:${m.id}"
            orientation = LinearLayout.VERTICAL
            background = cardBg(ctx, radiusDp = 12)
            setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(10) }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(ctx).apply {
                    text = m.name
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 15f
                    setTypeface(null, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                if (m.version.isNotBlank()) {
                    addView(
                        pillBadge(ctx, "v${m.version}", UiColors.SURFACE_ELEVATED, UiColors.TEXT_SECONDARY, 10f),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = ctx.dp(6)
                        },
                    )
                }
                addView(Button(ctx).apply {
                    tag = "addons:remove:${m.id}"
                    text = "Remove"
                    contentDescription = "Remove ${m.name}"
                    setTextColor(UiColors.ERROR)
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    isAllCaps = false
                    setBackgroundColor(Color.TRANSPARENT)
                    setPadding(ctx.dp(8), ctx.dp(4), ctx.dp(4), ctx.dp(4))
                    setOnClickListener {
                        repo.removeAddon(addon.transportUrl)
                        loadAddons()
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = ctx.dp(4)
                })
            }
            addView(topRow)

            if (m.description.isNotBlank()) {
                addView(TextView(ctx).apply {
                    text = m.description
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 12.5f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ctx.dp(4), 0, 0)
                })
            }

            val resources = m.parsedResources().map { it.name }.distinct().take(4)
            val types = m.types.distinct().take(3)
            if (resources.isNotEmpty() || types.isNotEmpty()) {
                val pillsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, ctx.dp(8), 0, 0)
                }
                resources.forEach { r ->
                    pillsRow.addView(
                        pillBadge(ctx, r.replaceFirstChar { it.uppercase() }, UiColors.BADGE_VIOLET_BG, UiColors.BADGE_VIOLET_TEXT, 10f),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = ctx.dp(5)
                        },
                    )
                }
                types.forEach { t ->
                    pillsRow.addView(
                        pillBadge(ctx, t.replaceFirstChar { it.uppercase() }, UiColors.BADGE_CYAN_BG, UiColors.BADGE_CYAN_TEXT, 10f),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = ctx.dp(5)
                        },
                    )
                }
                addView(pillsRow)
            }
        }
    }

    override fun scrollBy(dx: Int, dy: Int) {
        scrollView.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }
}
