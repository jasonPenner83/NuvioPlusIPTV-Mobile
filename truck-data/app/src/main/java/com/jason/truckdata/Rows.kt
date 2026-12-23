package com.jason.truckdata

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.pow

/** One line on the dashboard: a title and up to two short text lines. */
data class InfoRow(val title: String, val lines: List<String>)

/** Turns the latest data into rows. Shows every field it gets, known or not. */
object Rows {

    fun build(s: VehicleData.Snapshot): List<InfoRow> {
        val rows = mutableListOf<InfoRow>()
        rows += statusRow(s)
        rows += EngineRows.build(s)

        val hook = s.hook
        val sensors = hook?.optJSONObject("sensors")
        val nowMs = hook?.optLong("now_ms") ?: 0L
        if (sensors != null) {
            sensors.keys().asSequence().sortedBy { order(it) }.forEach { name ->
                val obj = sensors.optJSONObject(name) ?: return@forEach
                rows += InfoRow(
                    title = pretty(name) + age(nowMs, obj.optLong("ts_ms")),
                    lines = listOf(fields(name, obj).ifEmpty { "(no values)" }),
                )
            }
        } else {
            // No hook on the Pi: show aa-proxy-rs' built-in topics.
            for ((topic, payload) in s.builtin.toSortedMap()) {
                val at = s.builtinAt[topic] ?: 0L
                val ageS = (SystemClock.elapsedRealtime() - at) / 1000
                rows += InfoRow(
                    title = pretty(topic) + if (ageS > 3) " · ${ageS}s ago" else "",
                    lines = listOf(builtinText(topic, payload)),
                )
            }
        }

        if (s.offered.isNotEmpty()) {
            rows += InfoRow("Car offers (${s.offered.size})", listOf(s.offered.joinToString(", ") { pretty(it.lowercase()) }))
        }
        val requested = hook?.optJSONObject("requested")
        if (requested != null && requested.length() > 0) {
            val names = requested.keys().asSequence().sorted().map { pretty(it.lowercase()) }.toList()
            rows += InfoRow("Phone asked for (${names.size})", listOf(names.joinToString(", ")))
        }
        val errors = hook?.optJSONObject("errors")
        if (errors != null && errors.length() > 0) {
            rows += InfoRow("Car said no to", listOf(errors.keys().asSequence().joinToString(", ") { pretty(it.lowercase()) }))
        }
        if (s.carInfo.isNotEmpty()) {
            rows += InfoRow("Head unit", listOf(s.carInfo.entries.joinToString(" · ") { "${it.key}: ${it.value}" }))
        }
        return rows
    }

    private fun statusRow(s: VehicleData.Snapshot): InfoRow {
        val hook = s.hook
        val line2 = when {
            s.link != VehicleData.Link.LIVE -> "Needs the phone on the aa-proxy Wi-Fi, and Truck Data excluded from Tailscale"
            hook != null -> "${hook.optString("hook")} · ${hook.optLong("batches")} sensor updates"
            SystemClock.elapsedRealtime() - s.connectedAt < 5000 -> "Waiting for car data…"
            else -> "vehicle-data hook not on the Pi: built-in speed/GPS/odometer only"
        }
        return InfoRow(s.linkDetail.ifEmpty { "Starting" }, listOf(line2))
    }

    private val ORDER = listOf(
        "speed", "gear", "rpm", "fuel", "odometer", "parking_brake", "driving_status", "night_mode",
        "location", "compass", "gps_satellite", "environment", "hvac", "light", "door", "passenger",
        "tire_pressure", "accelerometer", "gyroscope", "dead_reckoning", "diagnostics", "toll_card",
    )

    private fun order(name: String) = ORDER.indexOf(name).let { if (it < 0) 1000 else it }

    fun pretty(name: String) = name.split('_').joinToString(" ").replaceFirstChar { it.uppercase() }

    private fun age(nowMs: Long, tsMs: Long): String {
        if (nowMs <= 0 || tsMs <= 0) return ""
        val s = (nowMs - tsMs) / 1000
        return if (s > 3) " · ${s}s ago" else ""
    }

    private fun num(v: Double, decimals: Int) = String.format(Locale.US, "%.${decimals}f", v)

