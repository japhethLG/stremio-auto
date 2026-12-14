package io.github.stremioauto

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.session.MediaController
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.ui.BrowseTab
import io.github.stremioauto.ui.DetailPage
import io.github.stremioauto.ui.LogoMarkView
import io.github.stremioauto.ui.Navigator
import io.github.stremioauto.ui.SearchResultsPage
import io.github.stremioauto.ui.StreamsPage
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.UiConfig
import io.github.stremioauto.ui.UiModeKind
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.appBackground
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.ovalBg
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.weight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The phone app, laid out like Stremio's: the logo and a search pill on top, the page in the
 * middle, the remote bar for the car's player, and the Home / Discover / Library / Addons /
 * Settings bar at the bottom. Detail and stream pages take the whole screen.
 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: AppGraph.Container
    private lateinit var topBar: LinearLayout
    private lateinit var logo: View
    private lateinit var clearBtn: ImageButton
    private lateinit var searchBtn: ImageButton
    private lateinit var targetBtn: ImageButton
    private lateinit var targetBar: FrameLayout
    private lateinit var targetPhoneSeg: LinearLayout
    private lateinit var targetPhoneIcon: ImageView
    private lateinit var targetPhoneLabel: TextView
    private lateinit var targetCarSeg: LinearLayout
    private lateinit var targetCarDot: View
    private lateinit var targetCarIcon: ImageView
    private lateinit var targetCarLabel: TextView
    private lateinit var bannersContainer: LinearLayout
    private lateinit var searchHistoryPanel: LinearLayout
    private lateinit var searchHistoryList: LinearLayout
    private lateinit var bottomNav: LinearLayout
    private lateinit var navigator: Navigator
    private lateinit var remoteBar: RemoteBar
    private lateinit var searchInput: EditText

    private var signInBannerDismissed = false
    private var updateOffer: ReleaseInfo? = null
    private val navTabViews = mutableMapOf<BrowseTab, Pair<ImageView, TextView>>()
    private val carStateListener: () -> Unit = {
        updatePlaybackTargetUi()
        if (::remoteBar.isInitialized) remoteBar.refreshNow()
    }

    companion object {
        private const val EXTRA_DEEP_LINK_HANDLED = "io.github.stremioauto.EXTRA_DEEP_LINK_HANDLED"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = AppGraph.get(this)
        CarLink.ensureCarConnectionObserver(this)
        if (!BuildConfig.DEBUG) {
            Updates.schedule(this)
            askForNotificationsOnce()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = appBackground(this@MainActivity)
            fitsSystemWindows = true
        }

        logo = LogoMarkView(this).apply { contentDescription = getString(R.string.app_name) }
        searchInput = EditText(this).apply {
            tag = "phone:search_input"
            hint = getString(R.string.search_hint)
            contentDescription = getString(R.string.search_hint)
            setHintTextColor(UiColors.TEXT_MUTED)
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 16f
            weight(500)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(4), dp(8), dp(4), dp(8))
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
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (::clearBtn.isInitialized) {
                        clearBtn.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                        searchBtn.visibility = if (s.isNullOrEmpty()) View.VISIBLE else View.GONE
                    }
                    if (hasFocus()) refreshSearchHistoryPanel()
                }
            })
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) refreshSearchHistoryPanel() else hideSearchHistoryPanel()
            }
            setOnClickListener {
                refreshSearchHistoryPanel()
            }
        }
        clearBtn = ImageButton(this).apply {
            tag = "phone:search_clear"
            contentDescription = "Clear search"
            setImageResource(R.drawable.ic_close)
            setColorFilter(UiColors.TEXT_SECONDARY)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            visibility = View.GONE
            setOnClickListener {
                searchInput.setText("")
                if (navigator.current is SearchResultsPage) navigator.pop()
            }
        }
        searchBtn = ImageButton(this).apply {
            tag = "phone:search_btn"
            contentDescription = getString(R.string.search)
            setImageResource(R.drawable.ic_search)
            setColorFilter(UiColors.TEXT_SECONDARY)
            background = pressableBg(roundedBg(Color.TRANSPARENT, 20, this@MainActivity), 20, this@MainActivity)
            setPadding(dp(9), dp(9), dp(9), dp(9))
            setOnClickListener { submitSearch() }
        }
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(UiColors.SURFACE_ELEVATED, 16, this@MainActivity)
            setPadding(dp(16), 0, dp(4), 0)
            addView(searchInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(clearBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(searchBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        targetBtn = ImageButton(this).apply {
            tag = "phone:target_btn"
            setPadding(dp(11), dp(11), dp(11), dp(11))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                val next = if (CarLink.effectiveTarget == PlaybackTarget.CAR) {
                    PlaybackTarget.PHONE
                } else {
                    PlaybackTarget.CAR
                }
                switchPlaybackTarget(next)
            }
        }
        topBar = LinearLayout(this).apply {
            tag = "phone:top_bar"
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(logo, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) })
            addView(pill, LinearLayout.LayoutParams(0, dp(52), 1f))
            addView(targetBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginStart = dp(8) })
        }
        root.addView(topBar)

        searchHistoryList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        searchHistoryPanel = LinearLayout(this).apply {
            tag = "phone:search_history"
            orientation = LinearLayout.VERTICAL
            background = roundedBg(UiColors.SURFACE, 14, this@MainActivity, strokeColor = UiColors.DIVIDER, strokeDp = 1)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            visibility = View.GONE
            val hdr = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(2), dp(2), dp(6))
                addView(TextView(this@MainActivity).apply {
                    text = "RECENT SEARCHES"
                    setTextColor(UiColors.TEXT_MUTED)
                    textSize = 11.5f
                    weight(700)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@MainActivity).apply {
                    tag = "search_history:clear"
                    text = "Clear"
                    contentDescription = "Clear search history"
                    setTextColor(UiColors.ACCENT_LIGHT)
                    textSize = 12.5f
                    weight(700)
                    setPadding(dp(8), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        app.settings.clearSearchHistory()
                        hideSearchHistoryPanel()
                    }
                })
            }
            addView(hdr)
            addView(searchHistoryList)
        }
        root.addView(searchHistoryPanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            bottomMargin = dp(6)
        })

        bannersContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(bannersContainer)

        val navContainer = FrameLayout(this).apply { tag = "phone:nav_container" }
        root.addView(navContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        targetBar = buildTargetBar()
        root.addView(targetBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val controller = MediaController(this, CarLink.mediaSession(this).sessionToken)
        remoteBar = RemoteBar(this, controller, onSwitchToPhone = { switchPlaybackTarget(PlaybackTarget.PHONE) })
        root.addView(remoteBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        bottomNav = LinearLayout(this).apply {
            tag = "phone:bottom_nav"
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiColors.NAV_BG)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            addView(makeNavTab("nav:board", R.drawable.ic_home, getString(R.string.nav_board), BrowseTab.HOME) { selectTab(BrowseTab.HOME) })
            addView(makeNavTab("nav:discover", R.drawable.ic_nav_discover, getString(R.string.nav_discover), BrowseTab.DISCOVER) { selectTab(BrowseTab.DISCOVER) })
            addView(makeNavTab("nav:library", R.drawable.ic_nav_library, getString(R.string.nav_library), BrowseTab.LIBRARY) { selectTab(BrowseTab.LIBRARY) })
            addView(makeNavTab("nav:addons", R.drawable.ic_nav_addons, getString(R.string.nav_addons), BrowseTab.ADDONS) { selectTab(BrowseTab.ADDONS) })
            addView(makeNavTab("nav:settings", R.drawable.ic_nav_settings, getString(R.string.settings), null) {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            })
        }
        root.addView(bottomNav, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        window.navigationBarColor = UiColors.NAV_BG

        val config = UiConfig(
            kind = UiModeKind.PHONE,
            onStream = { req -> onStreamSelected(req) },
            onStackChanged = { updateChrome() },
        )
        navigator = Navigator(this, navContainer, config, app)
        navigator.openTab(BrowseTab.HOME)
        if (savedInstanceState == null) handleIncomingIntent(intent)
        updatePlaybackTargetUi()
        updateChrome()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    internal fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        if (intent.getBooleanExtra(EXTRA_DEEP_LINK_HANDLED, false)) return
        val raw = intent.dataString ?: return
        val manifestUrl = AddonClient.parseInstallDeepLink(raw) ?: return
        intent.putExtra(EXTRA_DEEP_LINK_HANDLED, true)
        navigator.openAddonsWithInstall(manifestUrl)
        updateChrome()
    }

    private fun makeNavTab(tagName: String, iconRes: Int, label: String, tab: BrowseTab?, onClick: () -> Unit): View {
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(UiColors.TEXT_MUTED)
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(UiColors.TEXT_MUTED)
            weight(500)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setSingleLine(true)
            setPadding(0, dp(5), 0, 0)
        }
        if (tab != null) navTabViews[tab] = icon to tv
        return LinearLayout(this).apply {
            tag = tagName
            contentDescription = label
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = dp(52)
            background = pressableBg(roundedBg(Color.TRANSPARENT, 14, this@MainActivity), 14, this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(icon, LinearLayout.LayoutParams(dp(24), dp(24)))
            addView(tv)
            setOnClickListener { onClick() }
        }
    }

    private fun selectTab(tab: BrowseTab) {
        hideSearchHistoryPanel()
        searchInput.clearFocus()
        navigator.openTab(tab)
        updateChrome()
    }

    private fun updateChrome() {
        if (!::navigator.isInitialized) return
        val cur = navigator.current
        val fullScreen = cur is DetailPage || cur is StreamsPage
        val onSearch = cur is SearchResultsPage

        topBar.visibility = if (fullScreen) View.GONE else View.VISIBLE
        if (fullScreen) hideSearchHistoryPanel()
        bottomNav.visibility = if (fullScreen) View.GONE else View.VISIBLE
        if (onSearch) {
            val q = (cur as SearchResultsPage).query
            if (searchInput.text.toString() != q) searchInput.setText(q)
        } else if (!fullScreen && searchInput.text.isNotEmpty() && !searchInput.hasFocus()) {
            searchInput.setText("")
        }
        bannersContainer.visibility = if (!navigator.canGoBack && navigator.currentTab == BrowseTab.HOME) View.VISIBLE else View.GONE

        for ((tab, views) in navTabViews) {
            val selected = tab == navigator.currentTab && !onSearch
            views.first.setColorFilter(if (selected) UiColors.ACCENT_LIGHT else UiColors.TEXT_MUTED)
            views.second.setTextColor(if (selected) UiColors.TEXT_PRIMARY else UiColors.TEXT_MUTED)
            views.second.weight(if (selected) 700 else 500)
        }
        updatePlaybackTargetUi()
    }

    private fun buildTargetBar(): FrameLayout {
        targetPhoneIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_smartphone)
        }
        targetPhoneLabel = TextView(this).apply {
            text = getString(R.string.play_on_phone)
            textSize = 13.5f
            includeFontPadding = false
            setSingleLine(true)
            setPadding(dp(7), 0, 0, 0)
        }
        targetPhoneSeg = LinearLayout(this).apply {
            tag = "target:phone"
            contentDescription = getString(R.string.play_on_phone)
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            addView(targetPhoneIcon, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(targetPhoneLabel)
            setOnClickListener { switchPlaybackTarget(PlaybackTarget.PHONE) }
        }

        targetCarDot = View(this).apply {
            background = ovalBg(UiColors.PLAY_GREEN)
            visibility = View.GONE
        }
        targetCarIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_directions_car)
        }
        targetCarLabel = TextView(this).apply {
            text = getString(R.string.play_on_auto)
            textSize = 13.5f
            includeFontPadding = false
            setSingleLine(true)
            setPadding(dp(7), 0, 0, 0)
        }
        targetCarSeg = LinearLayout(this).apply {
            tag = "target:car"
            contentDescription = getString(R.string.play_on_auto)
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            addView(targetCarDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
            addView(targetCarIcon, LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(targetCarLabel)
            setOnClickListener { switchPlaybackTarget(PlaybackTarget.CAR) }
        }

        val track = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(UiColors.SURFACE, 14, this@MainActivity, strokeColor = UiColors.OUTLINE, strokeDp = 1)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(targetPhoneSeg, LinearLayout.LayoutParams(0, dp(40), 1f))
            addView(targetCarSeg, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginStart = dp(4) })
        }

        return FrameLayout(this).apply {
            tag = "phone:target_bar"
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
            addView(track, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun updatePlaybackTargetUi() {
        if (!::targetBtn.isInitialized || !::targetBar.isInitialized) return
        val connected = CarLink.isCarConnected
        val target = CarLink.effectiveTarget
        val isCar = target == PlaybackTarget.CAR

        targetBtn.setImageResource(if (isCar) R.drawable.ic_directions_car else R.drawable.ic_smartphone)
        targetBtn.contentDescription = if (isCar) {
            "Playback output: Android Auto"
        } else {
            "Playback output: Phone"
        }
        when {
            isCar && connected -> {
                targetBtn.background = pressableBg(
                    roundedBg(UiColors.BADGE_GREEN_BG, 14, this, strokeColor = UiColors.PLAY_GREEN, strokeDp = 1),
                    14,
                    this,
                )
                targetBtn.setColorFilter(UiColors.BADGE_GREEN_TEXT)
            }
            isCar -> {
                targetBtn.background = pressableBg(
                    roundedBg(UiColors.BADGE_VIOLET_BG, 14, this, strokeColor = UiColors.ACCENT, strokeDp = 1),
                    14,
                    this,
                )
                targetBtn.setColorFilter(UiColors.ACCENT_LIGHT)
            }
            connected -> {
                targetBtn.background = pressableBg(
                    roundedBg(UiColors.SURFACE_ELEVATED, 14, this, strokeColor = UiColors.ACCENT, strokeDp = 1),
                    14,
                    this,
                )
                targetBtn.setColorFilter(UiColors.ACCENT_LIGHT)
            }
            else -> {
                targetBtn.background = pressableBg(
                    roundedBg(UiColors.SURFACE_ELEVATED, 14, this),
                    14,
                    this,
                )
                targetBtn.setColorFilter(UiColors.TEXT_SECONDARY)
            }
        }

        val showBar = connected || isCar
        targetBar.visibility = if (showBar) View.VISIBLE else View.GONE
        val extraBottom = if (::bottomNav.isInitialized && bottomNav.visibility != View.VISIBLE &&
            ::remoteBar.isInitialized && remoteBar.visibility != View.VISIBLE
        ) dp(8) else dp(4)
        targetBar.setPadding(dp(12), dp(4), dp(12), extraBottom)

        targetPhoneSeg.background = if (!isCar) {
            pressableBg(roundedBg(UiColors.ACCENT, 10, this), 10, this)
        } else {
            pressableBg(roundedBg(Color.TRANSPARENT, 10, this), 10, this)
        }
        targetPhoneIcon.setColorFilter(if (!isCar) Color.WHITE else UiColors.TEXT_SECONDARY)
        targetPhoneLabel.setTextColor(if (!isCar) Color.WHITE else UiColors.TEXT_SECONDARY)
        targetPhoneLabel.weight(if (!isCar) 700 else 600)

        targetCarSeg.background = if (isCar) {
            pressableBg(roundedBg(UiColors.ACCENT, 10, this), 10, this)
        } else {
            pressableBg(roundedBg(Color.TRANSPARENT, 10, this), 10, this)
        }
        targetCarDot.visibility = if (connected) View.VISIBLE else View.GONE
        targetCarIcon.setColorFilter(if (isCar) Color.WHITE else UiColors.TEXT_SECONDARY)
        targetCarLabel.text = getString(if (connected) R.string.play_on_auto else R.string.play_on_car_queue)
        targetCarLabel.setTextColor(if (isCar) Color.WHITE else UiColors.TEXT_SECONDARY)
        targetCarLabel.weight(if (isCar) 700 else 600)
    }

    private fun switchPlaybackTarget(target: PlaybackTarget) {
        CarLink.switchTarget(this, target)
        updatePlaybackTargetUi()
        remoteBar.refreshNow()
    }

    private fun refreshSearchHistoryPanel() {
        if (!::searchHistoryPanel.isInitialized || !::searchHistoryList.isInitialized) return
        if (::topBar.isInitialized && topBar.visibility != View.VISIBLE) {
            searchHistoryPanel.visibility = View.GONE
            return
        }
        val filter = searchInput.text?.toString()?.trim().orEmpty()
        val all = app.settings.searchHistory()
        val matching = if (filter.isEmpty()) {
            all
        } else {
            all.filter { it.contains(filter, ignoreCase = true) }
        }.take(6)

        searchHistoryList.removeAllViews()
        if (matching.isEmpty()) {
            searchHistoryPanel.visibility = View.GONE
            return
        }
        matching.forEachIndexed { idx, query ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(42)
                setPadding(dp(4), dp(2), dp(2), dp(2))

                val queryHit = LinearLayout(this@MainActivity).apply {
                    tag = "search_history:item:$idx"
                    contentDescription = "Search $query"
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = pressableBg(roundedBg(Color.TRANSPARENT, 10, this@MainActivity), 10, this@MainActivity)
                    setPadding(dp(4), dp(6), dp(8), dp(6))
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_history)
                        setColorFilter(UiColors.TEXT_MUTED)
                    }, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) })
                    addView(TextView(this@MainActivity).apply {
                        text = query
                        setTextColor(UiColors.TEXT_PRIMARY)
                        textSize = 14.5f
                        weight(500)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    setOnClickListener {
                        searchInput.setText(query)
                        searchInput.setSelection(query.length)
                        submitSearch()
                    }
                }
                addView(queryHit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                addView(ImageButton(this@MainActivity).apply {
                    tag = "search_history:remove:$idx"
                    contentDescription = "Remove $query"
                    setImageResource(R.drawable.ic_close)
                    setColorFilter(UiColors.TEXT_MUTED)
                    setBackgroundColor(Color.TRANSPARENT)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    setOnClickListener {
                        app.settings.removeSearchHistory(query)
                        refreshSearchHistoryPanel()
                    }
                }, LinearLayout.LayoutParams(dp(34), dp(34)))
            }
            searchHistoryList.addView(row)
        }
        searchHistoryPanel.visibility = View.VISIBLE
    }

    private fun hideSearchHistoryPanel() {
        if (::searchHistoryPanel.isInitialized) {
            searchHistoryPanel.visibility = View.GONE
        }
    }

    private fun submitSearch() {
        val q = searchInput.text.toString().trim()
        if (q.isEmpty()) return
        hideSearchHistoryPanel()
        searchInput.clearFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchInput.windowToken, 0)
        val addonUrl = AddonClient.parseSearchBarAddonUrl(q)
        if (addonUrl != null) {
            searchInput.setText("")
            navigator.openAddonsWithInstall(addonUrl)
            updateChrome()
            return
        }
        navigator.openSearch(q)
    }

    private fun onStreamSelected(request: PlayRequest) {
        CarLink.playFromPhone(this, request)
        updatePlaybackTargetUi()
        remoteBar.refreshNow()
    }

    override fun onStart() {
        super.onStart()
        CarLink.addListener(carStateListener)
        remoteBar.setUiVisible(true)
        updatePlaybackTargetUi()
    }

    override fun onStop() {
        CarLink.removeListener(carStateListener)
        remoteBar.setUiVisible(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        CarLink.pendingOpenDetail?.let { req ->
            CarLink.pendingOpenDetail = null
            val cur = navigator.current
            if (cur !is DetailPage && cur !is StreamsPage) {
                navigator.openDetail(req.type, req.metaId, req.name, req.poster)
            }
        }
        refreshBanners()
        checkForUpdate()
        remoteBar.refreshNow()
        updatePlaybackTargetUi()
        updateChrome()
        navigator.current?.onShown()
    }

    private fun refreshBanners() {
        showPrimaryIdleBanner()
    }

    private fun showPrimaryIdleBanner() {
        bannersContainer.removeAllViews()
        updateOffer?.let { offer ->
            bannersContainer.addView(
                makeBanner(
                    tagName = "banner:update",
                    accentColor = UiColors.ACCENT_LIGHT,
                    text = "Stremio Auto ${offer.versionName} is available",
                    actionLabel = "Update",
                    onAction = { installUpdate(offer) },
                    onDismiss = {
                        app.settings.updateSkippedCode = offer.versionCode
                        updateOffer = null
                        refreshBanners()
                    },
                ),
            )
            return
        }
        if (!app.account.isSignedIn && !signInBannerDismissed) {
            bannersContainer.addView(
                makeBanner(
                    tagName = "banner:signin",
                    accentColor = UiColors.ACCENT_LIGHT,
                    text = "Log in to sync your addons and library",
                    actionLabel = "Log in",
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

    /** Asks GitHub for a newer release (Updates: on every open, at most once a minute) and shows it in the banner. */
    private fun checkForUpdate() {
        // Debug builds are another package (.debug): a release would install beside them, not over them.
        if (BuildConfig.DEBUG) return
        scope.launch {
            val offer = Updates.check(app)
            if (offer != null) Updates.cancelNotification(this@MainActivity) // the banner says it now
            if (offer?.versionCode != updateOffer?.versionCode) {
                updateOffer = offer
                refreshBanners()
            }
        }
    }

    /** Update notifications need this on Android 13+; asked once, at first launch. */
    private fun askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || app.settings.notificationsAsked) return
        app.settings.notificationsAsked = true
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun installUpdate(offer: ReleaseInfo) {
        scope.launch { Updates.install(this@MainActivity, app, offer) }
    }

    private fun makeBanner(
        tagName: String,
        accentColor: Int,
        text: String,
        actionLabel: String,
        onAction: () -> Unit,
        onDismiss: (() -> Unit)? = null,
    ): View = FrameLayout(this).apply {
        setPadding(dp(14), dp(2), dp(14), dp(8))
        addView(LinearLayout(this@MainActivity).apply {
            tag = tagName
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(UiColors.SURFACE_ELEVATED, 14, this@MainActivity)
            setPadding(dp(14), dp(8), dp(6), dp(8))

            addView(View(this@MainActivity).apply {
                background = roundedBg(accentColor, 4, this@MainActivity)
            }, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(10) })

            addView(TextView(this@MainActivity).apply {
                this.text = text
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 13.5f
                weight(500)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            addView(TextView(this@MainActivity).apply {
                this.text = actionLabel
                setTextColor(Color.WHITE)
                textSize = 13f
                weight(700)
                gravity = Gravity.CENTER
                background = accentButtonBg(this@MainActivity, 18)
                setPadding(dp(14), 0, dp(14), 0)
                setOnClickListener { onAction() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginStart = dp(8) })

            if (onDismiss != null) {
                addView(ImageButton(this@MainActivity).apply {
                    setImageResource(R.drawable.ic_close)
                    setColorFilter(UiColors.TEXT_MUTED)
                    contentDescription = "Dismiss"
                    setBackgroundColor(Color.TRANSPARENT)
                    setPadding(dp(7), dp(7), dp(7), dp(7))
                    setOnClickListener { onDismiss() }
                }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginStart = dp(2) })
            }
        })
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::searchHistoryPanel.isInitialized && searchHistoryPanel.visibility == View.VISIBLE) {
            hideSearchHistoryPanel()
            searchInput.clearFocus()
            return
        }
        if (!navigator.pop()) {
            if (navigator.currentTab != BrowseTab.HOME) {
                selectTab(BrowseTab.HOME)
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
