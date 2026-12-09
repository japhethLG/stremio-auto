package io.github.stremioauto

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.session.MediaController
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.ui.AddonsPage
import io.github.stremioauto.ui.BoardMode
import io.github.stremioauto.ui.BoardPage
import io.github.stremioauto.ui.Navigator
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.UiConfig
import io.github.stremioauto.ui.UiModeKind
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.roundedBg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private enum class PhoneTab { BOARD, DISCOVER, LIBRARY, ADDONS }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: AppGraph.Container
    private lateinit var bannersContainer: LinearLayout
    private lateinit var navigator: Navigator
    private lateinit var remoteBar: RemoteBar
    private lateinit var searchInput: EditText

    private var activeTab: PhoneTab = PhoneTab.BOARD
    private var signInBannerDismissed = false
    private val navTabViews = mutableMapOf<PhoneTab, Triple<View, ImageView, TextView>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = AppGraph.get(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG)
            fitsSystemWindows = true
        }

        // Top app bar with Stremio brand badge
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiColors.SURFACE)
            setPadding(dp(16), dp(10), dp(8), dp(10))

            addView(FrameLayout(this@MainActivity).apply {
                background = accentButtonBg(this@MainActivity, 9)
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_play_arrow)
                    setColorFilter(Color.WHITE)
                }, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                marginEnd = dp(10)
            })

            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.app_name)
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 18.5f
                setTypeface(null, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(ImageButton(this@MainActivity).apply {
                tag = "phone:settings"
                contentDescription = getString(R.string.settings)
                setImageResource(R.drawable.ic_settings)
                setColorFilter(UiColors.TEXT_PRIMARY)
                setBackgroundColor(Color.TRANSPARENT)
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
            })
        }
        root.addView(topBar)
        root.addView(View(this).apply { setBackgroundColor(UiColors.BORDER) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        bannersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(bannersContainer)

        // Search bar
        searchInput = EditText(this).apply {
            tag = "phone:search_input"
            hint = getString(R.string.search_hint)
            contentDescription = getString(R.string.search_hint)
            setHintTextColor(UiColors.TEXT_MUTED)
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 14.5f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = roundedBg(UiColors.SURFACE_ELEVATED, 12, this@MainActivity, strokeColor = UiColors.BORDER, strokeDp = 1)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    submitSearch()
                    true
                } else {
                    false
                }
            }
        }
        val searchBtn = Button(this).apply {
            tag = "phone:search_btn"
            text = getString(R.string.search)
            contentDescription = getString(R.string.search)
            setTextColor(Color.WHITE)
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            isAllCaps = false
            background = accentButtonBg(this@MainActivity, 12)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setOnClickListener { submitSearch() }
        }
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiColors.SURFACE)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(searchBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }
        root.addView(searchRow)

        val navContainer = FrameLayout(this).apply { tag = "phone:nav_container" }
        root.addView(navContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val controller = MediaController(this, CarLink.mediaSession(this).sessionToken)
        remoteBar = RemoteBar(this, controller)
        root.addView(remoteBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Bottom Navigation Bar (Stremio mobile parity: Board / Discover / Library / Addons)
        root.addView(View(this).apply { setBackgroundColor(UiColors.BORDER) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        val bottomNav = LinearLayout(this).apply {
            tag = "phone:bottom_nav"
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiColors.SURFACE)
            setPadding(dp(4), dp(4), dp(4), dp(6))
            addView(makeNavTab(PhoneTab.BOARD, "nav:board", R.drawable.ic_home, getString(R.string.nav_board)))
            addView(makeNavTab(PhoneTab.DISCOVER, "nav:discover", R.drawable.ic_explore, getString(R.string.nav_discover)))
            addView(makeNavTab(PhoneTab.LIBRARY, "nav:library", R.drawable.ic_video_library, getString(R.string.nav_library)))
            addView(makeNavTab(PhoneTab.ADDONS, "nav:addons", R.drawable.ic_extension, getString(R.string.nav_addons)))
        }
        root.addView(bottomNav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)

        val config = UiConfig(
            kind = UiModeKind.PHONE,
            onStream = { req -> onStreamSelected(req) },
        )
        navigator = Navigator(this, navContainer, config, app)
        navigator.openBoard(BoardMode.HOME)
        updateNavTabHighlight()
    }

    private fun makeNavTab(tab: PhoneTab, tagName: String, iconRes: Int, label: String): View {
        val indicator = View(this).apply {
            background = roundedBg(UiColors.ACCENT, 2, this@MainActivity)
        }
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        }
        navTabViews[tab] = Triple(indicator, icon, tv)

        return LinearLayout(this).apply {
            tag = tagName
            contentDescription = label
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(indicator, LinearLayout.LayoutParams(dp(26), dp(3)).apply { bottomMargin = dp(4) })
            addView(icon, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(tv)
            setOnClickListener { selectTab(tab) }
        }
    }

    private fun selectTab(tab: PhoneTab) {
        activeTab = tab
        updateNavTabHighlight()
        when (tab) {
            PhoneTab.BOARD -> switchToBoard(BoardMode.HOME)
            PhoneTab.DISCOVER -> switchToBoard(BoardMode.DISCOVER)
            PhoneTab.LIBRARY -> switchToBoard(BoardMode.LIBRARY)
            PhoneTab.ADDONS -> {
                if (navigator.current is AddonsPage) {
                    navigator.current?.onShown()
                } else {
                    navigator.openAddons()
                }
            }
        }
    }

    private fun switchToBoard(mode: BoardMode) {
        navigator.popToRoot()
        val cur = navigator.current
        if (cur is BoardPage) {
            cur.setMode(mode)
        } else {
            navigator.openBoard(mode)
        }
    }

    private fun updateNavTabHighlight() {
        for ((tab, triple) in navTabViews) {
            val selected = tab == activeTab
            val (indicator, icon, tv) = triple
            indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            icon.setColorFilter(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            tv.setTextColor(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
        }
    }

    private fun submitSearch() {
        val q = searchInput.text.toString().trim()
        if (q.isNotEmpty()) {
            navigator.openSearch(q)
        }
    }

    private fun onStreamSelected(request: PlayRequest) {
        CarLink.playInCar(this, request)
        remoteBar.refreshNow()
    }

    override fun onStart() {
        super.onStart()
        remoteBar.setUiVisible(true)
    }

    override fun onStop() {
        remoteBar.setUiVisible(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshBanners()
        remoteBar.refreshNow()
        val cur = navigator.current
        if (cur is BoardPage) {
            cur.refresh(preserveSelection = true)
        } else {
            cur?.onShown()
        }
    }

    private fun refreshBanners() {
        bannersContainer.removeAllViews()

        if (app.settings.torrentServerWarned) {
            scope.launch {
                val reachable = app.repository.isStreamingServerReachable()
                if (!reachable) {
                    bannersContainer.removeAllViews()
                    bannersContainer.addView(
                        makeBanner(
                            tagName = "banner:server",
                            accentColor = UiColors.BADGE_AMBER_TEXT,
                            text = "Streaming server (${app.settings.serverUrl}) unreachable.",
                            actionLabel = "Configure",
                            onAction = { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) },
                            onDismiss = {
                                app.settings.torrentServerWarned = false
                                refreshBanners()
                            },
                        ),
                    )
                } else {
                    app.settings.torrentServerWarned = false
                    showPrimaryIdleBanner()
                }
            }
            return
        }
        showPrimaryIdleBanner()
    }

    private fun showPrimaryIdleBanner() {
        bannersContainer.removeAllViews()
        if (!app.account.isSignedIn && !signInBannerDismissed) {
            bannersContainer.addView(
                makeBanner(
                    tagName = "banner:signin",
                    accentColor = UiColors.ACCENT_LIGHT,
                    text = "Sign in to sync addons & library across devices",
                    actionLabel = "Sign in",
                    onAction = { startActivity(Intent(this, SettingsActivity::class.java)) },
                    onDismiss = {
                        signInBannerDismissed = true
                        refreshBanners()
                    },
                ),
            )
            return
        }

        if (InstallCheck.shouldWarnNow(this, app.settings)) {
            val kingInstalled = InstallCheck.isKingInstalled(this)
            val msg = if (kingInstalled) {
                "Reinstall via KingInstaller or enable AA Unknown sources for car display."
            } else {
                "Enable AA Unknown sources or use KingInstaller to show in car."
            }
            bannersContainer.addView(
                makeBanner(
                    tagName = "banner:install",
                    accentColor = UiColors.BADGE_AMBER_TEXT,
                    text = msg,
                    actionLabel = if (kingInstalled) "KingInstaller" else "Setup",
                    onAction = {
                        val intent = packageManager.getLaunchIntentForPackage(InstallCheck.KING_PACKAGE)
                            ?: Intent(Intent.ACTION_VIEW, Uri.parse(InstallCheck.KING_RELEASES))
                        runCatching { startActivity(intent) }
                    },
                    onDismiss = {
                        app.settings.installIgnoredAt = InstallCheck.installedAt(this)
                        refreshBanners()
                    },
                ),
            )
        }
    }

    private fun makeBanner(
        tagName: String,
        accentColor: Int,
        text: String,
        actionLabel: String,
        onAction: () -> Unit,
        onDismiss: (() -> Unit)? = null,
    ): View = FrameLayout(this).apply {
        setPadding(dp(12), dp(6), dp(12), dp(2))
        addView(LinearLayout(this@MainActivity).apply {
            tag = tagName
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(UiColors.SURFACE_ELEVATED, 10, this@MainActivity, strokeColor = UiColors.BORDER, strokeDp = 1)
            setPadding(dp(0), dp(6), dp(6), dp(6))

            addView(View(this@MainActivity).apply {
                background = roundedBg(accentColor, 2, this@MainActivity)
            }, LinearLayout.LayoutParams(dp(3), dp(28)).apply {
                marginStart = dp(6)
                marginEnd = dp(10)
            })

            addView(TextView(this@MainActivity).apply {
                this.text = text
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 12.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(Button(this@MainActivity).apply {
                this.text = actionLabel
                setTextColor(Color.WHITE)
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                isAllCaps = false
                minimumHeight = dp(32)
                minHeight = dp(32)
                background = accentButtonBg(this@MainActivity, 8)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setOnClickListener { onAction() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })

            if (onDismiss != null) {
                addView(ImageButton(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_close)
                    setColorFilter(UiColors.TEXT_MUTED)
                    contentDescription = "Dismiss"
                    setBackgroundColor(Color.TRANSPARENT)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    setOnClickListener { onDismiss() }
                }, LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                    marginStart = dp(2)
                })
            }
        })
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!navigator.pop()) {
            if (activeTab != PhoneTab.BOARD) {
                selectTab(PhoneTab.BOARD)
                return
            }
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        remoteBar.release()
        navigator.releaseAll()
    }
}
