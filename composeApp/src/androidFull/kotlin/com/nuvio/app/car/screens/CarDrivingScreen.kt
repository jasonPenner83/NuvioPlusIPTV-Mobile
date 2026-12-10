package com.nuvio.app.car.screens

import androidx.car.app.CarContext
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import com.nuvio.app.car.CarCoverReason
import com.nuvio.app.car.CarPlayer
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Full-screen cover shown over the video while the car is moving. Sound keeps playing. */
internal class CarDrivingScreen(
    carContext: CarContext,
    private val player: CarPlayer,
    private val reason: StateFlow<CarCoverReason>,
    private val onAllowSpeed: () -> Unit,
) : NuvioCarScreen(carContext) {
    private var lastPlaying: Boolean? = null

    init {
        scope.launch {
            player.state.collect { state ->
                if (state.isPlaying != lastPlaying || state.title != null) {
                    lastPlaying = state.isPlaying
                    invalidateSoon(minIntervalMs = 1_000L)
                }
            }
        }
        scope.launch { reason.collect { invalidateSoon(minIntervalMs = 1_000L) } }
    }

    override fun onGetTemplate(): Template {
        val state = player.state.value
        val playing = state.isPlaying
        val currentReason = reason.value
        val message = when (currentReason) {
            CarCoverReason.MOVING ->
                "Video pauses while driving. The sound keeps playing, and the picture comes back when you stop."
            CarCoverReason.NO_PERMISSION ->
                "Video is covered because Nuvio can't read the car's speed yet. Tap Allow speed, then accept the prompt on your phone. The sound keeps playing."
            CarCoverReason.NO_SPEED ->
                "Video is covered because the car isn't reporting its speed, so Nuvio can't tell you're stopped. The sound keeps playing."
        }
        val builder = MessageTemplate.Builder(message).setTitle(state.title ?: "Nuvio Auto")
        if (currentReason == CarCoverReason.NO_PERMISSION) {
            builder.addAction(
                Action.Builder()
                    .setTitle("Allow speed")
                    .setOnClickListener { onAllowSpeed() }
                    .build(),
            )
        }
        builder.addAction(
            Action.Builder()
                .setTitle(if (playing) "Pause" else "Play")
                .setOnClickListener { player.togglePlayPause() }
                .build(),
        )
        if (currentReason != CarCoverReason.NO_PERMISSION) {
            builder.addAction(
                Action.Builder()
                    .setTitle("Stop")
                    .setOnClickListener { player.stop() }
                    .build(),
            )
        }
        return builder.build()
    }
}
