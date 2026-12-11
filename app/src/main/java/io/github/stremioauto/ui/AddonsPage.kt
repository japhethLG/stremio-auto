package io.github.stremioauto.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import io.github.stremioauto.R
import io.github.stremioauto.data.AddonClient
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
    private var promptJob: Job? = null

    private val urlInput = EditText(ctx).apply {
        tag = "addons:url_input"
        hint = "https://.../manifest.json"
        contentDescription = "Addon manifest URL"
        setHintTextColor(UiColors.TEXT_MUTED)
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 14.5f
        isSingleLine = true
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
                    val wasInstalled = addonsCache.any { it.manifest.id.isNotBlank() }
                    val prevIds = addonsCache.map { it.manifest.id }.toSet()
                    val added = repo.addAddonByUrl(url)
                    urlInput.setText("")
                    val updated = wasInstalled && added.manifest.id in prevIds
                    statusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
                    statusTv.text = if (updated) "Updated ${added.manifest.name}" else "Installed ${added.manifest.name}"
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
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 13.5f
        weight(700)
        isAllCaps = false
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

            // Install from a URL (or deep link captured from addon configure pages)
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

    // In-app Stremio-style overlay dialog for stremio:// install & reconfigure links
    private val dialogCard = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        isClickable = true
        background = roundedBg(UiColors.SURFACE, 20, ctx, strokeColor = UiColors.BORDER_SUBTLE, strokeDp = 1)
        setPadding(ctx.dp(20), ctx.dp(20), ctx.dp(20), ctx.dp(20))
    }

    private val dialogOverlay = FrameLayout(ctx).apply {
        tag = "addons:install_dialog"
        setBackgroundColor(0xB3000000.toInt())
        isClickable = true
        visibility = View.GONE
        setOnClickListener { dismissInstallDialog() }
        addView(
            dialogCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                marginStart = ctx.dp(20)
                marginEnd = ctx.dp(20)
            },
        )
    }

    override val view: View = FrameLayout(ctx).apply {
        tag = "page:addons"
        background = appBackground(ctx)
        addView(scrollView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(dialogOverlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    override fun onShown() {
        loadAddons()
    }

    override fun onBack(): Boolean {
        if (dialogOverlay.visibility == View.VISIBLE) {
            dismissInstallDialog()
            return true
        }
        return false
    }

    /**
     * Fetches the addon manifest for [rawUrl] and presents an in-app Install / Update confirmation
     * dialog (triggered by `stremio://` deep links or pasting an addon URL in the search bar).
     */
    fun promptInstallFromUrl(rawUrl: String) {
        promptJob?.cancel()
        showDialogLoading(rawUrl)
        promptJob = scope.launch {
            try {
                val current = if (addonsCache.isNotEmpty()) {
                    addonsCache
                } else {
                    runCatching { repo.addons(forceRefresh = false) }.getOrDefault(navigator.app.settings.customAddons())
                }
                val descriptor = repo.fetchAddonDescriptor(rawUrl)
                val existingSameId = current.firstOrNull { it.manifest.id == descriptor.manifest.id }
                showDialogPreview(descriptor, existingSameId)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                urlInput.setText(rawUrl)
                showDialogError(t.message ?: "Failed to load addon manifest")
            }
        }
    }

    private fun dismissInstallDialog() {
        promptJob?.cancel()
        dialogOverlay.visibility = View.GONE
        dialogCard.removeAllViews()
    }

    private fun showDialogLoading(rawUrl: String) {
        dialogCard.removeAllViews()
        dialogCard.addView(TextView(ctx).apply {
            text = "Loading addon"
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 18f
            weight(700)
        })
        dialogCard.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ctx.dp(16), 0, ctx.dp(16))
            addView(ProgressBar(ctx).apply {
                indeterminateTintList = ColorStateList.valueOf(UiColors.ACCENT_LIGHT)
            }, LinearLayout.LayoutParams(ctx.dp(28), ctx.dp(28)))
            addView(TextView(ctx).apply {
                text = rawUrl
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 13f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setPadding(ctx.dp(12), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })
        dialogCard.addView(dialogOutlinedButton("Cancel", "addons:dialog_cancel") { dismissInstallDialog() })
        dialogOverlay.visibility = View.VISIBLE
    }

    private fun showDialogError(message: String) {
        dialogCard.removeAllViews()
        dialogCard.addView(TextView(ctx).apply {
            text = "Couldn't load addon"
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 18f
            weight(700)
        })
        dialogCard.addView(TextView(ctx).apply {
            tag = "addons:dialog_error"
            text = message
            setTextColor(UiColors.ERROR)
            textSize = 14f
            setPadding(0, ctx.dp(10), 0, ctx.dp(18))
        })
        dialogCard.addView(dialogOutlinedButton("Close", "addons:dialog_cancel") { dismissInstallDialog() })
        dialogOverlay.visibility = View.VISIBLE
    }

    private fun showDialogPreview(descriptor: AddonDescriptor, existingSameId: AddonDescriptor?) {
        val m = descriptor.manifest
        val isUpdate = existingSameId != null
        val configRequired = m.isConfigurationRequired && !isUpdate

        dialogCard.removeAllViews()

        // Header: logo tile + name + version + types
        val tile = buildLogoTile(m.logo)
        val infoCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(14), 0, 0, 0)
            addView(TextView(ctx).apply {
                tag = "addons:dialog_name"
                text = m.name
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 18f
                weight(700)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val metaLine = listOfNotNull(
                m.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                typeNames(m.types).takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (metaLine.isNotBlank()) {
                addView(TextView(ctx).apply {
                    text = metaLine
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 13.5f
                    setPadding(0, ctx.dp(4), 0, 0)
                })
            }
        }
        dialogCard.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tile, LinearLayout.LayoutParams(ctx.dp(50), ctx.dp(50)))
            addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        })

        if (m.description.isNotBlank()) {
            dialogCard.addView(TextView(ctx).apply {
                text = m.description
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 14f
                maxLines = 5
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ctx.dp(14), 0, 0)
            })
        }

        if (isUpdate) {
            dialogCard.addView(TextView(ctx).apply {
                tag = "addons:dialog_update_notice"
                text = "Already installed · installing will update its configuration"
                setTextColor(UiColors.BADGE_CYAN_TEXT)
                textSize = 13f
                weight(600)
                setPadding(0, ctx.dp(12), 0, 0)
            })
        } else if (configRequired) {
            dialogCard.addView(TextView(ctx).apply {
                text = "This addon must be configured before it can be installed."
                setTextColor(UiColors.WARNING_TEXT)
                textSize = 13f
                weight(600)
                setPadding(0, ctx.dp(12), 0, 0)
            })
        }

        // Action buttons
        val primaryRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ctx.dp(18), 0, 0)
        }

        if (configRequired) {
            primaryRow.addView(
                dialogAccentButton("Configure", "addons:dialog_configure") {
                    dismissInstallDialog()
                    openConfigureUrl(descriptor)
                },
                LinearLayout.LayoutParams(0, ctx.dp(48), 1f),
            )
        } else {
            if (m.isConfigurable) {
                primaryRow.addView(
                    dialogSurfaceButton("Configure", "addons:dialog_configure") {
                        dismissInstallDialog()
                        openConfigureUrl(descriptor)
                    },
                    LinearLayout.LayoutParams(0, ctx.dp(48), 1f).apply { marginEnd = ctx.dp(10) },
                )
            }
            val installLabel = if (isUpdate) "Update" else "Install"
            primaryRow.addView(
                dialogAccentButton(installLabel, "addons:dialog_install") {
                    scope.launch {
                        repo.installAddon(descriptor, replaceSameId = true)
                        dismissInstallDialog()
                        statusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
                        statusTv.text = if (isUpdate) "Updated ${m.name}" else "Installed ${m.name}"
                        statusTv.visibility = View.VISIBLE
                        loadAddons()
                    }
                },
                LinearLayout.LayoutParams(0, ctx.dp(48), 1f),
            )
        }
        dialogCard.addView(primaryRow)
        dialogCard.addView(
            dialogOutlinedButton("Cancel", "addons:dialog_cancel") { dismissInstallDialog() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(46)).apply {
                topMargin = ctx.dp(10)
            },
        )
        dialogOverlay.visibility = View.VISIBLE
    }

    private fun dialogAccentButton(label: String, tagName: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(Color.WHITE)
        textSize = 15f
        weight(700)
        gravity = Gravity.CENTER
        background = accentButtonBg(ctx, 26)
        setOnClickListener { onClick() }
    }

    private fun dialogSurfaceButton(label: String, tagName: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 15f
        weight(700)
        gravity = Gravity.CENTER
        background = pressableBg(roundedBg(UiColors.SURFACE_ALT, 26, ctx), 26, ctx)
        setOnClickListener { onClick() }
    }

    private fun dialogOutlinedButton(label: String, tagName: String, onClick: () -> Unit): TextView = TextView(ctx).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 14.5f
        weight(700)
        gravity = Gravity.CENTER
        background = pressableBg(outlinedBg(ctx, 26), 26, ctx)
        setOnClickListener { onClick() }
    }

    private fun openConfigureUrl(addon: AddonDescriptor) {
        val url = AddonClient.configureUrl(addon.transportUrl)
        val hook = configureUrlHandler
        if (hook != null) {
            hook(url)
            return
        }
        val launched = runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!launched) {
            statusTv.setTextColor(UiColors.ERROR)
            statusTv.text = "No browser found to open $url"
            statusTv.visibility = View.VISIBLE
        }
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

    private fun buildLogoTile(logoUrl: String?): FrameLayout = FrameLayout(ctx).apply {
        background = roundedBg(UiColors.SURFACE_ALT, 10, ctx)
        clipToOutline = true
        val fallback = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_extension)
            setColorFilter(Color.WHITE)
        }
        addView(fallback, FrameLayout.LayoutParams(ctx.dp(30), ctx.dp(30), Gravity.CENTER))
        if (!logoUrl.isNullOrBlank()) {
            val img = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            loadTransparent(img, logoUrl, navigator.app.imageLoader) { ok ->
                fallback.visibility = if (ok) View.GONE else View.VISIBLE
            }
        }
    }

    /** Stremio's addon card: icon tile, name with a tick, its types, the version, description, Configure (when supported) and Uninstall. */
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

            val tile = buildLogoTile(m.logo)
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
                        tag = "addons:version:${m.id}"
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

            val uninstallBtn = TextView(ctx).apply {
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
            }

            if (m.isConfigurable) {
                val configureBtn = LinearLayout(ctx).apply {
                    tag = "addons:configure:${m.id}"
                    contentDescription = "Configure ${m.name}"
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    background = pressableBg(roundedBg(UiColors.SURFACE_ALT, 26, ctx), 26, ctx)
                    addView(ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_nav_settings)
                        setColorFilter(UiColors.TEXT_PRIMARY)
                    }, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginEnd = ctx.dp(8) })
                    addView(TextView(ctx).apply {
                        text = "Configure"
                        setTextColor(UiColors.TEXT_PRIMARY)
                        textSize = 15f
                        weight(700)
                        includeFontPadding = false
                    })
                    setOnClickListener { openConfigureUrl(addon) }
                }
                val actionRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    addView(configureBtn, LinearLayout.LayoutParams(0, ctx.dp(50), 1f).apply { marginEnd = ctx.dp(10) })
                    addView(uninstallBtn, LinearLayout.LayoutParams(0, ctx.dp(50), 1f))
                }
                addView(actionRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(50)).apply {
                    topMargin = ctx.dp(18)
                })
            } else {
                addView(uninstallBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(50)).apply {
                    topMargin = ctx.dp(18)
                })
            }
        }
    }

    override fun scrollBy(dx: Int, dy: Int) {
        scrollView.scrollBy(0, dy)
    }

    override fun release() {
        scope.cancel()
    }

    companion object {
        /** Optional hook for E2E tests to capture the browser Configure URL without leaving the app. */
        @Volatile
        var configureUrlHandler: ((String) -> Unit)? = null
    }
}
