package com.nuvio.app.car

import androidx.car.app.CarContext
import androidx.car.app.ScreenManager
import androidx.car.app.hardware.CarHardwareManager
import androidx.car.app.hardware.common.CarValue
import androidx.car.app.hardware.common.OnCarDataAvailableListener
import androidx.car.app.hardware.info.Speed
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import com.nuvio.app.car.screens.CarDrivingScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Video is for when the car is stopped. This reads the car's speed and, while it is moving
 * (or the car won't say), covers the video with a full-screen "paused while driving" screen.
 * Sound keeps playing, like a music app. When the car stops, the video shows again.
 *
 * Setups that report the car as stopped (for example aa-proxy-rs with video_in_motion at the
 * Full level, which zeroes the speed) are treated as stopped.
 */
internal class CarDrivingGuard(
    private val carContext: CarContext,
    private val player: CarPlayer,
) {
    private val log = Logger.withTag("NuvioCarDriving")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _blocked = MutableStateFlow(true)
    val blocked: StateFlow<Boolean> = _blocked.asStateFlow()
    private var cover: CarDrivingScreen? = null
    private var listener: OnCarDataAvailableListener<Speed>? = null

    fun start() {
        val ok = runCatching {
            val info = carContext.getCarService(CarHardwareManager::class.java).carInfo
            val l = OnCarDataAvailableListener<Speed> { speed -> onSpeed(speed) }
            info.addSpeedListener(ContextCompat.getMainExecutor(carContext), l)
            listener = l
        }.onFailure { log.w(it) { "Car speed unavailable; video stays covered while playing" } }.isSuccess
        if (!ok) _blocked.value = true
        scope.launch {
            combine(blocked, player.state) { isBlocked, state -> isBlocked && state.isActive }
                .distinctUntilChanged()
                .collect { cover -> if (cover) showCover() else hideCover() }
        }
    }

    private fun onSpeed(speed: Speed) {
        val value = speed.rawSpeedMetersPerSecond
        if (value.status != CarValue.STATUS_SUCCESS || value.value == null) {
            // Unknown speed: play it safe.
            _blocked.value = true
            return
        }
        val metersPerSecond = kotlin.math.abs(value.value!!)
        // Hysteresis so the cover doesn't flicker around walking speed.
        _blocked.value = if (_blocked.value) metersPerSecond > STOPPED_MPS else metersPerSecond > MOVING_MPS
    }

    private fun showCover() {
        if (cover != null) return
        val screenManager = carContext.getCarService(ScreenManager::class.java)
        val screen = CarDrivingScreen(carContext, player)
        cover = screen
        screenManager.push(screen)
    }

    private fun hideCover() {
        val screen = cover ?: return
        cover = null
        runCatching { screen.finish() }
    }

    fun stop() {
        listener?.let { l ->
            runCatching { carContext.getCarService(CarHardwareManager::class.java).carInfo.removeSpeedListener(l) }
        }
        listener = null
        scope.cancel()
    }

    private companion object {
        /** About 5 km/h: faster than this counts as driving. */
        const val MOVING_MPS = 1.4f
        /** Below about 1 km/h counts as stopped again. */
        const val STOPPED_MPS = 0.3f
    }
}
