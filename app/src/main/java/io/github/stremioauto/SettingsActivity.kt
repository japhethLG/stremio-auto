package io.github.stremioauto

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import io.github.stremioauto.data.SubtitleSize
import io.github.stremioauto.data.VideoAspect
import io.github.stremioauto.ui.weight
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.appBackground
import io.github.stremioauto.ui.outlinedBg
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.pillBadge
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.sectionHeader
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
            background = appBackground(this@SettingsActivity)
            fitsSystemWindows = true
        }

        // Sleek header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(UiColors.BG)
            setPadding(dp(10), dp(10), dp(16), dp(4))
            addView(ImageButton(this@SettingsActivity).apply {
                tag = "settings:back"
                contentDescription = getString(R.string.back)
                setImageResource(R.drawable.ic_chevron_left)
                setColorFilter(UiColors.TEXT_PRIMARY)
                background = pressableBg(roundedBg(0x18FFFFFF, 18, this@SettingsActivity), 18, this@SettingsActivity)
                minimumWidth = dp(40)
                minimumHeight = dp(40)
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setOnClickListener { finish() }
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.settings)
                setTextColor(UiColors.TEXT_PRIMARY)
                textSize = 18.5f
                weight(700)
                setPadding(dp(12), 0, 0, 0)
            })
        }
        root.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(36))
        }

        // 1. Account section
        body.addView(sectionTitle("Account", R.drawable.ic_person, first = true))
        accountSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        body.addView(accountSection)
        renderAccountSection()

        // 2. Addons section
        body.addView(sectionTitle("Addons", R.drawable.ic_extension))
        val addonsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(12), dp(14), dp(14))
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
            textSize = 12.5f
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
                        addonStatusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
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
        body.addView(sectionTitle("Streaming server", R.drawable.ic_layers))
        val serverCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        val serverInput = styledInput("http://127.0.0.1:11470", "settings:server_url").apply {
            setText(app.settings.serverUrl)
        }
        serverStatusTv = TextView(this).apply {
            tag = "settings:server_status"
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 12.5f
            setPadding(0, dp(6), 0, dp(6))
        }
        fun refreshServerUi(useBuiltIn: Boolean) {
            serverInput.isEnabled = !useBuiltIn
            serverInput.alpha = if (useBuiltIn) 0.45f else 1.0f
            if (useBuiltIn) {
                serverStatusTv.setTextColor(UiColors.TEXT_SECONDARY)
                serverStatusTv.text = "Starting built-in server…"
                scope.launch {
                    try {
                        val url = withContext(Dispatchers.IO) {
                            app.settings.effectiveServerUrl(this@SettingsActivity)
                        }
                        if (app.settings.useBuiltInServer) {
                            serverStatusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
                            serverStatusTv.text = "● Built-in server active at $url"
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
        serverCard.addView(
            toggleRow(
                title = "Use built-in streaming server",
                subtitle = "Streams BitTorrent peers directly on device",
                tagName = "settings:builtin_server",
                checked = app.settings.useBuiltInServer,
            ) { checked ->
                app.settings.useBuiltInServer = checked
                refreshServerUi(checked)
            },
        )
        serverCard.addView(cardDivider())
        val serverRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(serverInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(primaryButton("Test", "settings:server_test_btn") {
                if (!app.settings.useBuiltInServer) {
                    app.settings.serverUrl = serverInput.text.toString()
                }
                serverStatusTv.text = "Testing…"
                scope.launch {
                    val ok = app.repository.isStreamingServerReachable()
                    serverStatusTv.setTextColor(if (ok) UiColors.BADGE_GREEN_TEXT else UiColors.ERROR)
                    serverStatusTv.text = if (ok) "● Connected to streaming server" else "Server unreachable"
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
        }
        serverCard.addView(serverRow)
        serverCard.addView(serverStatusTv)
        serverCard.addView(cardDivider())
        serverCard.addView(
            toggleRow(
                title = "Limit torrent lookahead buffer",
                subtitle = "Caps buffer to ~48 MB to save battery and heat",
                tagName = "settings:torrent_windowed",
                checked = app.settings.torrentWindowedStreaming,
            ) { checked ->
                app.settings.torrentWindowedStreaming = checked
            },
        )
        refreshServerUi(app.settings.useBuiltInServer)
        body.addView(serverCard)

        // 4. Playback & Language preferences
        body.addView(sectionTitle("Player & car", R.drawable.ic_tune))
        val playbackCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }

        val audioInput = styledInput("en", "settings:audio_lang").apply {
            setText(app.settings.preferredAudioLang)
        }
        val subInput = styledInput("en or off", "settings:sub_lang").apply {
            setText(app.settings.preferredSubtitleLang)
        }
        val langRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(smallLabel("Audio language"))
                addView(audioInput)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(smallLabel("Subtitle language"))
                addView(subInput)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        playbackCard.addView(langRow)
        playbackCard.addView(secondaryButton("Save languages", "settings:save_langs") {
            app.settings.preferredAudioLang = audioInput.text.toString()
            app.settings.preferredSubtitleLang = subInput.text.toString()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
            bottomMargin = dp(10)
        })
        playbackCard.addView(cardDivider())

        val aspectBtn = secondaryButton("Video aspect: ${app.settings.aspect.label}", "settings:aspect") {}
        aspectBtn.setOnClickListener {
            val entries = VideoAspect.entries
            val next = entries[(entries.indexOf(app.settings.aspect) + 1) % entries.size]
            app.settings.aspect = next
            aspectBtn.text = "Video aspect: ${next.label}"
        }
        playbackCard.addView(aspectBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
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
        playbackCard.addView(cardDivider())

        playbackCard.addView(toggleRow("Autoplay next episode", "Automatically start the next episode after countdown", "settings:autoplay", app.settings.autoplayNext) {
            app.settings.autoplayNext = it
        })
        playbackCard.addView(cardDivider())
        playbackCard.addView(toggleRow("Resume on car reconnect", "Continue last video when reconnecting to Android Auto", "settings:resume_reconnect", app.settings.resumeOnReconnect) {
            app.settings.resumeOnReconnect = it
        })
        playbackCard.addView(cardDivider())
        playbackCard.addView(toggleRow("Background audio in car", "Keep audio playing when switching to another car app", "settings:keep_bg", app.settings.keepPlayingInBackground) {
            app.settings.keepPlayingInBackground = it
        })
        playbackCard.addView(cardDivider())
        playbackCard.addView(toggleRow("Limit car video to 720p", "Reduces decode heat and battery drain on car display", "settings:limit_720p", app.settings.limitCarVideo720p) {
            app.settings.limitCarVideo720p = it
        })
        body.addView(playbackCard)

        // 5. Updates
        body.addView(sectionTitle("Updates", R.drawable.ic_check_circle))
        body.addView(updatesCard())

        // Driving safety notice card
        body.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(UiColors.WARNING_BG, 12, this@SettingsActivity, strokeColor = 0x44FFB84D, strokeDp = 1)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.driving_warning)
                setTextColor(UiColors.WARNING_TEXT)
                textSize = 12f
            })
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        })

        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    /**
     * The installed version and "Check for updates", which asks GitHub now (Updates.checkNow). When a
     * newer release is out the button becomes "Update to 0.N", the same install as the home banner.
     */
    private fun updatesCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        card.addView(TextView(this).apply {
            tag = "settings:version"
            text = "Stremio Auto ${BuildConfig.VERSION_NAME}" + if (BuildConfig.DEBUG) " (debug build)" else ""
            setTextColor(UiColors.TEXT_PRIMARY)
            textSize = 14f
            weight(700)
        })
        val status = TextView(this).apply {
            tag = "settings:update_status"
            text = if (BuildConfig.DEBUG) {
                "Releases install as a separate app beside a debug build."
            } else {
                "Checked automatically, but you can ask now."
            }
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 12.5f
            setPadding(0, dp(4), 0, dp(10))
        }
        card.addView(status)
        var found: ReleaseInfo? = null
        var checking = false
        lateinit var button: Button
        button = primaryButton("Check for updates", "settings:check_updates") {
            found?.let { info ->
                scope.launch { Updates.install(this@SettingsActivity, app, info) }
                return@primaryButton
            }
            if (checking) return@primaryButton
            checking = true
            button.alpha = 0.6f
            status.setTextColor(UiColors.TEXT_SECONDARY)
            status.text = "Checking…"
            scope.launch {
                val result = Updates.checkNow(app)
                checking = false
                button.alpha = 1f
                when (result) {
                    is Updates.ManualResult.Available -> {
                        found = result.info
                        status.setTextColor(UiColors.BADGE_GREEN_TEXT)
                        status.text = "● ${result.info.versionName} is available" +
                            (result.info.notes.firstOrNull()?.let { ": $it" } ?: "")
                        button.text = "Update to ${result.info.versionName}"
                        button.contentDescription = button.text
                    }
                    is Updates.ManualResult.UpToDate -> {
                        status.setTextColor(UiColors.TEXT_SECONDARY)
                        status.text = "You're on the latest version (${result.latest.versionName})."
                    }
                    Updates.ManualResult.Failed -> {
                        status.setTextColor(UiColors.ERROR)
                        status.text = "Couldn't reach GitHub. Check your connection and try again."
                    }
                }
            }
        }
        card.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun renderAccountSection() {
        accountSection.removeAllViews()
        if (app.account.isSignedIn) {
            val email = app.account.email.orEmpty()
            val initial = email.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "S"
            val userRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(12))

                val avatar = FrameLayout(this@SettingsActivity).apply {
                    background = accentButtonBg(this@SettingsActivity, 20)
                    addView(TextView(this@SettingsActivity).apply {
                        text = initial
                        setTextColor(Color.WHITE)
                        textSize = 16f
                        weight(700)
                    }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                }
                addView(avatar, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginEnd = dp(12)
                })

                val infoCol = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(this@SettingsActivity).apply {
                        tag = "settings:signed_in_text"
                        text = "Signed in as $email"
                        setTextColor(UiColors.TEXT_PRIMARY)
                        textSize = 14f
                        weight(700)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(
                        pillBadge(this@SettingsActivity, "Synced", UiColors.BADGE_GREEN_BG, UiColors.BADGE_GREEN_TEXT, 10f, radiusDp = 8, padHDp = 7, padVDp = 2),
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(4)
                        },
                    )
                }
                addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            accountSection.addView(userRow)
            accountSection.addView(
                secondaryButton("Sign out", "settings:logout_btn") {
                    scope.launch {
                        app.repository.logout()
                        renderAccountSection()
                        renderAddonsList()
                    }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        } else {
            val emailInput = styledInput("Email", "settings:email").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            }
            val passInput = styledInput("Password", "settings:password").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                weight(400) // a password inputType resets the typeface to monospace
            }
            val errTv = TextView(this).apply {
                tag = "settings:login_error"
                setTextColor(UiColors.ERROR)
                textSize = 12.5f
                setPadding(0, dp(8), 0, 0)
                visibility = View.GONE
            }
            accountSection.addView(emailInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            accountSection.addView(passInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            accountSection.addView(
                primaryButton("Sign in", "settings:login_btn") {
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
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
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
            addons.forEachIndexed { idx, a ->
                if (idx > 0) addonsListContainer.addView(cardDivider())
                val row = LinearLayout(this@SettingsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, dp(6))
                    addView(TextView(this@SettingsActivity).apply {
                        tag = "addon_row:${a.manifest.id}"
                        text = "${a.manifest.name} v${a.manifest.version}"
                        setTextColor(UiColors.TEXT_PRIMARY)
                        textSize = 13.5f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(Button(this@SettingsActivity).apply {
                        tag = "addon_remove:${a.manifest.id}"
                        text = "Remove"
                        contentDescription = "Remove ${a.manifest.name}"
                        setTextColor(UiColors.ERROR)
                        isAllCaps = false
                        minimumHeight = dp(30)
                        minHeight = dp(30)
                        minimumWidth = 0
                        minWidth = 0
                        background = pressableBg(roundedBg(0x1FFF6B6B, 8, this@SettingsActivity), 8, this@SettingsActivity)
                        textSize = 12f
                        weight(700)
                        setPadding(dp(10), dp(3), dp(10), dp(3))
                        setOnClickListener {
                            app.repository.removeAddon(a.transportUrl)
                            renderAddonsList()
                        }
                    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                        marginStart = dp(8)
                    })
                }
                addonsListContainer.addView(row)
            }
        }
    }

    /** Stremio's settings section heading: a divider above (except the first), an icon and a muted uppercase label. */
    private fun sectionTitle(label: String, iconRes: Int, first: Boolean = false): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (!first) {
            addView(View(this@SettingsActivity).apply { setBackgroundColor(UiColors.DIVIDER) }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(1),
            ).apply { topMargin = dp(22) })
        }
        addView(LinearLayout(this@SettingsActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(if (first) 12 else 26), 0, dp(10))
            addView(ImageView(this@SettingsActivity).apply {
                setImageResource(iconRes)
                setColorFilter(UiColors.TEXT_SECONDARY)
            }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(16) })
            addView(sectionHeader(this@SettingsActivity, label).apply {
                setTextColor(UiColors.TEXT_SECONDARY)
                textSize = 16f
            })
        })
    }

    private fun smallLabel(label: String): TextView = TextView(this).apply {
        text = label
        setTextColor(UiColors.TEXT_SECONDARY)
        textSize = 11.5f
        setPadding(dp(2), dp(2), 0, dp(4))
    }

    private fun cardDivider(): View = View(this).apply {
        setBackgroundColor(UiColors.BORDER_SUBTLE)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
    }

    private fun styledInput(hintText: String, tagName: String): EditText = EditText(this).apply {
        tag = tagName
        hint = hintText
        contentDescription = hintText
        setHintTextColor(UiColors.TEXT_MUTED)
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 13.5f
        isSingleLine = true
        background = outlinedBg(this@SettingsActivity, 12)
        setPadding(dp(14), dp(11), dp(14), dp(11))
    }

    private fun primaryButton(label: String, tagName: String, onClick: () -> Unit): Button = Button(this).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(Color.WHITE)
        textSize = 13.5f
        weight(700)
        isAllCaps = false
        background = accentButtonBg(this@SettingsActivity, 24)
        minimumHeight = dp(46)
        minHeight = dp(46)
        setPadding(dp(20), dp(6), dp(20), dp(6))
        setOnClickListener { onClick() }
    }

    private fun secondaryButton(label: String, tagName: String, onClick: () -> Unit): Button = Button(this).apply {
        tag = tagName
        text = label
        contentDescription = label
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 13.5f
        weight(700)
        isAllCaps = false
        background = pressableBg(outlinedBg(this@SettingsActivity, 14), 14, this@SettingsActivity)
        minimumHeight = dp(46)
        minHeight = dp(46)
        setPadding(dp(18), dp(6), dp(18), dp(6))
        setOnClickListener { onClick() }
    }

    private fun toggleRow(
        title: String,
        subtitle: String?,
        tagName: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit,
    ): LinearLayout {
        val sw = Switch(this).apply {
            tag = tagName
            contentDescription = title
            isChecked = checked
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, Color.parseColor("#C9C6CF")))
            trackTintList = ColorStateList(states, intArrayOf(UiColors.PLAY_GREEN, UiColors.SURFACE_ALT))
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            val textCol = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(this@SettingsActivity).apply {
                    text = title
                    setTextColor(UiColors.TEXT_PRIMARY)
                    textSize = 16f
                    weight(500)
                    includeFontPadding = false
                })
                if (!subtitle.isNullOrBlank()) {
                    addView(TextView(this@SettingsActivity).apply {
                        text = subtitle
                        setTextColor(UiColors.TEXT_MUTED)
                        textSize = 12f
                        setPadding(0, dp(3), 0, 0)
                    })
                }
            }
            addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            })
            addView(sw, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            setOnClickListener { sw.toggle() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
