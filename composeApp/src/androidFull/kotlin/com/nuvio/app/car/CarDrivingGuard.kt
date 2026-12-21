package com.nuvio.app.car

import android.content.pm.PackageManager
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
 * Full level, which zeroes the speed) are treated as stopped. If the speed can't be read at all,
 * the video stays covered unless the user turned on "Show video when the car doesn't report its
 * speed" on the phone.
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
        CarVideoSettings.load(carContext)
        CarDrivingStatus.update("Waiting for the car's speed…")
        unknownSpeed()
        scope.launch {
            combine(blocked, player.state) { isBlocked, state -> isBlocked && state.isActive }
                .distinctUntilChanged()
                .collect { cover -> if (cover) showCover() else hideCover() }
        }
        if (hasSpeedPermission()) {
            listen()
        } else {
            CarDrivingStatus.update("Nuvio Auto isn't allowed to read the car's speed yet. Allow it on the phone.")
            runCatching {
                carContext.requestPermissions(listOf(SPEED_PERMISSION)) { granted, _ ->
                    if (SPEED_PERMISSION in granted) {
                        listen()
                    } else {
                        CarDrivingStatus.update("Speed permission was denied. Allow it in Settings > Android Auto on the phone.")
                    }
                }
            }.onFailure { log.w(it) { "Couldn't ask for the car speed permission" } }
        }
    }

    private fun hasSpeedPermission(): Boolean =
        ContextCompat.checkSelfPermission(carContext, SPEED_PERMISSION) == PackageManager.PERMISSION_GRANTED

    private fun listen() {
        if (listener != null) return
        runCatching {
            val info = carContext.getCarService(CarHardwareManager::class.java).carInfo
            val l = OnCarDataAvailableListener<Speed> { speed -> onSpeed(speed) }
            info.addSpeedListener(ContextCompat.getMainExecutor(carContext), l)
            listener = l
        }.onFailure {
            log.w(it) { "Car speed unavailable" }
            CarDrivingStatus.update("The car's speed can't be read (${it.javaClass.simpleName}).")
            unknownSpeed()
        }
    }

    private fun onSpeed(speed: Speed) {
        // Some cars fill only the display speed, so fall back to it.
        val value = listOf(speed.rawSpeedMetersPerSecond, speed.displaySpeedMetersPerSecond)
            .firstOrNull { it.status == CarValue.STATUS_SUCCESS && it.value != null }
            ?.value
        if (value == null) {
            CarDrivingStatus.update("The car isn't reporting its speed (${statusName(speed.rawSpeedMetersPerSecond.status)}).")
            unknownSpeed()
            return
        }
        val metersPerSecond = kotlin.math.abs(value)
        CarDrivingStatus.update("Car speed: ${"%.0f".format(metersPerSecond * 3.6f)} km/h")
        // Hysteresis so the cover doesn't flicker around walking speed.
        _blocked.value = if (_blocked.value) metersPerSecond > STOPPED_MPS else metersPerSecond > MOVING_MPS
    }

    /** Unknown speed: play it safe, unless the user chose otherwise on the phone. */
    private fun unknownSpeed() {
        _blocked.value = !CarVideoSettings.videoWithoutSpeed
    }

    private fun statusName(status: Int): String = when (status) {
        CarValue.STATUS_UNAVAILABLE -> "unavailable"
        CarValue.STATUS_UNIMPLEMENTED -> "not supported"
        CarValue.STATUS_UNKNOWN -> "unknown"
        else -> "status $status"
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

    companion object {
        const val SPEED_PERMISSION = "com.google.android.gms.permission.CAR_SPEED"

        /** About 5 km/h: faster than this counts as driving. */
        private const val MOVING_MPS = 1.4f
        /** Below about 1 km/h counts as stopped again. */
        private const val STOPPED_MPS = 0.3f
    }
}

/** Why the video is (or isn't) covered, shown on the driving screen. */
internal object CarDrivingStatus {
    private val _text = MutableStateFlow("")
    val text: StateFlow<String> = _text.asStateFlow()

    fun update(value: String) {
        _text.value = value
    }
}
