package com.nuvio.app.car

import android.content.Context
import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.nuvio.app.NuvioAppBootstrap
import com.nuvio.app.car.cast.CarCastCommand
import com.nuvio.app.car.media.CarMediaHub
import com.nuvio.app.car.cast.CarCastHub
import com.nuvio.app.car.cast.CarCastWebServer
import com.nuvio.app.car.cast.DlnaRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import com.nuvio.app.car.screens.CarHomeScreen
import com.nuvio.app.car.screens.CarStartScreen
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.profiles.ProfileRepository

/**
 * Nuvio Auto entry point. Android Auto binds to this service when the user opens Nuvio on the car
 * screen.
 *
 * The app is declared in the NAVIGATION category so the host hands it a full-screen drawing
 * surface (meant for maps). [CarVideoSurface] renders ExoPlayer onto that surface. Google Play
 * does not allow this, so it only ships in the sideloaded `full` build, and the host has to
 * have "Unknown sources" enabled in Android Auto's developer settings.
 */
class NuvioCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        // Sideloaded personal build: accept any host (Android Auto, the desktop head unit, or
        // a host behind aa-proxy-rs).
        HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    @Suppress("DEPRECATION")
    override fun onCreateSession(): Session = NuvioCarSession()
}

class NuvioCarSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        CarAppData.ensureReady(carContext.applicationContext)
        val player = CarPlayer(carContext)
        val surface = CarVideoSurface(carContext, player)
        surface.register()
        val cast = CarCastBridge(carContext, player, surface)
        cast.start()
        val driving = CarDrivingGuard(carContext, player)
        CarMediaHub.register(carContext, player)
        val autoNext = CarAutoNext(carContext, player)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                driving.start()
                autoNext.start()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                driving.stop()
                autoNext.stop()
                CarMediaHub.unregister(player)
                cast.stop()
                surface.unregister()
                player.release()
            }
        })
        // The video screen is the root; the landing page opens on top of it, and Back reveals it.
        val home = CarHomeScreen(carContext, player, surface)
        carContext.getCarService(ScreenManager::class.java).push(home)
        return CarStartScreen(carContext, player)
    }
}

/** Brings up the parts of the app the car screens need when the phone UI never started. */
internal object CarAppData {
    fun ensureReady(context: android.content.Context) {
        NuvioAppBootstrap.ensureInitialized(context)
        if (!ProfileRepository.state.value.isLoaded) {
            runCatching { ProfileRepository.loadCachedProfiles() }
        }
        AddonRepository.initialize()
    }
}

/**
 * Connects the car to [CarCastHub]: plays what phones send (share sheet or the passenger page),
 * runs remote commands, and runs the passenger web server while the car session is alive.
 */
internal class CarCastBridge(
    context: Context,
    private val player: CarPlayer,
    private val surface: CarVideoSurface,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val web = CarCastWebServer()
    private val dlna = DlnaRenderer(context.applicationContext, player)
    private val appContext = context.applicationContext

    fun start() {
        CarCastHub.carConnected = true
        CarVideoSettings.load(appContext)
        // Passenger features can be switched off in the phone's Settings > Android Auto.
        if (CarVideoSettings.passengerPageEnabled) web.start()
        if (CarVideoSettings.dlnaEnabled) runCatching { dlna.start() }
        val addresses = if (CarVideoSettings.passengerPageEnabled) web.addresses() else emptyList()
        CarCastHub.passengerAddresses = addresses
        if (addresses.isNotEmpty()) {
            surface.castHint = "Send videos from a phone: ${addresses.first()}"
        }
        scope.launch {
            CarCastHub.pending.filterNotNull().collect { item ->
                player.play(
                    url = item.videoUrl,
                    headers = item.headers,
                    title = item.title,
                    subtitle = item.subtitle,
                    audioUrl = item.audioUrl,
                )
                CarCastHub.consume(item)
            }
        }
        scope.launch {
            var lastSeen = CarCastHub.commands.value?.first
            CarCastHub.commands.filterNotNull().collect { (id, command) ->
                if (id == lastSeen) return@collect
                lastSeen = id
                when (command) {
                    CarCastCommand.TOGGLE_PAUSE -> player.togglePlayPause()
                    CarCastCommand.STOP -> player.stop()
                    CarCastCommand.BACK -> player.seekBy(-15_000L)
                    CarCastCommand.FORWARD -> player.seekBy(30_000L)
                }
            }
        }
        scope.launch {
            player.state.collect { state ->
                CarCastHub.nowPlaying = if (state.isActive) {
                    listOfNotNull(state.title, state.subtitle).joinToString(" · ")
                } else {
                    null
                }
            }
        }
    }

    fun stop() {
        CarCastHub.carConnected = false
        CarCastHub.nowPlaying = null
        CarCastHub.passengerAddresses = emptyList()
        web.release()
        runCatching { dlna.stop() }
        scope.cancel()
    }
}
