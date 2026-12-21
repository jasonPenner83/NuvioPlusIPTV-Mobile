package com.nuvio.app.carscreen

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.util.Consumer
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import android.graphics.drawable.GradientDrawable
import com.nuvio.app.car.update.NuvioAutoUpdater
import com.nuvio.app.features.player.PlayerPictureInPictureManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The phone app running on the car screen as an Android Auto parked app (Nuvio Full Screen).
 * When the activity sits on a non-default display (the car), it hides the system bars and covers
 * the app while the truck moves. Speed comes from aa-proxy-rs on the Pi (GET 10.0.0.1/speed over
 * the Pi's Wi-Fi), the same rule as Aircraft Radar: no reading means parked. On the phone's own
 * screen nothing changes.
 */
internal object CarScreenMode {
    private const val PI = "10.0.0.1"
    private const val MOVING_KMH = 15.0
    private const val STOPPED_KMH = 8.0

    fun attach(activity: ComponentActivity) {
        if (activity.packageName.endsWith(".fullscreen")) NuvioAutoUpdater.isFullScreenBuild = true
        Session(activity).start()
    }

    private class Session(private val activity: ComponentActivity) {
        private val main = Handler(Looper.getMainLooper())
        private val speedExec = Executors.newSingleThreadExecutor()
        private var resumed = false
        private var speedBusy = false
        private var movingFixes = 0
        private var cover: TextView? = null
        private var ticks = 0
        private val keyboard = CarKeyboard(activity)
        private var tools: View? = null

        fun start() {
            activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onResume(owner: LifecycleOwner) {
                    resumed = true
                    applyBars()
                    main.removeCallbacks(tick)
                    main.post(tick)
                    main.removeCallbacks(keyTick)
                    main.post(keyTick)
                }

                override fun onPause(owner: LifecycleOwner) {
                    resumed = false
                    main.removeCallbacks(tick)
                    main.removeCallbacks(keyTick)
                }

                override fun onDestroy(owner: LifecycleOwner) {
                    main.removeCallbacks(tick)
                    main.removeCallbacks(keyTick)
                    speedExec.shutdownNow()
                }
            })
            activity.addOnConfigurationChangedListener(Consumer<Configuration> {
                // The activity isn't recreated when it moves between screens (density is in
                // configChanges), so re-check which screen it's on.
                applyBars()
                if (!onCar()) {
                    showCover(null)
                    keyboard.hide()
                }
                showTools(onCar())
            })
            activity.window.decorView.viewTreeObserver.addOnWindowFocusChangeListener(
                ViewTreeObserver.OnWindowFocusChangeListener { hasFocus -> if (hasFocus) applyBars() },
            )
        }

        @Suppress("DEPRECATION")
        private fun onCar(): Boolean {
            val display: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                activity.windowManager.defaultDisplay
            }
            return display != null && display.displayId != Display.DEFAULT_DISPLAY
        }

        private fun applyBars() {
            if (!onCar()) return
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }

        /** Opens the in-app keyboard when a text field wants input (car screen only). */
        private val keyTick = object : Runnable {
            override fun run() {
                if (!resumed) return
                val car = onCar()
                showTools(car)
                if (car && cover?.visibility != View.VISIBLE) keyboard.poll()
                main.postDelayed(this, 300L)
            }
        }

        /**
         * A "Map" button, bottom-left, only while a video is open on the car screen. It sends the
         * app to the back so Android Auto shows its own screen (the map) again.
         */
        private fun showTools(onCarScreen: Boolean) {
            val visible = onCarScreen && PlayerPictureInPictureManager.isPlayerActive &&
                !keyboard.isShowing && cover?.visibility != View.VISIBLE
            if (!visible) {
                tools?.visibility = View.GONE
                return
            }
            val view = tools ?: TextView(activity).apply {
                text = "Map"
                textSize = 18f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                isFocusable = false
                val d = activity.resources.displayMetrics.density
                setPadding((18 * d).toInt(), (8 * d).toInt(), (18 * d).toInt(), (8 * d).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 24 * d
                    setColor(0x99000000.toInt())
                }
                setOnClickListener { activity.moveTaskToBack(true) }
                activity.addContentView(
                    this,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.START,
                    ).apply { setMargins((10 * d).toInt(), 0, 0, (10 * d).toInt()) },
                )
                tools = this
            }
            view.visibility = View.VISIBLE
            view.bringToFront()
        }

        private val tick = object : Runnable {
            override fun run() {
                if (!resumed) return
                if (onCar()) {
                    // Screens of the app can show the bars again (leaving the player); hide them.
                    if (++ticks % 5 == 0) applyBars()
                    if (!speedBusy) {
                        speedBusy = true
                        val ctx = activity.applicationContext
                        runCatching {
                            speedExec.execute {
                                val kmh = readTruckSpeed(ctx)
                                main.post {
                                    speedBusy = false
                                    onSpeed(kmh)
                                }
                            }
                        }.onFailure { speedBusy = false }
                    }
                } else {
                    movingFixes = 0
                    showCover(null)
                }
                main.postDelayed(this, 1_000L)
            }
        }

        private fun onSpeed(kmh: Double) {
            when {
                kmh.isNaN() -> movingFixes = 0 // no speed reading = parked
                kmh > MOVING_KMH -> movingFixes++
                kmh < STOPPED_KMH -> movingFixes = 0
            }
            showCover(if (movingFixes >= 3 && onCar()) kmh else null)
        }

        private fun showCover(kmh: Double?) {
            if (kmh == null) {
                cover?.visibility = View.GONE
                return
            }
            val view = cover ?: TextView(activity).apply {
                setBackgroundColor(Color.BLACK)
                setTextColor(Color.WHITE)
                textSize = 22f
                gravity = Gravity.CENTER
                isClickable = true // swallow touches while driving
                isFocusable = true
                activity.addContentView(
                    this,
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
                )
                cover = this
            }
            keyboard.hide()
            view.text = String.format(
                Locale.US,
                "Nuvio is paused while the truck moves (%d km/h).\nSound keeps playing. The picture comes back when you stop.",
                Math.round(kmh),
            )
            view.visibility = View.VISIBLE
            view.bringToFront()
        }
    }

    /** km/h from aa-proxy-rs, or NaN when there's no reading. Blocking. */
    private fun readTruckSpeed(ctx: Context): Double {
        val net = piNetwork(ctx) ?: return Double.NaN
        var conn: HttpURLConnection? = null
        return try {
            conn = (net.openConnection(URL("http://$PI/speed")) as HttpURLConnection).apply {
                connectTimeout = 1_500
                readTimeout = 1_500
                useCaches = false
            }
            if (conn.responseCode != 200) return Double.NaN
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            // {"speed": <speed_e3>}: metres per second x 1000.
            val e3 = JSONObject(body).optDouble("speed", Double.NaN)
            if (e3.isNaN()) Double.NaN else e3 / 1000.0 * 3.6
        } catch (_: Exception) {
            Double.NaN
        } finally {
            conn?.disconnect()
        }
    }

    /** The Wi-Fi network with a 10.0.0.x address (the Pi's hotspot), else null. */
    @Suppress("DEPRECATION")
    private fun piNetwork(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.allNetworks.firstOrNull { n ->
            val caps = cm.getNetworkCapabilities(n)
            caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                cm.getLinkProperties(n)?.linkAddresses.orEmpty().any { la ->
                    la.address is Inet4Address && la.address.hostAddress?.startsWith("10.0.0.") == true
                }
        }
    }
}
