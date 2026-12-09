package io.github.stremioauto

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.stremioauto.data.SubtitleSize
import io.github.stremioauto.data.VideoAspect
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.cardBg
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.roundedBg
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: AppGraph.Container

    private lateinit var accountSection: LinearLayout
    private lateinit var addonsListContainer: LinearLayout
    private lateinit var addonStatusTv: TextView
    private lateinit var serverStatusTv: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = AppGraph.get(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG)
            fitsSystemWindows = true
        }

        // Header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiColors.SURFACE)
            setPadding(dp(8), dp(8), dp(16), dp(8))
            addView(ImageButton(this@SettingsActivity).apply {
                tag = "settings:back"
                contentDescription = getString(R.string.back)
                setImageResource(R.drawable.ic_arrow_back)
                setColorFilter(Color.WHITE)
                setBackgroundColor(Color.TRANSPARENT)
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                setOnClickListener { finish() }
            })
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.settings)
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 19f
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(8), 0, 0, 0)
            })
        }
        root.addView(header)
        root.addView(View(this).apply { setBackgroundColor(UiColors.BORDER) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(32))
        }

        // 1. Account section
        body.addView(sectionTitle("Stremio Account"))
        accountSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(this@SettingsActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        body.addView(accountSection)
        renderAccountSection()

        // 2. Addons section
        body.addView(sectionTitle("Addons"))
        val addonsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(this@SettingsActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        addonsListContainer = LinearLayout(this).apply {
            tag = "settings:addons_list"
            orientation = LinearLayout.VERTICAL
        }
        addonsCard.addView(addonsListContainer)

        val addonUrlInput = styledInput("https://.../manifest.json", "settings:addon_url")
        addonStatusTv = TextView(this).apply {
            tag = "settings:addon_error"
            setTextColor(UiColors.ERROR)
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }
        val addAddonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(addonUrlInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(primaryButton("Add", "settings:addon_add_btn") {
                val url = addonUrlInput.text.toString().trim()
                addonStatusTv.visibility = View.GONE
                scope.launch {
                    try {
                        val added = app.repository.addAddonByUrl(url)
                        addonUrlInput.setText("")
                        addonStatusTv.setTextColor(UiColors.ACCENT_LIGHT)
                        addonStatusTv.text = "Added ${added.manifest.name}"
                        addonStatusTv.visibility = View.VISIBLE
                        renderAddonsList()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        addonStatusTv.setTextColor(UiColors.ERROR)
                        addonStatusTv.text = t.message ?: "Failed to add addon"
                        addonStatusTv.visibility = View.VISIBLE
                    }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }
        addonsCard.addView(addAddonRow)
        addonsCard.addView(addonStatusTv)
        addonsCard.addView(secondaryButton("Reset to account / defaults", "settings:addon_reset_btn") {
            app.repository.resetAddons()
            addonStatusTv.visibility = View.GONE
            renderAddonsList()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        body.addView(addonsCard)
        renderAddonsList()

        // 3. Streaming server
        body.addView(sectionTitle("Streaming Server (Torrents)"))
        val serverCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(this@SettingsActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val serverInput = styledInput("http://127.0.0.1:11470", "settings:server_url").apply {
            setText(app.settings.serverUrl)
        }
        serverStatusTv = TextView(this).apply {
            tag = "settings:server_status"
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
        }
        fun refreshServerUi(useBuiltIn: Boolean) {
            serverInput.isEnabled = !useBuiltIn
            serverInput.alpha = if (useBuiltIn) 0.5f else 1.0f
            if (useBuiltIn) {
                serverStatusTv.setTextColor(UiColors.TEXT_SECONDARY)
                serverStatusTv.text = "Starting built-in server…"
                scope.launch {
                    try {
                        val url = withContext(Dispatchers.IO) {
                            app.settings.effectiveServerUrl(this@SettingsActivity)
                        }
                        if (app.settings.useBuiltInServer) {
                            serverStatusTv.setTextColor(Color.parseColor("#66BB6A"))
                            serverStatusTv.text = "Built-in server active at $url"
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        if (app.settings.useBuiltInServer) {
                            serverStatusTv.setTextColor(UiColors.ERROR)
                            serverStatusTv.text = t.message ?: "Failed to start built-in server"
                        }
                    }
                }
            } else {
                serverStatusTv.setTextColor(UiColors.TEXT_SECONDARY)
                serverStatusTv.text = "Using external streaming server"
            }
        }
        val builtInToggle = toggleRow(
            "Use built-in streaming server",
            "settings:builtin_server",
            app.settings.useBuiltInServer,
        ) { checked ->
            app.settings.useBuiltInServer = checked
            refreshServerUi(checked)
        }
        serverCard.addView(builtInToggle)
        val serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
            addView(serverInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(primaryButton("Test", "settings:server_test_btn") {
                if (!app.settings.useBuiltInServer) {
                    app.settings.serverUrl = serverInput.text.toString()
                }
                serverStatusTv.text = "Testing…"
                scope.launch {
                    val ok = app.repository.isStreamingServerReachable()
                    serverStatusTv.setTextColor(if (ok) Color.parseColor("#66BB6A") else UiColors.ERROR)
                    serverStatusTv.text = if (ok) "Connected to streaming server" else "Server unreachable"
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }
        serverCard.addView(serverRow)
        serverCard.addView(serverStatusTv)
        serverCard.addView(
            toggleRow(
                "Limit torrent lookahead buffer (~48 MB, saves battery)",
                "settings:torrent_windowed",
                app.settings.torrentWindowedStreaming,
            ) { checked ->
                app.settings.torrentWindowedStreaming = checked
            },
        )
        refreshServerUi(app.settings.useBuiltInServer)
        body.addView(serverCard)

        // 4. Playback & Language preferences
        body.addView(sectionTitle("Playback & Car Preferences"))
        val playbackCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(this@SettingsActivity, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val audioInput = styledInput("Audio language (e.g. en)", "settings:audio_lang").apply {
            setText(app.settings.preferredAudioLang)
        }
        val subInput = styledInput("Subtitle language (e.g. en, or off)", "settings:sub_lang").apply {
            setText(app.settings.preferredSubtitleLang)
        }
        playbackCard.addView(smallLabel("Preferred audio language (ISO code)"))
        playbackCard.addView(audioInput)
        playbackCard.addView(smallLabel("Preferred subtitle language (ISO code or 'off')"))
        playbackCard.addView(subInput)
        playbackCard.addView(secondaryButton("Save languages", "settings:save_langs") {
            app.settings.preferredAudioLang = audioInput.text.toString()
            app.settings.preferredSubtitleLang = subInput.text.toString()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(10)
        })

        val aspectBtn = secondaryButton("Video aspect: ${app.settings.aspect.label}", "settings:aspect") {}
        aspectBtn.setOnClickListener {
            val entries = VideoAspect.entries
            val next = entries[(entries.indexOf(app.settings.aspect) + 1) % entries.size]
            app.settings.aspect = next
            aspectBtn.text = "Video aspect: ${next.label}"
        }
        playbackCard.addView(aspectBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val subSizeBtn = secondaryButton("Subtitle size: ${app.settings.subtitleSize.label}", "settings:sub_size") {}
        subSizeBtn.setOnClickListener {
            val entries = SubtitleSize.entries
            val next = entries[(entries.indexOf(app.settings.subtitleSize) + 1) % entries.size]
            app.settings.subtitleSize = next
            subSizeBtn.text = "Subtitle size: ${next.label}"
        }
        playbackCard.addView(subSizeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        playbackCard.addView(toggleRow("Autoplay next episode", "settings:autoplay", app.settings.autoplayNext) {
            app.settings.autoplayNext = it
        })
        playbackCard.addView(toggleRow("Resume on car reconnect", "settings:resume_reconnect", app.settings.resumeOnReconnect) {
            app.settings.resumeOnReconnect = it
        })
        playbackCard.addView(toggleRow("Keep playing when another car app is open", "settings:keep_bg", app.settings.keepPlayingInBackground) {
            app.settings.keepPlayingInBackground = it
        })
        playbackCard.addView(toggleRow("Limit car video resolution to 720p (saves battery)", "settings:limit_720p", app.settings.limitCarVideo720p) {
            app.settings.limitCarVideo720p = it
        })
        body.addView(playbackCard)

        // Driving safety warning
        body.addView(TextView(this).apply {
            text = getString(R.string.driving_warning)
            setTextColor(UiColors.WARNING_TEXT)
            textSize = 12.5f
            setPadding(dp(4), dp(20), dp(4), dp(8))
        })

        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun renderAccountSection() {
        accountSection.removeAllViews()
        if (app.account.isSignedIn) {
            accountSection.addView(TextView(this).apply {
                tag = "settings:signed_in_text"
                text = "Signed in as ${app.account.email}"
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, 0, 0, dp(10))
            })
            accountSection.addView(secondaryButton("Sign out", "settings:logout_btn") {
                scope.launch {
                    app.repository.logout()
                    renderAccountSection()
                    renderAddonsList()
                }
            })
        } else {
            val emailInput = styledInput("Email", "settings:email").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            }
            val passInput = styledInput("Password", "settings:password").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val errTv = TextView(this).apply {
                tag = "settings:login_error"
                setTextColor(UiColors.ERROR)
                textSize = 13f
                setPadding(0, dp(6), 0, 0)
                visibility = View.GONE
            }
            accountSection.addView(emailInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            accountSection.addView(passInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            accountSection.addView(primaryButton("Sign in", "settings:login_btn") {
                errTv.visibility = View.GONE
                val email = emailInput.text.toString().trim()
                val pass = passInput.text.toString()
                scope.launch {
                    try {
                        app.repository.login(email, pass)
                        renderAccountSection()
                        renderAddonsList()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        errTv.text = t.message ?: "Login failed"
                        errTv.visibility = View.VISIBLE
                    }
                }
            })
            accountSection.addView(errTv)
        }
    }

    private fun renderAddonsList() {
        addonsListContainer.removeAllViews()
        addonsListContainer.addView(TextView(this).apply {
            text = "Loading addons…"
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 13f
        })
        scope.launch {
            val addons = try {
                app.repository.addons(forceRefresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                app.settings.customAddons()
            }
            addonsListContainer.removeAllViews()
            if (addons.isEmpty()) {
                addonsListContainer.addView(TextView(this@SettingsActivity).apply {
                    text = "No addons loaded"
                    setTextColor(UiColors.TEXT_SECONDARY)
                    textSize = 13f
                })
                return@launch
            }
            for (a in addons) {
                val row = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                    addView(TextView(this@SettingsActivity).apply {
                        tag = "addon_row:${a.manifest.id}"
                        text = "${a.manifest.name} v${a.manifest.version}"
                        setTextColor(UiColors.TEXT_PRIMARY)
                        textSize = 14f
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(Button(this@SettingsActivity).apply {
                        tag = "addon_remove:${a.manifest.id}"
                        text = "Remove"
                        contentDescription = "Remove ${a.manifest.name}"
                        setTextColor(UiColors.ERROR)
                        setBackgroundColor(Color.TRANSPARENT)
                        textSize = 12.5f
                        setOnClickListener {
                            app.repository.removeAddon(a.transportUrl)
                            renderAddonsList()
                        }
                    })
                }
                addonsListContainer.addView(row)
            }
        }
    }

    private fun sectionTitle(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(UiColors.ACCENT_LIGHT)
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        setPadding(dp(4), dp(16), dp(4), dp(6))
    }

    private fun smallLabel(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 12f
        setPadding(0, dp(6), 0, dp(4))
    }

    private fun styledInput(hintText: String, tagName: String): EditText = EditText(this).apply {
        tag = tagName
        hint = hintText
        contentDescription = hintText
        setHintTextColor(UiColors.TEXT_MUTED)
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 14f
        isSingleLine = true
        background = roundedBg(UiColors.SURFACE_ELEVATED, 10, this@SettingsActivity, strokeColor = UiColors.BORDER, strokeDp = 1)
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun primaryButton(label: String, tagName: String, onClick: () -> Unit): Button = Button(this).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(Color.WHITE)
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = accentButtonBg(this@SettingsActivity, 10)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
    }

    private fun secondaryButton(label: String, tagName: String, onClick: () -> Unit): Button = Button(this).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 13.5f
        setTypeface(null, Typeface.BOLD)
        isAllCaps = false
        background = roundedBg(UiColors.SURFACE_ELEVATED, 10, this@SettingsActivity, strokeColor = UiColors.BORDER, strokeDp = 1)
        setPadding(dp(14), dp(8), dp(14), dp(8))
        setOnClickListener { onClick() }
    }

    private fun toggleRow(label: String, tagName: String, checked: Boolean, onChange: (Boolean) -> Unit): CheckBox =
        CheckBox(this).apply {
            tag = tagName
            text = label
            isChecked = checked
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 14f
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
