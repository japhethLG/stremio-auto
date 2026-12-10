package io.github.stremioauto.ui

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.stremioauto.R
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
        textSize = 13.5f
        isSingleLine = true
        textSize = 14.5f
        background = outlinedBg(ctx, 12)
        setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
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
        weight(700)
        isAllCaps = false
        background = accentButtonBg(ctx, 24)
        minimumHeight = ctx.dp(48)
        minHeight = ctx.dp(48)
        setPadding(ctx.dp(22), ctx.dp(4), ctx.dp(22), ctx.dp(4))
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
        weight(700)
        isAllCaps = false
        setTextColor(UiColors.TEXT_SECONDARY)
        background = pressableBg(outlinedBg(ctx, 26), 26, ctx)
        minimumHeight = ctx.dp(52)
        setPadding(ctx.dp(16), ctx.dp(10), ctx.dp(16), ctx.dp(10))
        setOnClickListener {
            repo.resetAddons()
            statusTv.visibility = View.GONE
            loadAddons()
        }
    }

    private var addonsCache: List<AddonDescriptor> = emptyList()
    private var typeFilter = "all"
    private val filterTabs = TabPills(ctx, navigator.config, "addons_filter:") { id ->
        typeFilter = id
        renderList()
    }.apply {
        set(listOf(TabPills.Tab("all", "All"), TabPills.Tab("movie", "Movies"), TabPills.Tab("series", "Series")), "all")
    }

    private val scrollView = ScrollView(ctx).apply {
        clipToPadding = false
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(14), ctx.dp(4), ctx.dp(14), ctx.dp(36))

            addView(filterTabs.view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ctx.dp(14)
            })

            // Install from a URL: the official app does this by pasting into search.
            val installCard = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(UiColors.SURFACE_ELEVATED, 16, ctx)
                setPadding(ctx.dp(16), ctx.dp(14), ctx.dp(16), ctx.dp(16))
                addView(TextView(ctx).apply {
                    text = "Add addon"
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 17f
                    weight(700)
                })
                addView(TextView(ctx).apply {
                    text = "Paste a manifest URL, a Torrentio configure link or a stremio:// link"
                    setTextColor(UiColors.TEXT_MUTED)
                    textSize = 13.5f
                    setPadding(0, ctx.dp(3), 0, ctx.dp(12))
                })
                val inputRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(urlInput, LinearLayout.LayoutParams(0, ctx.dp(48), 1f))
                    addView(addBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, ctx.dp(48)).apply {
                        marginStart = ctx.dp(10)
                    })
                }
                addView(inputRow)
                addView(statusTv)
            }
            addView(installCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ctx.dp(16)
            })

            addView(listContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(52)).apply {
                topMargin = ctx.dp(8)
            })
        }
        addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override val view: View = LinearLayout(ctx).apply {
        tag = "page:addons"
        orientation = LinearLayout.VERTICAL
        background = appBackground(ctx)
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
                textSize = 14.5f
                setPadding(ctx.dp(4), ctx.dp(8), ctx.dp(4), ctx.dp(8))
            })
        }
        loadJob = scope.launch {
            addonsCache = try {
                repo.addons(forceRefresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                navigator.app.settings.customAddons()
            }
            renderList()
        }
    }

    private fun renderList() {
        listContainer.removeAllViews()
        val shown = addonsCache.filter { typeFilter == "all" || typeFilter in it.manifest.types }
        if (shown.isEmpty()) {
            listContainer.addView(TextView(ctx).apply {
                text = if (addonsCache.isEmpty()) "No addons installed. Paste a manifest URL above to add one." else "No addons for this type."
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 14.5f
                setPadding(ctx.dp(4), ctx.dp(10), ctx.dp(4), ctx.dp(10))
            })
            return
        }
        shown.forEach { listContainer.addView(buildAddonCard(it)) }
    }

    private fun typeNames(types: List<String>): String = types.distinct().joinToString(", ") { t ->
        when (t.lowercase()) {
            "movie" -> "Movies"
            "series" -> "Series"
            "channel" -> "Channels"
            "tv" -> "TV"
            else -> t.replaceFirstChar { it.uppercase() }
        }
    }

    /** Stremio's addon card: icon tile, name with a tick, its types, the version, description, Uninstall. */
    private fun buildAddonCard(addon: AddonDescriptor): View {
        val m = addon.manifest
        return LinearLayout(ctx).apply {
            tag = "addons:card:${m.id}"
            orientation = LinearLayout.VERTICAL
            background = roundedBg(UiColors.SURFACE_ELEVATED, 16, ctx)
            setPadding(ctx.dp(16), ctx.dp(16), ctx.dp(16), ctx.dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(16) }

            val tile = FrameLayout(ctx).apply {
                background = roundedBg(UiColors.SURFACE_ALT, 10, ctx)
                clipToOutline = true
                val fallback = ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_extension)
                    setColorFilter(Color.WHITE)
                }
                addView(fallback, FrameLayout.LayoutParams(ctx.dp(30), ctx.dp(30), Gravity.CENTER))
                if (!m.logo.isNullOrBlank()) {
                    val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                    loadTransparent(img, m.logo, navigator.app.imageLoader) { ok ->
                        fallback.visibility = if (ok) View.GONE else View.VISIBLE
                    }
                }
            }
            val nameRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(ctx).apply {
                    text = m.name
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 18f
                    weight(700)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    includeFontPadding = false
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { weight = 0f; width = LinearLayout.LayoutParams.WRAP_CONTENT })
                addView(ImageView(ctx).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(UiColors.TEXT_PRIMARY)
                    background = ovalBg(UiColors.SURFACE_ALT)
                    setPadding(ctx.dp(5), ctx.dp(5), ctx.dp(5), ctx.dp(5))
                }, LinearLayout.LayoutParams(ctx.dp(26), ctx.dp(26)).apply { marginStart = ctx.dp(10) })
                addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
                if (m.version.isNotBlank()) {
                    addView(TextView(ctx).apply {
                        text = "v${m.version}"
                        setTextColor(UiColors.TEXT_SECONDARY)
                        textSize = 13.5f
                        weight(700)
                    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = ctx.dp(8)
                    })
                }
            }
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(14), 0, 0, 0)
                addView(nameRow)
                val types = typeNames(m.types)
                if (types.isNotBlank()) {
                    addView(TextView(ctx).apply {
                        text = types
                        setTextColor(UiColors.TEXT_SECONDARY)
                        textSize = 15f
                        setPadding(0, ctx.dp(6), 0, 0)
                    })
                }
            }
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(tile, LinearLayout.LayoutParams(ctx.dp(50), ctx.dp(50)))
                addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            })

            if (m.description.isNotBlank()) {
                addView(TextView(ctx).apply {
                    text = m.description
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 15f
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, ctx.dp(16), 0, 0)
                })
            }

            addView(TextView(ctx).apply {
                tag = "addons:remove:${m.id}"
                text = "Uninstall"
                contentDescription = "Uninstall ${m.name}"
                setTextColor(UiColors.TEXT_MUTED)
                textSize = 15f
                weight(700)
                gravity = Gravity.CENTER
                background = pressableBg(outlinedBg(ctx, 26), 26, ctx)
                setOnClickListener {
                    repo.removeAddon(addon.transportUrl)
                    loadAddons()
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(50)).apply {
                topMargin = ctx.dp(18)
            })
        }
    }

    override fun scrollBy(dx: Int, dy: Int) {
        scrollView.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }
}
