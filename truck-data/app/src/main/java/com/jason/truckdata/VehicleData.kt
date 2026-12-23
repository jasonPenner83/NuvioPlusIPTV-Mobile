package com.jason.truckdata

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.util.concurrent.TimeUnit

/**
 * Talks to aa-proxy-rs on the Pi (ws://10.0.0.1/ws) and keeps the latest vehicle data.
 *
 * Sources, all on the same websocket:
 *  - topic "vehicle": every car sensor, from the vehicle-data.wasm hook on the Pi
 *  - topics "speed", "location", "odometer", "tpms": aa-proxy-rs built-ins (work without the hook)
 *  - topic "obd": engine values and fault codes from truck-obd (USB OBD adapter on the Pi)
 *  - GET /service-discovery-response: which sensors the car says it has, plus make/model
 *
 * Sockets are opened on the Pi's Wi-Fi Network object, because the phone's default route is
 * cellular (and Tailscale) while Android Auto is running. Only runs while a screen is visible.
 */
object VehicleData {
    const val PI = "10.0.0.1"
    private val BUILTIN_TOPICS = listOf("speed", "location", "odometer", "tpms")

    enum class Link { STOPPED, NO_WIFI, CONNECTING, LIVE, FAILED }

    class Snapshot(
        val link: Link,
        val linkDetail: String,
        val hook: JSONObject?,            // last "vehicle" state, null if the hook never answered
        val builtin: Map<String, String>, // topic -> last payload
        val builtinAt: Map<String, Long>, // topic -> elapsedRealtime of last payload
        val offered: List<String>,        // sensor types the car advertises
        val carInfo: Map<String, String>, // make/model/... from the service discovery response
        val connectedAt: Long,
        val obd: JSONObject?,             // last "obd" payload from truck-obd
        val obdAt: Long,                  // elapsedRealtime of it
    )

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    private var users = 0
    private lateinit var app: Context

    @Volatile private var link = Link.STOPPED
    @Volatile private var linkDetail = ""
    @Volatile private var hook: JSONObject? = null
    private val builtin = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val builtinAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var offered: List<String> = emptyList()
    @Volatile private var carInfo: Map<String, String> = emptyMap()
    @Volatile private var connectedAt = 0L
    @Volatile private var obd: JSONObject? = null
    @Volatile private var obdAt = 0L

    private var socket: WebSocket? = null
    private var client: OkHttpClient? = null
    private var retryMs = 2000L
    private var generation = 0

    fun snapshot() = Snapshot(link, linkDetail, hook, HashMap(builtin), HashMap(builtinAt), offered, carInfo, connectedAt, obd, obdAt)

    /** Call from onStart of a visible screen. */
    fun acquire(context: Context, listener: () -> Unit) {
        app = context.applicationContext
        listeners += listener
        users++
        if (users == 1) connect()
    }

    /** Call from onStop. Disconnects when nothing is showing, to save battery. */
    fun release(listener: () -> Unit) {
        listeners -= listener
        users = (users - 1).coerceAtLeast(0)
        if (users == 0) disconnect()
    }

    private fun notifyListeners() = main.post { listeners.toList().forEach { it() } }

    private fun setLink(l: Link, detail: String) {
        link = l
        linkDetail = detail
        notifyListeners()
    }

    /** The Wi-Fi network that has a 10.0.0.x address (the Pi's hotspot), else any Wi-Fi. */
    private fun piNetwork(): Network? {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        val wifi = cm.allNetworks.filter {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        return wifi.firstOrNull { n ->
            cm.getLinkProperties(n)?.linkAddresses?.any {
                val a = it.address
                a is Inet4Address && a.hostAddress?.startsWith("10.0.0.") == true
            } == true
        } ?: wifi.firstOrNull()
    }

    private fun connect() {
        val gen = ++generation
        val net = piNetwork()
        if (net == null) {
            setLink(Link.NO_WIFI, "Phone isn't on the Pi's Wi-Fi")
            scheduleRetry(gen)
            return
        }
        setLink(Link.CONNECTING, "Connecting to $PI")
        val c = OkHttpClient.Builder()
            .socketFactory(net.socketFactory)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
        client = c
        fetchServiceDiscovery(c)
        socket = c.newWebSocket(Request.Builder().url("ws://$PI/ws").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != generation) return
                retryMs = 2000L
                connectedAt = SystemClock.elapsedRealtime()
                webSocket.send("""{"type":"subscribe","topic":"vehicle"}""")
                webSocket.send("""{"type":"subscribe","topic":"obd"}""")
                BUILTIN_TOPICS.forEach { webSocket.send("""{"type":"subscribe","topic":"$it"}""") }
                webSocket.send("""{"type":"script_event","topic":"vehicle_snapshot","payload":""}""")
                setLink(Link.LIVE, "Pi live")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (gen != generation) return
                onWsMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (gen != generation) return
                setLink(Link.FAILED, "Pi not reachable (${t.javaClass.simpleName})")
                scheduleRetry(gen)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (gen != generation) return
                setLink(Link.FAILED, "Pi closed the link")
                scheduleRetry(gen)
            }
        })
    }

    private fun scheduleRetry(gen: Int) {
        main.postDelayed({
            if (gen == generation && users > 0) {
                socket?.cancel()
                connect()
            }
        }, retryMs)
        retryMs = (retryMs * 2).coerceAtMost(30_000L)
    }

    private fun disconnect() {
        generation++
        socket?.close(1000, "screen closed")
        socket = null
        client = null
        link = Link.STOPPED
        linkDetail = ""
    }

    private fun onWsMessage(text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (msg.optString("type") != "event") return
        val topic = msg.optString("topic")
        val payload = msg.optString("payload")
        when (topic) {
            "vehicle", "vehicle_snapshot" -> {
                runCatching { JSONObject(payload) }.getOrNull()?.let {
                    if (it.has("sensors")) hook = it
                }
            }
            "obd" -> {
                runCatching { JSONObject(payload) }.getOrNull()?.let {
                    obd = it
                    obdAt = SystemClock.elapsedRealtime()
                }
            }
            "system" -> return
            else -> {
                builtin[topic] = payload
                builtinAt[topic] = SystemClock.elapsedRealtime()
            }
        }
        notifyListeners()
    }

    private fun fetchServiceDiscovery(c: OkHttpClient) {
        Thread {
            runCatching {
                c.newCall(Request.Builder().url("http://$PI/service-discovery-response").build()).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val root = JSONObject(r.body?.string() ?: return@use)
                    val types = sortedSetOf<String>()
                    val info = linkedMapOf<String, String>()
                    walk(root, types, info)
                    offered = types.map { it.removePrefix("SENSOR_") }
                    carInfo = info
                    notifyListeners()
                }
            }
        }.start()
    }

    private val INFO_KEYS = setOf(
        "make", "model", "year", "headUnitMake", "headUnitModel",
        "headUnitSoftwareBuild", "headUnitSoftwareVersion", "driverPosition",
    )

    private fun walk(node: Any?, types: MutableSet<String>, info: MutableMap<String, String>) {
        when (node) {
            is JSONObject -> node.keys().forEach { k ->
                val v = node.opt(k)
                when {
                    k == "sensorType" && v is String -> types += v
                    k in INFO_KEYS && (v is String || v is Number) -> info.putIfAbsent(k, v.toString())
                    else -> walk(v, types, info)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i), types, info)
        }
    }
}
