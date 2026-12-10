package io.github.stremioauto.car

import android.graphics.Rect
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.github.stremioauto.R

/**
 * Android Auto Navigation Screen that requests the raw Surface via SurfaceCallback
 * and delegates rendering & input to CarSurfaceHost.
 */
class CarScreen(ctx: CarContext) : Screen(ctx), SurfaceCallback {
    val host: CarSurfaceHost = CarSurfaceHost(
        context = ctx,
        onInvalidateTemplate = { invalidate() },
        onRequestSearch = { openSearch() },
    )

    private fun openSearch() {
        screenManager.push(CarSearchScreen(carContext) { query -> host.showSearch(query) })
    }

    init {
        ctx.getCarService(AppManager::class.java).setSurfaceCallback(this)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                runCatching { carContext.getCarService(AppManager::class.java).setSurfaceCallback(null) }
                host.release()
            }
        })
    }

    private fun icon(resId: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()

    private fun ActionStrip.Builder.addActionMaybePinned(action: Action, pin: Boolean): ActionStrip.Builder =
        addAction(if (pin) Action.Builder(action).setFlags(Action.FLAG_IS_PERSISTENT).build() else action)

    override fun onGetTemplate(): Template {
        val inPlayer = host.inPlayer
        val playing = host.isPlaying
        val apiLevel = runCatching { carContext.carAppApiLevel }.getOrDefault(1)
        val pin = SurfaceRules.stripsPinned(inPlayer, playing, apiLevel)

        val actionStrip = ActionStrip.Builder()
            .addActionMaybePinned(
                Action.Builder()
                    .setIcon(icon(R.drawable.ic_arrow_back))
                    .setOnClickListener { host.back() }
                    .build(),
                pin,
            )
            .addActionMaybePinned(
                Action.Builder()
                    .setIcon(icon(R.drawable.ic_home))
                    .setOnClickListener { host.home() }
                    .build(),
                pin,
            )
            .apply {
                if (inPlayer) {
                    addActionMaybePinned(
                        Action.Builder()
                            .setIcon(icon(if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow))
                            .setOnClickListener { host.togglePlayPause() }
                            .build(),
                        pin,
                    )
                }
            }
            .addActionMaybePinned(
                Action.Builder()
                    .setIcon(icon(R.drawable.ic_search))
                    .setOnClickListener { openSearch() }
                    .build(),
                pin,
            )
            .build()

        val mapStripBuilder = ActionStrip.Builder()
        if (inPlayer) {
            mapStripBuilder.addActionMaybePinned(
                Action.Builder()
                    .setIcon(icon(R.drawable.ic_subtitles))
                    .setOnClickListener {
                        host.player?.let { p -> screenManager.push(CarTracksScreen(carContext, p)) }
                    }
                    .build(),
                pin,
            )
            if (host.hasNextEpisode) {
                mapStripBuilder.addActionMaybePinned(
                    Action.Builder()
                        .setIcon(icon(R.drawable.ic_skip_next))
                        .setOnClickListener { host.nextEpisode() }
                        .build(),
                    pin,
                )
            }
        } else {
            mapStripBuilder.addActionMaybePinned(
                Action.Builder()
                    .setIcon(icon(R.drawable.ic_settings))
                    .setOnClickListener {
                        screenManager.push(CarSettingsScreen(carContext) {
                            host.playerPage?.applyVisualSettings()
                            invalidate()
                        })
                    }
                    .build(),
                pin,
            )
        }

        return NavigationTemplate.Builder()
            .setActionStrip(actionStrip)
            .setMapActionStrip(mapStripBuilder.build())
            .build()
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        val surface = surfaceContainer.surface ?: return
        host.attach(surface, surfaceContainer.width, surfaceContainer.height, surfaceContainer.dpi)
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        host.detachSurface()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        host.setVisibleArea(visibleArea)
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        host.setStableArea(stableArea)
    }

    override fun onClick(x: Float, y: Float) {
        host.click(x, y)
    }

    override fun onScroll(distanceX: Float, distanceY: Float) {
        host.scroll(distanceX, distanceY)
    }

    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        host.scale(focusX, focusY, scaleFactor)
    }
}
