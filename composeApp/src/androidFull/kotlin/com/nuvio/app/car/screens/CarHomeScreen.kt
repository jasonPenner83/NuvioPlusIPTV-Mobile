package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MessageInfo
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.core.graphics.drawable.IconCompat
import com.nuvio.app.R
import com.nuvio.app.car.CarPlaybackState
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.CarVideoSurface
import com.nuvio.app.car.formatCarTime
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Root screen. It is a navigation template, so the video surface shows behind it. The action
 * strip opens the landing page, search and Live TV; the map action strip carries the playback controls.
 */
class CarHomeScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    private val surface: CarVideoSurface,
) : NuvioCarScreen(carContext) {
    private var controlsVisible = true
    private var hideJob: Job? = null
    private var lastState = CarPlaybackState()

    init {
        surface.onSurfaceTapped = { showControls() }
        surface.onIdleTextChanged = { invalidateSoon(minIntervalMs = 500L) }
        scope.launch {
            player.state.collect { state ->
                val previous = lastState
                lastState = state
                val changed = previous.isActive != state.isActive ||
                    previous.isPlaying != state.isPlaying ||
                    previous.isBuffering != state.isBuffering ||
                    previous.title != state.title ||
                    previous.error != state.error
                if (changed) {
                    if (!state.isPlaying || state.error != null) showControls(autoHide = false)
                    else showControls()
                } else if (controlsVisible && state.isActive) {
                    // Keep the clock moving while the info card is up, without flooding the host.
                    invalidateSoon(minIntervalMs = 5_000L)
                }
            }
        }
    }

    private fun showControls(autoHide: Boolean = true) {
        controlsVisible = true
        hideJob?.cancel()
        if (autoHide && lastState.isPlaying) {
            hideJob = scope.launch {
                delay(CONTROLS_TIMEOUT_MS)
                controlsVisible = false
                invalidate()
            }
        }
        invalidate()
    }

    override fun onGetTemplate(): Template {
        val state = lastState
        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Home")
                    .setIcon(icon(R.drawable.car_ic_home))
                    .setOnClickListener { screenManager.push(CarStartScreen(carContext, player)) }
                    .build(),
            )
            .addAction(
                // Navigation action strips allow only one titled action.
                Action.Builder()
                    .setIcon(icon(R.drawable.car_ic_search))
                    .setOnClickListener { screenManager.push(CarSearchScreen(carContext, player)) }
                    .build(),
            )
            .addAction(
                Action.Builder()
                    .setIcon(icon(R.drawable.car_ic_tv))
                    .setOnClickListener { screenManager.push(CarTvScreen(carContext, player)) }
                    .build(),
            )
            .apply {
                if (state.isActive) {
                    addAction(
                        Action.Builder()
                            .setIcon(icon(R.drawable.car_ic_stop))
                            .setOnClickListener { player.stop() }
                            .build(),
                    )
                }
            }
            .build()

        val builder = NavigationTemplate.Builder()
            .setActionStrip(actionStrip)
            .setBackgroundColor(CarColor.createCustom(0xFF020404.toInt(), 0xFF020404.toInt()))

        val liveTv = state.isActive && CarTvPlayback.isCurrent(player)
        if (state.isActive) {
            builder.setMapActionStrip(
                ActionStrip.Builder()
                    .addAction(
                        Action.Builder()
                            .setIcon(icon(if (liveTv) R.drawable.car_ic_prev else R.drawable.car_ic_replay))
                            .setOnClickListener {
                                if (liveTv) CarTvPlayback.step(carContext, player, -1) else player.seekBy(-SEEK_BACK_MS)
                                showControls()
                            }
                            .build(),
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(icon(if (state.isPlaying) R.drawable.car_ic_pause else R.drawable.car_ic_play))
                            .setOnClickListener { player.togglePlayPause() }
                            .build(),
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(icon(if (liveTv) R.drawable.car_ic_next else R.drawable.car_ic_forward))
                            .setOnClickListener {
                                if (liveTv) CarTvPlayback.step(carContext, player, 1) else player.seekBy(SEEK_FORWARD_MS)
                                showControls()
                            }
                            .build(),
                    )
                    .addAction(
                        Action.Builder()
                            .setIcon(icon(R.drawable.car_ic_tune))
                            .setOnClickListener { screenManager.push(CarVideoSettingsScreen(carContext, player)) }
                            .build(),
                    )
                    .build(),
            )
        }

        if (state.isActive && controlsVisible) {
            val status = when {
                state.error != null -> "Playback error: ${state.error}"
                state.isBuffering -> "Buffering…"
                liveTv || state.isLive -> "LIVE" + if (!state.isPlaying) "  (paused)" else ""
                state.durationMs > 0 -> "${formatCarTime(state.positionMs)} / ${formatCarTime(state.durationMs)}" +
                    if (!state.isPlaying) "  (paused)" else ""
                else -> formatCarTime(state.positionMs)
            }
            val info = MessageInfo.Builder(state.title ?: "Nuvio Auto")
                .setText(listOfNotNull(state.subtitle, status).joinToString("  •  "))
                .build()
            builder.setNavigationInfo(info)
        }

        if (!state.isActive) {
            val idle = listOfNotNull(surface.idleMessage, surface.castHint).joinToString("\n")
            builder.setNavigationInfo(MessageInfo.Builder("Nuvio Auto").setText(idle).build())
        }

        return builder.build()
    }

    private fun icon(resId: Int): CarIcon =
        CarIcon.Builder(IconCompat.createWithResource(carContext, resId)).build()

    private companion object {
        const val CONTROLS_TIMEOUT_MS = 6_000L
        const val SEEK_BACK_MS = 15_000L
        const val SEEK_FORWARD_MS = 30_000L
    }
}
