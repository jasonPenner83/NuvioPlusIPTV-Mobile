package com.nuvio.app.car

import android.graphics.Rect
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import co.touchlab.kermit.Logger

/**
 * Owns the full-screen surface Android Auto gives navigation apps. While a stream plays the
 * surface belongs to ExoPlayer. Otherwise it shows a plain idle card.
 *
 * Taps on the video toggle play/pause, which is the only input the surface reliably gets on
 * head units without a touchpad.
 */
class CarVideoSurface(
    private val carContext: CarContext,
    private val player: CarPlayer,
) : SurfaceCallback {
    private val log = Logger.withTag("NuvioCarSurface")
    private var container: SurfaceContainer? = null
    private var visibleArea: Rect? = null
    var idleMessage: String = "Tap Browse or Search to pick something to watch."
        set(value) {
            field = value
            drawIdleIfNeeded()
        }

    /** Extra line under the idle message, e.g. the passenger page address. */
    var castHint: String? = null
        set(value) {
            field = value
            drawIdleIfNeeded()
        }

    /** Set by the home screen so a tap on the video can also bring the controls back. */
    var onSurfaceTapped: (() -> Unit)? = null

    fun register() {
        player.onActiveChanged = { active ->
            if (active) {
                attachToPlayer()
            } else {
                drawIdleIfNeeded()
            }
        }
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
    }

    fun unregister() {
        player.onActiveChanged = null
        runCatching { carContext.getCarService(AppManager::class.java).setSurfaceCallback(null) }
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        log.d { "Surface available ${surfaceContainer.width}x${surfaceContainer.height} dpi=${surfaceContainer.dpi}" }
        container = surfaceContainer
        if (player.hasActivePlayer) attachToPlayer() else drawIdleIfNeeded()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        player.detachSurface(surfaceContainer.surface)
        if (container === surfaceContainer) container = null
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = visibleArea
        drawIdleIfNeeded()
    }

    override fun onStableAreaChanged(stableArea: Rect) = Unit

    override fun onClick(x: Float, y: Float) {
        if (player.hasActivePlayer) {
            player.togglePlayPause()
        }
        onSurfaceTapped?.invoke()
    }

    private fun attachToPlayer() {
        val c = container ?: return
        player.attachSurface(c.surface, c.width, c.height)
    }

    /**
     * The idle text used to be drawn onto the surface with a Canvas. That connects the surface to
     * the CPU, and the video decoder then can't connect to it, so playback had sound but no
     * picture. The surface now stays untouched until the player uses it, and the idle text is
     * shown by the home screen's template instead.
     */
    private fun drawIdleIfNeeded() {
        onIdleTextChanged?.invoke()
    }

    /** Set by the home screen so it can refresh the idle text it shows. */
    var onIdleTextChanged: (() -> Unit)? = null
}