    /** Formats one sensor's fields, e.g. speed_e3=13400 -> "48.2 km/h". Unknown fields shown raw. */
    private fun fields(sensor: String, obj: JSONObject): String {
        val parts = mutableListOf<String>()
        for (key in obj.keys()) {
            if (key == "ts_ms" || key == "count" || key == "gear_raw") continue
            val v = obj.opt(key)
            parts += field(sensor, key, v) ?: continue
        }
        return parts.joinToString(" · ")
    }

    private fun scaled(key: String, v: Any?): Pair<String, Double>? {
        val m = Regex("^(.*)_e(\\d)$").find(key) ?: return null
        val n = (v as? Number)?.toDouble() ?: return null
        return m.groupValues[1] to n / 10.0.pow(m.groupValues[2].toInt())
    }

    private fun field(sensor: String, key: String, v: Any?): String? {
        val sc = scaled(key, v)
        when (key) {
            "speed_e3" -> return "${num((sc?.second ?: return "$key $v") * 3.6, 1)} km/h"
            "rpm_e3" -> return "${num((sc?.second ?: return "$key $v"), 0)} rpm"
            "kms_e1" -> return "${num((sc?.second ?: return "$key $v"), 1)} km"
            "trip_kms_e1" -> return "trip ${num((sc?.second ?: return "$key $v"), 1)} km"
            "latitude_e7", "longitude_e7" -> return num((sc?.second ?: return "$key $v"), 6)
            "altitude_e2" -> return "alt ${num((sc?.second ?: return "$key $v"), 0)} m"
            "accuracy_e3" -> return "±${num((sc?.second ?: return "$key $v"), 0)} m"
            "bearing_e6" -> return "${num((sc?.second ?: return "$key $v"), 0)}°"
            "temperature_e3", "current_temperature_e3" -> return "${num((sc?.second ?: return "$key $v"), 1)} °C"
            "target_temperature_e3" -> return "set ${num((sc?.second ?: return "$key $v"), 1)} °C"
            "pressure_e3" -> return "${num((sc?.second ?: return "$key $v"), 1)} kPa"
            "fuel_level" -> return "fuel $v%"
            "range" -> return "range $v km"
            "steering_angle_e1" -> return "steer ${num((sc?.second ?: return "$key $v"), 1)}°"
            "gear" -> return v.toString()
            "status" -> if (sensor == "driving_status") return drivingStatus((v as? Number)?.toInt() ?: 0)
            "night_mode" -> return if (v == true) "Night" else "Day"
            "parking_brake" -> return if (v == true) "On" else "Off"
            "timestamp" -> return null
        }
        if (v is JSONArray) {
            val label = sc?.first ?: key
            val m = Regex("_e(\\d)$").find(key)
            val div = m?.groupValues?.get(1)?.toInt()?.let { 10.0.pow(it) }
            val items = (0 until v.length()).map { i ->
                val x = v.opt(i)
                if (div != null && x is Number) num(x.toDouble() / div, 1) else x.toString()
            }
            return "${label.replace('_', ' ')} [${items.joinToString(", ")}]"
        }
        if (sc != null) return "${sc.first.replace('_', ' ')} ${num(sc.second, 2)}"
        if (v is Boolean) return if (v) key.replace('_', ' ') else "not ${key.replace('_', ' ')}"
        return "${key.replace('_', ' ')} $v"
    }

    private fun drivingStatus(bits: Int): String {
        if (bits == 0) return "Unrestricted (parked)"
        val names = listOf("no video", "no keyboard", "no voice", "no config", "limited messages")
        return names.filterIndexed { i, _ -> bits and (1 shl i) != 0 }.joinToString(", ").ifEmpty { "status $bits" }
    }

    private fun builtinText(topic: String, payload: String): String {
        val obj = runCatching { JSONObject(payload) }.getOrNull()
        return when {
            topic == "speed" -> payload.toDoubleOrNull()?.let { "${num(it / 1000.0 * 3.6, 1)} km/h" } ?: payload
            obj != null -> obj.keys().asSequence().joinToString(" · ") { k ->
                val v = obj.opt(k)
                if (v is Double) "$k ${num(v, 5)}" else "$k $v"
            }
            else -> payload
        }.take(200)
    }
}
