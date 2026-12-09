package io.github.stremioauto

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.session.MediaController
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.stremioauto.data.PlayRequest
import io.github.stremioauto.ui.BoardPage
import io.github.stremioauto.ui.Navigator
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.UiConfig
import io.github.stremioauto.ui.UiModeKind
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.roundedBg
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: AppGraph.Container
    private lateinit var bannersContainer: LinearLayout
    private lateinit var navigator: Navigator
    private lateinit var remoteBar: RemoteBar
    private lateinit var searchInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = AppGraph.get(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG)
            fitsSystemWindows = true
        }

        // Top app bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiColors.SURFACE)
            setPadding(dp(16), dp(10), dp(8), dp(10))
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.app_name)
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 19f
                setTypeface(null, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageButton(this@MainActivity).apply {
                tag = "phone:settings"
                contentDescription = getString(R.string.settings)
                setImageResource(R.drawable.ic_settings)
                setColorFilter(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
            })
        }
        root.addView(topBar)

        bannersContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(bannersContainer)

        // Search field
        searchInput = EditText(this).apply {
            tag = "phone:search_input"
            hint = getString(R.string.search_hint)
            contentDescription = getString(R.string.search_hint)
            setHintTextColor(UiColors.TEXT_MUTED)
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 15f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = roundedBg(UiColors.SURFACE_ALT, 8, this@MainActivity)
            setPadding(dp(12), dp(10), dp(12), dp(10))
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
            background = roundedBg(UiColors.ACCENT, 8, this@MainActivity)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { submitSearch() }
        }
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(4))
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

        setContentView(root)

        val config = UiConfig(
            kind = UiModeKind.PHONE,
            onStream = { req -> onStreamSelected(req) },
        )
        navigator = Navigator(this, navContainer, config, app)
        navigator.openBoard()
    }

    private fun submitSearch() {
        val q = searchInput.text.toString().trim()
        if (q.isNotEmpty()) {
            navigator.openSearch(q)
        }
    }

    private fun onStreamSelected(request: PlayRequest) {
        val startedImmediately = CarLink.playInCar(this, request)
        remoteBar.refreshNow()
        if (!startedImmediately) {
            Toast.makeText(this, R.string.open_car_to_play, Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshBanners()
        remoteBar.refreshNow()
        val cur = navigator.current
        if (cur is BoardPage) {
            cur.refresh(preserveSelection = true)
        }
    }

    private fun refreshBanners() {
        bannersContainer.removeAllViews()

        if (InstallCheck.shouldWarnNow(this, app.settings)) {
            val kingInstalled = InstallCheck.isKingInstalled(this)
            val msg = if (kingInstalled) {
                "Not registered as Play Store install. Reinstall via KingInstaller (Shizuku/Root) or enable AA Unknown sources."
            } else {
                "Install via KingInstaller (or enable AA Unknown sources) so Stremio Auto appears in the car."
            }
            bannersContainer.addView(
                makeBanner(
                    tagName = "banner:install",
                    text = msg,
                    actionLabel = if (kingInstalled) "Open KingInstaller" else "KingInstaller",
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

        if (!app.account.isSignedIn) {
            bannersContainer.addView(
                makeBanner(
                    tagName = "banner:signin",
                    text = "Sign in to sync your addons and library",
                    actionLabel = "Sign in",
                    onAction = { startActivity(Intent(this, SettingsActivity::class.java)) },
                ),
            )
        }

        if (app.settings.torrentServerWarned) {
            scope.launch {
                val reachable = app.repository.isStreamingServerReachable()
                if (!reachable) {
                    bannersContainer.addView(
                        makeBanner(
                            tagName = "banner:server",
                            text = "Streaming server (${app.settings.serverUrl}) is unreachable. Torrents need Stremio running or a LAN server.",
                            actionLabel = "Configure",
                            onAction = { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) },
                        ),
                    )
                } else {
                    app.settings.torrentServerWarned = false
                }
            }
        }
    }

    private fun makeBanner(
        tagName: String,
        text: String,
        actionLabel: String,
        onAction: () -> Unit,
        onDismiss: (() -> Unit)? = null,
    ): View = LinearLayout(this).apply {
        tag = tagName
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(UiColors.WARNING_BG)
        setPadding(dp(12), dp(8), dp(8), dp(8))
        addView(TextView(this@MainActivity).apply {
            this.text = text
            setTextColor(UiColors.WARNING_TEXT)
            textSize = 12.5f
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(Button(this@MainActivity).apply {
            this.text = actionLabel
            setTextColor(Color.WHITE)
            textSize = 12f
            background = roundedBg(UiColors.ACCENT, 6, this@MainActivity)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { onAction() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        })
        if (onDismiss != null) {
            addView(Button(this@MainActivity).apply {
                this.text = "✕"
                contentDescription = "Dismiss"
                setTextColor(UiColors.WARNING_TEXT)
                setBackgroundColor(Color.TRANSPARENT)
                setPadding(dp(6), dp(4), dp(6), dp(4))
                setOnClickListener { onDismiss() }
            })
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!navigator.pop()) {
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
