package com.nuvio.app.car.cast

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.nuvio.app.NuvioAppBootstrap
import kotlinx.coroutines.launch

/**
 * Share-sheet target labelled "Play on car". Share a YouTube video or a video link from any
 * app (YouTube, a browser, Nuvio's copied stream link…) and it plays on the Android Auto
 * screen. Has no UI of its own: it shows a toast and closes.
 */
class SendToCarActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NuvioAppBootstrap.ensureInitialized(applicationContext)
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
                ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        }
        if (text.isNullOrBlank()) {
            toast("Nothing to play.")
            finish()
            return
        }
        toast("Sending to the car…")
        val app = applicationContext
        CarCastHub.scope.launch {
            val message = when (val result = CarCastHub.submit(text, sender = null)) {
                is CarCastHub.Result.Queued ->
                    if (result.carConnected) "Playing on the car screen."
                    else "Queued. It plays when Nuvio opens on Android Auto."
                is CarCastHub.Result.Rejected -> result.reason
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
}
