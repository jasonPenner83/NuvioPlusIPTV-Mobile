package com.nuvio.app.car.screens

import android.content.pm.PackageManager
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.content.ContextCompat
import com.nuvio.app.car.CarDrivingGuard
import com.nuvio.app.car.CarDrivingStatus
import com.nuvio.app.car.CarPlayer
import com.nuvio.app.car.CarVideoSettings
import com.nuvio.app.car.cast.CarCastHub
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.launch

/** Car settings, reachable from Home: profile, picture and sound, sound sync, driving status. */
class CarSettingsScreen(
    carContext: CarContext,
    private val player: CarPlayer,
) : NuvioCarScreen(carContext) {
    init {
        CarVideoSettings.load(carContext)
        refreshOnReturn()
        scope.launch { CarDrivingStatus.text.collect { invalidateSoon(minIntervalMs = 3_000L) } }
        scope.launch { ProfileRepository.state.collect { invalidateSoon() } }
    }

    override fun onGetTemplate(): Template {
        val profiles = ProfileRepository.state.value
        val active = profiles.activeProfile?.name?.takeIf { it.isNotBlank() } ?: "Default"
        val speedAllowed = ContextCompat.checkSelfPermission(carContext, CarDrivingGuard.SPEED_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        val list = ItemList.Builder()
            // Row titles stay fixed so updates count as refreshes.
            .addItem(
                Row.Builder()
                    .setTitle("Profile")
                    .addText(if (profiles.profiles.size > 1) "$active  •  tap to switch" else active)
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarProfilesScreen(carContext)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Picture and quality")
                    .addText("${CarVideoSettings.sizeMode.label}  •  up to ${CarVideoSettings.maxQuality.label}")
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarVideoSettingsScreen(carContext, player)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Sound sync")
                    .addText(CarVideoSettings.describeSync(CarVideoSettings.audioDelayMs))
                    .setBrowsable(true)
                    .setOnClickListener { screenManager.push(CarSoundSyncScreen(carContext)) }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Passenger page")
                    .addText(
                        when {
                            !CarVideoSettings.passengerPageEnabled -> "Off. Turn it on in Settings > Android Auto on the phone"
                            CarCastHub.passengerAddresses.isEmpty() -> "No Wi-Fi address yet"
                            else -> "Open on a phone on the same Wi-Fi: " + CarCastHub.passengerAddresses.joinToString("  or  ")
                        }.carLine(120),
                    )
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Play next episode")
                    .addText(if (CarVideoSettings.autoPlayNext) "On: series keep going. Tap to turn off" else "Off. Tap to turn on")
                    .setOnClickListener {
                        CarVideoSettings.setAutoPlayNext(carContext, !CarVideoSettings.autoPlayNext)
                        invalidate()
                    }
                    .build(),
            )
            .addItem(
                Row.Builder()
                    .setTitle("Video while driving")
                    .addText(CarDrivingStatus.text.value.ifBlank { "Video shows only when the car is stopped" }.carLine(120))
                    .addText(if (speedAllowed) "Speed permission: allowed" else "Speed permission: missing. Tap to ask again")
                    .setOnClickListener {
                        if (!speedAllowed) {
                            runCatching {
                                carContext.requestPermissions(listOf(CarDrivingGuard.SPEED_PERMISSION)) { _, _ -> invalidate() }
                            }
                            CarToast.makeText(carContext, "Check your phone to allow it", CarToast.LENGTH_LONG).show()
                        }
                    }
                    .build(),
            )
        return ListTemplate.Builder()
            .setTitle("Settings")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}

/** Switch profiles on the car. PIN-protected profiles are switched on the phone. */
class CarProfilesScreen(carContext: CarContext) : NuvioCarScreen(carContext) {
    init {
        scope.launch { ProfileRepository.state.collect { invalidateSoon() } }
    }

    override fun onGetTemplate(): Template {
        val state = ProfileRepository.state.value
        val list = ItemList.Builder().setNoItemsMessage("No profiles yet. Sign in on the phone.")
        state.profiles.sortedBy { it.profileIndex }.take(listLimit()).forEach { profile ->
            val current = state.activeProfile?.profileIndex == profile.profileIndex
            list.addItem(
                Row.Builder()
                    .setTitle(profile.name.ifBlank { "Profile ${profile.profileIndex}" })
                    .addText(
                        when {
                            current -> "✓ Current"
                            profile.pinEnabled -> "PIN protected: switch on the phone"
                            else -> "Tap to switch"
                        },
                    )
                    .setOnClickListener {
                        when {
                            current -> screenManager.pop()
                            profile.pinEnabled -> CarToast.makeText(
                                carContext,
                                "This profile has a PIN. Switch to it in Nuvio on the phone.",
                                CarToast.LENGTH_LONG,
                            ).show()
                            else -> {
                                ProfileRepository.selectProfile(profile.profileIndex)
                                CarToast.makeText(carContext, "Switched to ${profile.name}", CarToast.LENGTH_SHORT).show()
                                screenManager.pop()
                            }
                        }
                    }
                    .build(),
            )
        }
        return ListTemplate.Builder()
            .setTitle("Profiles")
            .setHeaderAction(Action.BACK)
            .setSingleList(list.build())
            .build()
    }
}
