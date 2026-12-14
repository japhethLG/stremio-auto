package io.github.stremioauto

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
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
import android.widget.Toast
import androidx.core.content.FileProvider
import io.github.stremioauto.data.AddonClient
import io.github.stremioauto.data.CatalogRef
import io.github.stremioauto.data.DiagnosticsExporter
import io.github.stremioauto.data.SubtitleBgOpacity
import io.github.stremioauto.data.SubtitleColor
import io.github.stremioauto.data.SubtitleEdge
import io.github.stremioauto.data.SubtitleSize
import io.github.stremioauto.data.VideoAspect
import io.github.stremioauto.offline.formatBytesShort
import io.github.stremioauto.ui.weight
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.accentButtonBg
import io.github.stremioauto.ui.appBackground
import io.github.stremioauto.ui.outlinedBg
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.pillBadge
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.rowTitle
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

        // 2. Built-in streaming server
        body.addView(sectionTitle("Streaming server", R.drawable.ic_layers))
        val serverCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        serverStatusTv = TextView(this).apply {
            tag = "settings:server_status"
            setTextColor(UiColors.TEXT_SECONDARY)
            textSize = 12.5f
            text = "Starting built-in server…"
            setPadding(0, dp(2), 0, dp(10))
        }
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
        scope.launch {
            try {
                val url = withContext(Dispatchers.IO) {
                    app.settings.effectiveServerUrl(this@SettingsActivity)
                }
                serverStatusTv.setTextColor(UiColors.BADGE_GREEN_TEXT)
                serverStatusTv.text = "● Built-in server active at $url"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                serverStatusTv.setTextColor(UiColors.ERROR)
                serverStatusTv.text = t.message ?: "Failed to start built-in server"
            }
        }
        body.addView(serverCard)

        // 3. Offline & Downloads
        body.addView(sectionTitle("Offline & downloads", R.drawable.ic_download))
        val offlineCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }
        offlineCard.addView(
            toggleRow(
                title = "Download on Wi-Fi only",
                subtitle = "Prevents accidental mobile data usage for offline downloads",
                tagName = "settings:dl_wifi_only",
                checked = app.settings.downloadWifiOnly,
            ) { checked -> app.settings.downloadWifiOnly = checked },
        )
        offlineCard.addView(cardDivider())
        offlineCard.addView(
            toggleRow(
                title = "Pause downloads while streaming",
                subtitle = "Pauses background queue while watching another title online",
                tagName = "settings:dl_pause_streaming",
                checked = app.settings.pauseDownloadsWhileStreaming,
            ) { checked -> app.settings.pauseDownloadsWhileStreaming = checked },
        )
        offlineCard.addView(cardDivider())
        offlineCard.addView(
            toggleRow(
                title = "Thermal & battery protection",
                subtitle = "Throttles or pauses downloads if phone heats up or battery is below 15%",
                tagName = "settings:dl_thermal",
                checked = app.settings.downloadThermalProtection,
            ) { checked -> app.settings.downloadThermalProtection = checked },
        )
        offlineCard.addView(cardDivider())
        offlineCard.addView(
            toggleRow(
                title = "Auto-delete watched downloads",
                subtitle = "Automatically frees space once a downloaded title is finished",
                tagName = "settings:dl_auto_delete",
                checked = app.settings.autoDeleteWatchedDownloads,
            ) { checked -> app.settings.autoDeleteWatchedDownloads = checked },
        )
        offlineCard.addView(cardDivider())

        val limitOptions = listOf(
            0L to "Unlimited",
            5L * 1024L * 1024L * 1024L to "5 GB",
            10L * 1024L * 1024L * 1024L to "10 GB",
            25L * 1024L * 1024L * 1024L to "25 GB",
            50L * 1024L * 1024L * 1024L to "50 GB",
        )
        fun limitLabel(bytes: Long): String = limitOptions.firstOrNull { it.first == bytes }?.second ?: "Unlimited"
        val limitBtn = secondaryButton("Storage limit: ${limitLabel(app.settings.downloadStorageLimitBytes)}", "settings:dl_storage_limit") {}
        limitBtn.setOnClickListener {
            val curIdx = limitOptions.indexOfFirst { it.first == app.settings.downloadStorageLimitBytes }.coerceAtLeast(0)
            val next = limitOptions[(curIdx + 1) % limitOptions.size]
            app.settings.downloadStorageLimitBytes = next.first
            limitBtn.text = "Storage limit: ${next.second}"
        }
        offlineCard.addView(limitBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
            bottomMargin = dp(8)
        })

        lateinit var clearDlBtn: Button
        fun clearLabel(): String {
            val used = app.downloads.usedSpaceBytes()
            return if (used > 0L) "Clear all downloads (${formatBytesShort(used)})" else "Clear all downloads (0 B)"
        }
        clearDlBtn = secondaryButton(clearLabel(), "settings:dl_clear_all") {
            app.downloads.clearAll()
            clearDlBtn.text = clearLabel()
        }
        offlineCard.addView(clearDlBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        body.addView(offlineCard)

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

        val subColorBtn = secondaryButton("Subtitle color: ${app.settings.subtitleColor.label}", "settings:sub_color") {}
        subColorBtn.setOnClickListener {
            val entries = SubtitleColor.entries
            val next = entries[(entries.indexOf(app.settings.subtitleColor) + 1) % entries.size]
            app.settings.subtitleColor = next
            subColorBtn.text = "Subtitle color: ${next.label}"
        }
        playbackCard.addView(subColorBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val subBgBtn = secondaryButton("Subtitle background: ${app.settings.subtitleBgOpacity.label}", "settings:sub_bg") {}
        subBgBtn.setOnClickListener {
            val entries = SubtitleBgOpacity.entries
            val next = entries[(entries.indexOf(app.settings.subtitleBgOpacity) + 1) % entries.size]
            app.settings.subtitleBgOpacity = next
            subBgBtn.text = "Subtitle background: ${next.label}"
        }
        playbackCard.addView(subBgBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val subEdgeBtn = secondaryButton("Subtitle edge: ${app.settings.subtitleEdge.label}", "settings:sub_edge") {}
        subEdgeBtn.setOnClickListener {
            val entries = SubtitleEdge.entries
            val next = entries[(entries.indexOf(app.settings.subtitleEdge) + 1) % entries.size]
            app.settings.subtitleEdge = next
            subEdgeBtn.text = "Subtitle edge: ${next.label}"
        }
        playbackCard.addView(subEdgeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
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
        playbackCard.addView(cardDivider())
        playbackCard.addView(
            toggleRow(
                title = "Audio-only drive mode in car",
                subtitle = "Start Android Auto playback in distraction-free audio-only mode (saves heat & battery)",
                tagName = "settings:audio_only_drive_mode",
                checked = app.settings.audioOnlyDriveModeInCar,
            ) { app.settings.audioOnlyDriveModeInCar = it },
        )
        playbackCard.addView(cardDivider())
        playbackCard.addView(
            toggleRow(
                title = "Auto-failover backup streams",
                subtitle = "Automatically switch to the next ranked stream if playback stalls or errors",
                tagName = "settings:auto_failover",
                checked = app.settings.autoFailoverEnabled,
            ) { app.settings.autoFailoverEnabled = it },
        )
        playbackCard.addView(cardDivider())
        playbackCard.addView(
            toggleRow(
                title = "Smart Skip Intro button",
                subtitle = "Show IntroDB/AniSkip or +85s skip pill during episode openings",
                tagName = "settings:skip_intro",
                checked = app.settings.skipIntroEnabled,
            ) { app.settings.skipIntroEnabled = it },
        )
        playbackCard.addView(cardDivider())
        playbackCard.addView(
            toggleRow(
                title = "Hands-free auto-skip intro",
                subtitle = "Automatically skip verified IntroDB/AniSkip intros & recaps without tapping",
                tagName = "settings:auto_skip_intro",
                checked = app.settings.autoSkipIntro,
            ) { app.settings.autoSkipIntro = it },
        )
        body.addView(playbackCard)

        // 4b. Auto-pick stream rules
        body.addView(sectionTitle("Auto-pick streams", R.drawable.ic_play_arrow))
        val autoPickCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }
        autoPickCard.addView(
            toggleRow(
                title = "Auto-pick best stream on episode tap",
                subtitle = "Skip the stream picker and start the top-ranked stream immediately",
                tagName = "settings:auto_pick_enabled",
                checked = app.settings.autoPickStreamEnabled,
            ) { app.settings.autoPickStreamEnabled = it },
        )
        autoPickCard.addView(cardDivider())
        autoPickCard.addView(
            toggleRow(
                title = "Prefer Debrid & direct HTTP",
                subtitle = "Rank instant Debrid and direct streams above P2P torrents",
                tagName = "settings:auto_pick_debrid",
                checked = app.settings.autoPickPreferDebrid,
            ) { app.settings.autoPickPreferDebrid = it },
        )
        autoPickCard.addView(cardDivider())

        val resOptions = listOf(0 to "Any (4K)", 1080 to "1080p", 720 to "720p")
        fun resLabel(v: Int): String = resOptions.firstOrNull { it.first == v }?.second ?: "1080p"
        val resBtn = secondaryButton("Max resolution: ${resLabel(app.settings.autoPickMaxResolution)}", "settings:auto_pick_res") {}
        resBtn.setOnClickListener {
            val idx = resOptions.indexOfFirst { it.first == app.settings.autoPickMaxResolution }.coerceAtLeast(0)
            val next = resOptions[(idx + 1) % resOptions.size]
            app.settings.autoPickMaxResolution = next.first
            resBtn.text = "Max resolution: ${next.second}"
        }
        autoPickCard.addView(resBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
            bottomMargin = dp(8)
        })

        val sizeOptions = listOf(0 to "Any", 2 to "2 GB", 5 to "5 GB", 10 to "10 GB", 20 to "20 GB")
        fun sizeLabel(v: Int): String = sizeOptions.firstOrNull { it.first == v }?.second ?: "Any"
        val sizeBtn = secondaryButton("Max file size: ${sizeLabel(app.settings.autoPickMaxSizeGb)}", "settings:auto_pick_size") {}
        sizeBtn.setOnClickListener {
            val idx = sizeOptions.indexOfFirst { it.first == app.settings.autoPickMaxSizeGb }.coerceAtLeast(0)
            val next = sizeOptions[(idx + 1) % sizeOptions.size]
            app.settings.autoPickMaxSizeGb = next.first
            sizeBtn.text = "Max file size: ${next.second}"
        }
        autoPickCard.addView(sizeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })

        val seedOptions = listOf(0 to "Any", 5 to "5+", 15 to "15+", 30 to "30+")
        fun seedLabel(v: Int): String = seedOptions.firstOrNull { it.first == v }?.second ?: "5+"
        val seedBtn = secondaryButton("Min P2P seeders: ${seedLabel(app.settings.autoPickMinSeeders)}", "settings:auto_pick_seeders") {}
        seedBtn.setOnClickListener {
            val idx = seedOptions.indexOfFirst { it.first == app.settings.autoPickMinSeeders }.coerceAtLeast(0)
            val next = seedOptions[(idx + 1) % seedOptions.size]
            app.settings.autoPickMinSeeders = next.first
            seedBtn.text = "Min P2P seeders: ${next.second}"
        }
        autoPickCard.addView(seedBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        body.addView(autoPickCard)

        // 4c. Home & diagnostics
        body.addView(sectionTitle("Home & diagnostics", R.drawable.ic_share))
        val toolsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = null
            setPadding(dp(14), dp(10), dp(14), dp(12))
        }
        toolsCard.addView(
            secondaryButton("Customize Home rows", "settings:customize_home") {
                openCustomizeHomeRowsDialog()
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            },
        )
        toolsCard.addView(
            secondaryButton("Export diagnostics report", "settings:export_diag") {
                exportDiagnosticsReport()
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        body.addView(toolsCard)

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

    private fun openCustomizeHomeRowsDialog() {
        scope.launch {
            val allRefs = try {
                AddonClient.boardCatalogs(app.repository.addons()).filter { !it.catalog.hasRequiredExtras() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            if (allRefs.isEmpty()) {
                Toast.makeText(this@SettingsActivity, "No Home catalog rows found", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val savedOrder = app.settings.homeRowOrder
            val rank = savedOrder.withIndex().associate { (i, key) -> key to i }
            val ordered = allRefs.withIndex()
                .sortedWith(compareBy<IndexedValue<CatalogRef>>({ rank[it.value.key] ?: Int.MAX_VALUE }, { it.index }))
                .map { it.value }
                .toMutableList()
            val hidden = app.settings.hiddenHomeRows.toMutableSet()

            val container = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            fun rebuildList() {
                container.removeAllViews()
                ordered.forEachIndexed { index, ref ->
                    val isHidden = ref.key in hidden
                    val row = LinearLayout(this@SettingsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(6), 0, dp(6))
                        addView(TextView(this@SettingsActivity).apply {
                            text = rowTitle(ref)
                            setTextColor(if (isHidden) UiColors.TEXT_MUTED else UiColors.TEXT_PRIMARY)
                            textSize = 14f
                            weight(if (isHidden) 400 else 600)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

                        fun miniBtn(label: String, enabled: Boolean = true, onClick: () -> Unit): TextView =
                            TextView(this@SettingsActivity).apply {
                                text = label
                                setTextColor(if (enabled) UiColors.TEXT_PRIMARY else UiColors.TEXT_MUTED)
                                textSize = 12.5f
                                weight(700)
                                gravity = Gravity.CENTER
                                background = roundedBg(UiColors.SURFACE_ELEVATED, 8, this@SettingsActivity)
                                setPadding(dp(9), dp(5), dp(9), dp(5))
                                isEnabled = enabled
                                alpha = if (enabled) 1f else 0.4f
                                setOnClickListener { onClick() }
                            }

                        addView(miniBtn(if (isHidden) "Hidden" else "Shown") {
                            if (ref.key in hidden) hidden.remove(ref.key) else hidden.add(ref.key)
                            rebuildList()
                        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(6)
                        })
                        addView(miniBtn("▲", enabled = index > 0) {
                            val item = ordered.removeAt(index)
                            ordered.add(index - 1, item)
                            rebuildList()
                        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(4)
                        })
                        addView(miniBtn("▼", enabled = index < ordered.lastIndex) {
                            val item = ordered.removeAt(index)
                            ordered.add(index + 1, item)
                            rebuildList()
                        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginStart = dp(4)
                        })
                    }
                    container.addView(row)
                }
            }
            rebuildList()

            val scroll = ScrollView(this@SettingsActivity).apply {
                addView(container)
            }
            AlertDialog.Builder(this@SettingsActivity)
                .setTitle("Customize Home rows")
                .setView(scroll)
                .setPositiveButton("Save") { _, _ ->
                    app.settings.homeRowOrder = ordered.map { it.key }
                    app.settings.hiddenHomeRows = hidden
                    Toast.makeText(this@SettingsActivity, "Home rows updated", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Reset") { _, _ ->
                    app.settings.resetHomeRowPreferences()
                    Toast.makeText(this@SettingsActivity, "Home rows reset", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun exportDiagnosticsReport() {
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    DiagnosticsExporter.writeReportFile(this@SettingsActivity, app)
                }
                val uri = FileProvider.getUriForFile(
                    this@SettingsActivity,
                    "${BuildConfig.APPLICATION_ID}.updates",
                    file,
                )
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Stremio Auto Diagnostics (${BuildConfig.VERSION_NAME})")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share diagnostics report"))
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Toast.makeText(this@SettingsActivity, "Export failed: ${t.message}", Toast.LENGTH_SHORT).show()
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
