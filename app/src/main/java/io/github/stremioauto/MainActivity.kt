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
import io.github.stremioauto.ui.DetailPage
import io.github.stremioauto.ui.Navigator
import io.github.stremioauto.ui.SearchResultsPage
import io.github.stremioauto.ui.StreamsPage
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.UiConfig
import io.github.stremioauto.ui.UiModeKind
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.appBackground
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.pressableBg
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
    private lateinit var brandBadge: View
    private lateinit var topBackBtn: ImageButton
    private lateinit var topTitleTv: TextView
    private lateinit var bannersContainer: LinearLayout
    private lateinit var searchRow: FrameLayout
    private lateinit var navigator: Navigator
    private lateinit var remoteBar: RemoteBar
    private lateinit var searchInput: EditText

    private var activeTab: PhoneTab = PhoneTab.BOARD
    private var signInBannerDismissed = false
    private val navTabViews = mutableMapOf<PhoneTab, Triple<FrameLayout, ImageView, TextView>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = AppGraph.get(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = appBackground(this@MainActivity)
            fitsSystemWindows = true
        }

        // Sleek context-aware Top App Bar
        brandBadge = FrameLayout(this).apply {
            background = accentButtonBg(this@MainActivity, 9)
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_play_arrow)
                setColorFilter(Color.WHITE)
            }, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
        }

        topBackBtn = ImageButton(this).apply {
            tag = "phone:back"
            contentDescription = getString(R.string.back)
            setImageResource(R.drawable.ic_arrow_back)
            setColorFilter(UiColors.TEXT_PRIMARY)
            background = pressableBg(roundedBg(0x18FFFFFF, 18, this@MainActivity), 18, this@MainActivity)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
            setOnClickListener { onBackPressed() }
        }

        topTitleTv = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xD90D0B19.toInt())
            setPadding(dp(14), dp(8), dp(10), dp(8))

            addView(brandBadge, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                marginEnd = dp(10)
            })
            addView(topBackBtn, LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginEnd = dp(10)
            })
            addView(topTitleTv, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(ImageButton(this@MainActivity).apply {
                tag = "phone:settings"
                contentDescription = getString(R.string.settings)
                setImageResource(R.drawable.ic_settings)
                setColorFilter(UiColors.TEXT_SECONDARY)
                background = pressableBg(roundedBg(0x14FFFFFF, 20, this@MainActivity), 20, this@MainActivity)
                minimumWidth = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        root.addView(topBar)
        root.addView(View(this).apply { setBackgroundColor(UiColors.BORDER_SUBTLE) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        bannersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(bannersContainer)

        // Unified pill-shaped search bar (shown contextually on Board, Discover, and SearchResults)
        searchInput = EditText(this).apply {
            tag = "phone:search_input"
            hint = getString(R.string.search_hint)
            contentDescription = getString(R.string.search_hint)
            setHintTextColor(UiColors.TEXT_MUTED)
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(8), dp(8), dp(8), dp(8))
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
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            isAllCaps = false
            minimumHeight = dp(34)
            minHeight = dp(34)
            minimumWidth = 0
            minWidth = 0
            background = accentButtonBg(this@MainActivity, 18)
            setPadding(dp(14), dp(4), dp(14), dp(4))
            setOnClickListener { submitSearch() }
        }
        searchRow = FrameLayout(this).apply {
            setBackgroundColor(0xB80F0D1D.toInt())
            setPadding(dp(12), dp(6), dp(12), dp(6))
            val pill = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(Color.parseColor("#17152B"), 22, this@MainActivity, strokeColor = UiColors.BORDER, strokeDp = 1)
                setPadding(dp(12), dp(3), dp(4), dp(3))
                addView(ImageView(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_search)
                    setColorFilter(UiColors.TEXT_MUTED)
                }, LinearLayout.LayoutParams(dp(18), dp(18)))
                addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(searchBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)))
            }
            addView(pill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        root.addView(searchRow)

        val navContainer = FrameLayout(this).apply { tag = "phone:nav_container" }
        root.addView(navContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val controller = MediaController(this, CarLink.mediaSession(this).sessionToken)
        remoteBar = RemoteBar(this, controller)
        root.addView(remoteBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Modern Material-3 style Bottom Navigation Bar
        root.addView(View(this).apply { setBackgroundColor(UiColors.BORDER_SUBTLE) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        val bottomNav = LinearLayout(this).apply {
            tag = "phone:bottom_nav"
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F0D1E"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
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
            onStackChanged = { updateChromeForCurrentPage() },
        )
        navigator = Navigator(this, navContainer, config, app)
        navigator.openBoard(BoardMode.HOME)
        updateNavTabHighlight()
        updateChromeForCurrentPage()
    }

    private fun makeNavTab(tab: PhoneTab, tagName: String, iconRes: Int, label: String): View {
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
        }
        val pillHolder = FrameLayout(this).apply {
            addView(icon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 11f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        }
        navTabViews[tab] = Triple(pillHolder, icon, tv)

        return LinearLayout(this).apply {
            tag = tagName
            contentDescription = label
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(pillHolder, LinearLayout.LayoutParams(dp(54), dp(28)))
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
        updateChromeForCurrentPage()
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
            val (pillHolder, icon, tv) = triple
            pillHolder.background = if (selected) {
                roundedBg(0x337B5BF5, 14, this)
            } else {
                null
            }
            icon.setColorFilter(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            tv.setTextColor(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun updateChromeForCurrentPage() {
        if (!::navigator.isInitialized) return
        val canBack = navigator.canGoBack
        val cur = navigator.current

        brandBadge.visibility = if (canBack) View.GONE else View.VISIBLE
        topBackBtn.visibility = if (canBack) View.VISIBLE else View.GONE

        topTitleTv.text = when {
            canBack && cur is DetailPage -> "Details"
            canBack && cur is StreamsPage -> "Streams"
            canBack && cur is SearchResultsPage -> "Search"
            activeTab == PhoneTab.DISCOVER -> getString(R.string.nav_discover)
            activeTab == PhoneTab.LIBRARY -> getString(R.string.nav_library)
            activeTab == PhoneTab.ADDONS -> getString(R.string.nav_addons)
            else -> getString(R.string.app_name)
        }

        val showSearch = (!canBack && (activeTab == PhoneTab.BOARD || activeTab == PhoneTab.DISCOVER)) ||
            cur is SearchResultsPage
        searchRow.visibility = if (showSearch) View.VISIBLE else View.GONE

        val showBanners = !canBack && activeTab == PhoneTab.BOARD
        bannersContainer.visibility = if (showBanners) View.VISIBLE else View.GONE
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
        updateChromeForCurrentPage()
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
                    text = "Sign in to sync addons & library",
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
                "Reinstall via KingInstaller or enable AA Unknown sources."
            } else {
                "Enable AA Unknown sources or use KingInstaller for car."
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
            background = roundedBg(Color.parseColor("#18152C"), 12, this@MainActivity, strokeColor = UiColors.BORDER_SUBTLE, strokeDp = 1)
            setPadding(dp(10), dp(6), dp(6), dp(6))

            addView(View(this@MainActivity).apply {
                background = roundedBg(accentColor, 3, this@MainActivity)
            }, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                marginEnd = dp(8)
            })

            addView(TextView(this@MainActivity).apply {
                this.text = text
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(Button(this@MainActivity).apply {
                this.text = actionLabel
                setTextColor(Color.WHITE)
                textSize = 11.5f
                setTypeface(null, Typeface.BOLD)
                isAllCaps = false
                minimumHeight = dp(28)
                minHeight = dp(28)
                minimumWidth = 0
                minWidth = 0
                background = accentButtonBg(this@MainActivity, 14)
                setPadding(dp(11), dp(2), dp(11), dp(2))
                setOnClickListener { onAction() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(28)).apply {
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
                }, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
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
