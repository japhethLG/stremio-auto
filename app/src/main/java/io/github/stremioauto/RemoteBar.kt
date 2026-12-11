package io.github.stremioauto

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import io.github.stremioauto.player.Gestures
import io.github.stremioauto.ui.weight
import io.github.stremioauto.ui.UiColors
import io.github.stremioauto.ui.dp
import io.github.stremioauto.ui.playButtonBg
import io.github.stremioauto.ui.pressableBg
import io.github.stremioauto.ui.roundedBg
import io.github.stremioauto.ui.styleSeekBar

/**
 * Elevated floating phone mini-player bound to the shared MediaSession (adapted from yt-auto, MIT).
 */
class RemoteBar(
    ctx: Context,
    private val controller: MediaController,
    private val onSwitchToPhone: (() -> Unit)? = null,
) : LinearLayout(ctx) {
    private val handler = Handler(Looper.getMainLooper())
    private var dragging = false
    private var lastCarOpen = CarLink.hasCarPlayer
    private var uiVisible = false

    private val art = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = roundedBg(UiColors.PLACEHOLDER, 6, ctx)
        clipToOutline = true
    }
    private val title = TextView(ctx).apply {
        tag = "remote:title"
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 13.5f
        weight(700)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
    }
    private val subtitle = TextView(ctx).apply {
        tag = "remote:status"
        setTextColor(UiColors.BADGE_GREEN_TEXT)
        textSize = 11.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        setPadding(0, ctx.dp(3), 0, 0)
    }

    private val playPause = ImageButton(ctx).apply {
        tag = "remote:playpause"
        setImageResource(R.drawable.ic_play_arrow)
        contentDescription = ctx.getString(R.string.play)
        background = playButtonBg(ctx, 20)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        minimumWidth = ctx.dp(40)
        minimumHeight = ctx.dp(40)
        setPadding(ctx.dp(9), ctx.dp(9), ctx.dp(9), ctx.dp(9))
        setOnClickListener {
            if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) {
                controller.transportControls.pause()
            } else {
                controller.transportControls.play()
            }
        }
    }
    private val switchPhoneBtn = button(R.drawable.ic_smartphone, R.string.switch_to_phone, "remote:switch_phone", 36) {
        onSwitchToPhone?.invoke()
    }
    private val nextBtn = button(R.drawable.ic_skip_next, R.string.next, "remote:next", 36) {
        controller.transportControls.skipToNext()
    }
    private val rewindBtn = button(R.drawable.ic_replay_10, R.string.rewind_10, "remote:rewind", 34) {
        controller.transportControls.sendCustomAction(CarLink.ACTION_REWIND, null)
    }
    private val forwardBtn = button(R.drawable.ic_forward_10, R.string.forward_10, "remote:forward", 34) {
        controller.transportControls.sendCustomAction(CarLink.ACTION_FORWARD, null)
    }

    private val controlsRow = LinearLayout(ctx).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(switchPhoneBtn, LayoutParams(ctx.dp(36), ctx.dp(36)).apply {
            marginEnd = ctx.dp(6)
        })
        addView(playPause, LayoutParams(ctx.dp(40), ctx.dp(40)))
        addView(nextBtn, LayoutParams(ctx.dp(36), ctx.dp(36)).apply {
            marginStart = ctx.dp(4)
        })
    }

    private val posTv = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_PRIMARY)
        textSize = 11f
        weight(700)
        includeFontPadding = false
        text = "0:00"
    }
    private val durTv = TextView(ctx).apply {
        setTextColor(UiColors.TEXT_MUTED)
        textSize = 11f
        includeFontPadding = false
        text = "0:00"
    }
    private val seek = SeekBar(ctx).apply {
        tag = "remote:seek"
        styleSeekBar(this)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) posTv.text = Gestures.clock(p.toLong())
            }
            override fun onStartTrackingTouch(b: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(b: SeekBar) {
                dragging = false
                controller.transportControls.seekTo(b.progress * 1000L)
            }
        })
    }

    private val timeRow = LinearLayout(ctx).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, ctx.dp(4), 0, 0)
        addView(rewindBtn, LayoutParams(ctx.dp(34), ctx.dp(34)))
        addView(posTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = ctx.dp(2)
        })
        addView(seek, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = ctx.dp(4)
            marginEnd = ctx.dp(4)
        })
        addView(durTv, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = ctx.dp(2)
        })
        addView(forwardBtn, LayoutParams(ctx.dp(34), ctx.dp(34)))
    }

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = update()
        override fun onPlaybackStateChanged(state: PlaybackState?) = update()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!uiVisible) return
            if (CarLink.hasCarPlayer != lastCarOpen) update()
            updateTime()
            handler.postDelayed(this, 1000L)
        }
    }

    init {
        tag = "phone:remote_bar"
        orientation = VERTICAL
        setBackgroundColor(Color.TRANSPARENT)
        setPadding(ctx.dp(10), ctx.dp(6), ctx.dp(10), ctx.dp(6))

        val card = LinearLayout(ctx).apply {
            orientation = VERTICAL
            background = roundedBg(
                fillColor = UiColors.SURFACE_ELEVATED,
                radiusDp = 14,
                context = ctx,
                strokeColor = UiColors.OUTLINE,
                strokeDp = 1,
            )
            setPadding(ctx.dp(10), ctx.dp(8), ctx.dp(10), ctx.dp(6))

            val topRow = LinearLayout(ctx).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(art, LayoutParams(ctx.dp(36), ctx.dp(50)))
                addView(LinearLayout(ctx).apply {
                    orientation = VERTICAL
                    setPadding(ctx.dp(10), 0, ctx.dp(8), 0)
                    addView(title)
                    addView(subtitle)
                }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(controlsRow)
            }
            addView(topRow)
            addView(timeRow)
        }
        addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        controller.registerCallback(callback, handler)
        update()
    }

    fun setUiVisible(visible: Boolean) {
        if (uiVisible == visible) return
        uiVisible = visible
        handler.removeCallbacks(tick)
        if (visible) {
            update()
            handler.post(tick)
        }
    }

    fun refreshNow() = update()

    fun release() {
        uiVisible = false
        handler.removeCallbacks(tick)
        controller.unregisterCallback(callback)
    }

    private fun button(iconRes: Int, labelRes: Int, tagName: String, sizeDp: Int, onClick: () -> Unit): ImageButton =
        ImageButton(context).apply {
            tag = tagName
            setImageResource(iconRes)
            contentDescription = context.getString(labelRes)
            background = pressableBg(roundedBg(0x14FFFFFF, sizeDp / 2, context), sizeDp / 2, context)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            minimumWidth = context.dp(sizeDp)
            minimumHeight = context.dp(sizeDp)
            setPadding(context.dp(7), context.dp(7), context.dp(7), context.dp(7))
            setOnClickListener { onClick() }
        }

    private fun update() {
        val m = controller.metadata
        val s = controller.playbackState
        val pending = s?.state == PlaybackState.STATE_ERROR
        lastCarOpen = CarLink.hasCarPlayer

        if (!pending && !lastCarOpen && m == null) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE

        if (pending) {
            title.text = s?.errorMessage ?: context.getString(R.string.open_car_to_play)
            title.maxLines = 2
            subtitle.setTextColor(UiColors.ACCENT_LIGHT)
            subtitle.text = CarLink.pending?.name.orEmpty()
            subtitle.visibility = if (subtitle.text.isNullOrBlank()) View.GONE else View.VISIBLE
            art.visibility = View.GONE
            controlsRow.visibility = View.GONE
            timeRow.visibility = View.GONE
            return
        }

        title.maxLines = 1
        title.text = m?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: context.getString(R.string.app_name)
        subtitle.visibility = View.VISIBLE
        if (lastCarOpen) {
            val artist = m?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            subtitle.setTextColor(UiColors.BADGE_GREEN_TEXT)
            subtitle.text = if (artist.isNotBlank()) "● Playing in Car · $artist" else "● Playing in Car"
        } else {
            subtitle.setTextColor(UiColors.TEXT_SECONDARY)
            subtitle.text = context.getString(R.string.open_car_to_control)
        }
        val bmp = m?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
        art.setImageBitmap(bmp)
        art.visibility = if (bmp != null) View.VISIBLE else View.GONE
        controlsRow.visibility = View.VISIBLE
        timeRow.visibility = View.VISIBLE

        val isPlaying = s?.state == PlaybackState.STATE_PLAYING
        playPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        playPause.contentDescription = context.getString(if (isPlaying) R.string.pause else R.string.play)

        val dSec = ((m?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000L).coerceAtLeast(0L)
        seek.max = dSec.toInt()
        seek.isEnabled = dSec > 0 && lastCarOpen
        switchPhoneBtn.visibility = if (lastCarOpen && onSwitchToPhone != null) View.VISIBLE else View.GONE
        playPause.isEnabled = lastCarOpen
        nextBtn.isEnabled = lastCarOpen
        rewindBtn.isEnabled = lastCarOpen
        forwardBtn.isEnabled = lastCarOpen
        controlsRow.alpha = if (lastCarOpen) 1f else 0.45f
        durTv.text = Gestures.clock(dSec)
        updateTime()
    }

    private fun updateTime() {
        val s = controller.playbackState ?: return
        if (dragging || s.position < 0) return
        val elapsed = if (s.state == PlaybackState.STATE_PLAYING) {
            SystemClock.elapsedRealtime() - s.lastPositionUpdateTime
        } else {
            0L
        }
        val max = seek.max.toLong()
        val sec = ((s.position + (elapsed * s.playbackSpeed).toLong()) / 1000L).let {
            if (max > 0) it.coerceIn(0L, max) else it.coerceAtLeast(0L)
        }
        seek.progress = sec.toInt()
        posTv.text = Gestures.clock(sec)
    }
}
