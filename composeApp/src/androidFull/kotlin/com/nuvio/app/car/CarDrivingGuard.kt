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

/** Why the video is covered right now, so the cover screen can say so. */
internal enum class CarCoverReason {
    /** The car reports it is moving. */
    MOVING,

    /** The car speed permission has not been granted, so the speed can't be read. */
    NO_PERMISSION,

    /** Permission is granted, but the car (or the host) isn't sending a speed. */
    NO_SPEED,
}

/**
 * Video is for when the car is stopped. This reads the car's speed and, while it is moving
 * (or the car won't say), covers the video with a full-screen "paused while driving" screen.
 * Sound keeps playing, like a music app. When the car stops, the video shows again.
 *
 * Reading the speed needs the CAR_SPEED runtime permission. Android doesn't list it in the
 * phone's app settings, so the app has to ask for it; [start] does that through the car app
 * library, which shows the prompt on the phone.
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
    private val _reason = MutableStateFlow(CarCoverReason.NO_SPEED)
    val reason: StateFlow<CarCoverReason> = _reason.asStateFlow()
    private var cover: CarDrivingScreen? = null
    private var listener: OnCarDataAvailableListener<Speed>? = null

    fun start() {
        scope.launch {
            combine(blocked, player.state) { isBlocked, state -> isBlocked && state.isActive }
                .distinctUntilChanged()
                .collect { cover -> if (cover) showCover() else hideCover() }
        }
        if (hasSpeedPermission()) attachSpeedListener() else requestSpeedPermission()
    }

    /** Asks for the car speed permission (prompt appears on the phone). Safe to call again. */
    fun requestSpeedPermission() {
        _reason.value = CarCoverReason.NO_PERMISSION
        _blocked.value = true
        runCatching {
            carContext.requestPermissions(listOf(CAR_SPEED)) { granted, _ ->
                if (CAR_SPEED in granted) {
                    log.i { "Car speed permission granted" }
                    attachSpeedListener()
                } else {
                    log.w { "Car speed permission refused; video stays covered while playing" }
                    _reason.value = CarCoverReason.NO_PERMISSION
                }
            }
        }.onFailure { log.w(it) { "Could not ask for the car speed permission" } }
    }

    private fun hasSpeedPermission(): Boolean =
        ContextCompat.checkSelfPermission(carContext, CAR_SPEED) == PackageManager.PERMISSION_GRANTED

    private fun attachSpeedListener() {
        if (listener != null) return
        _reason.value = CarCoverReason.NO_SPEED
        runCatching {
            val info = carContext.getCarService(CarHardwareManager::class.java).carInfo
            val l = OnCarDataAvailableListener<Speed> { speed -> onSpeed(speed) }
            info.addSpeedListener(ContextCompat.getMainExecutor(carContext), l)
            listener = l
        }.onFailure {
            log.w(it) { "Car speed unavailable; video stays covered while playing" }
            _blocked.value = true
        }
    }

    private fun onSpeed(speed: Speed) {
        // Some hosts only fill in the display speed, so fall back to it.
        val value = speed.rawSpeedMetersPerSecond.takeIf { it.isUsable() }
            ?: speed.displaySpeedMetersPerSecond.takeIf { it.isUsable() }
        val raw = value?.value
        if (raw == null) {
            // Unknown speed: play it safe.
            _reason.value = CarCoverReason.NO_SPEED
            _blocked.value = true
            return
        }
        _reason.value = CarCoverReason.MOVING
        val metersPerSecond = kotlin.math.abs(raw)
        // Hysteresis so the cover doesn't flicker around walking speed.
        _blocked.value = if (_blocked.value) metersPerSecond > STOPPED_MPS else metersPerSecond > MOVING_MPS
    }

    private fun CarValue<Float>.isUsable(): Boolean = status == CarValue.STATUS_SUCCESS && value != null

    private fun showCover() {
        if (cover != null) return
        val screenManager = carContext.getCarService(ScreenManager::class.java)
        val screen = CarDrivingScreen(carContext, player, reason, ::requestSpeedPermission)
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
        const val CAR_SPEED = "com.google.android.gms.permission.CAR_SPEED"

        /** About 5 km/h: faster than this counts as driving. */
        const val MOVING_MPS = 1.4f

        /** Below about 1 km/h counts as stopped again. */
        const val STOPPED_MPS = 0.3f
    }
}
