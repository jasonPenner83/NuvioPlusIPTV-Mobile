package com.jason.truckdata

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Rows for the engine data and fault codes that truck-obd sends (topic "obd"). */
object EngineRows {

    private val LABELS = mapOf(
        "rpm" to "RPM", "speed" to "Speed", "coolant_temp" to "Coolant", "oil_temp" to "Oil",
        "module_voltage" to "Battery", "fuel_level" to "Fuel", "engine_load" to "Load",
        "throttle" to "Throttle", "intake_air_temp" to "Intake air", "ambient_temp" to "Outside",
        "maf" to "Air flow", "fuel_rate" to "Fuel use", "intake_pressure" to "Manifold",
        "barometric_pressure" to "Baro", "timing_advance" to "Timing",
        "short_fuel_trim_b1" to "STFT B1", "long_fuel_trim_b1" to "LTFT B1",
        "short_fuel_trim_b2" to "STFT B2", "long_fuel_trim_b2" to "LTFT B2",
        "run_time" to "Run time", "distance_since_clear" to "Since codes cleared",
        "distance_with_mil" to "Driven with light on", "warmups_since_clear" to "Warm-ups since cleared",
        "commanded_lambda" to "Commanded λ", "absolute_load" to "Abs load",
    )

    private val ORDER = listOf(
        "rpm", "speed", "coolant_temp", "oil_temp", "module_voltage", "fuel_level", "engine_load",
        "throttle", "intake_air_temp", "ambient_temp", "fuel_rate", "maf", "intake_pressure",
        "timing_advance", "short_fuel_trim_b1", "long_fuel_trim_b1", "short_fuel_trim_b2", "long_fuel_trim_b2",
    )

    fun build(s: VehicleData.Snapshot): List<InfoRow> {
        val obd = s.obd ?: return emptyList()
        val ageS = (SystemClock.elapsedRealtime() - s.obdAt) / 1000
        val stale = if (ageS > 15) " · ${ageS}s ago" else ""
        val rows = mutableListOf<InfoRow>()

        if (obd.optString("state") != "live") {
            val v = obd.optDouble("adapter_voltage")
            rows += InfoRow(
                "Engine: truck not answering$stale",
                listOf("OBD adapter is plugged in, ignition looks off" + if (!v.isNaN()) " · battery ${fmt(v, 1)} V" else ""),
            )
            return rows
        }

        val values = obd.optJSONObject("values") ?: JSONObject()
        val names = values.keys().asSequence().toList()
            .sortedWith(compareBy<String>({ ORDER.indexOf(it).let { i -> if (i < 0) 1000 else i } }, { it }))
        val items = names.mapNotNull { n -> values.optJSONArray(n)?.let { label(n) + " " + value(n, it) } }

        // Headline: the six most useful values.
        if (items.isNotEmpty()) {
            rows += InfoRow("Engine$stale", listOf(items.take(3).joinToString(" · "), items.drop(3).take(3).joinToString(" · ")).filter { it.isNotEmpty() })
        }

        rows += faultRow(obd.optJSONObject("dtc"))
        obd.optJSONObject("dtc")?.let { dtc ->
            val all = codes(dtc, "stored") + codes(dtc, "pending") + codes(dtc, "permanent")
            all.distinct().forEach { c -> rows += InfoRow(c, listOf(Dtc.describe(c))) }
        }

        // Everything else, 3 per line, 6 per row.
        items.drop(6).chunked(6).forEach { chunk ->
            rows += InfoRow(chunk.take(3).joinToString(" · "), listOfNotNull(chunk.drop(3).joinToString(" · ").ifEmpty { null }))
        }
        val raw = obd.optJSONObject("raw")
        if (raw != null && raw.length() > 0) {
            rows += InfoRow("Other engine PIDs (raw)", listOf(raw.keys().asSequence().joinToString(" · ") { "${it}: ${raw.optString(it)}" }))
        }
        rows += InfoRow(
            "OBD adapter",
            listOf(listOf(obd.optString("adapter"), obd.optString("protocol"), "${obd.optLong("cycle_ms")} ms per read").filter { it.isNotBlank() }.joinToString(" · ")),
        )
        return rows
    }

    private fun codes(dtc: JSONObject, key: String): List<String> {
        val a = dtc.optJSONArray(key) ?: return emptyList()
        return (0 until a.length()).map { a.optString(it) }
    }

    private fun faultRow(dtc: JSONObject?): InfoRow {
        if (dtc == null) return InfoRow("Check engine", listOf("Not read yet"))
        val mil = if (dtc.isNull("mil")) null else dtc.optBoolean("mil")
        val stored = codes(dtc, "stored")
        val pending = codes(dtc, "pending")
        val permanent = codes(dtc, "permanent")
        val title = when {
            mil == true -> "Check engine light ON"
            stored.isEmpty() && pending.isEmpty() && permanent.isEmpty() -> "No fault codes"
            else -> "Check engine light off"
        }
        val parts = mutableListOf<String>()
        if (stored.isNotEmpty()) parts += "Stored: ${stored.joinToString(", ")}"
        if (pending.isNotEmpty()) parts += "Pending: ${pending.joinToString(", ")}"
        if (permanent.isNotEmpty()) parts += "Permanent: ${permanent.joinToString(", ")}"
        if (parts.isEmpty()) parts += "Engine computer reports nothing wrong"
        return InfoRow(title, listOf(parts.joinToString(" · ")))
    }

    private fun label(name: String) = LABELS[name] ?: Rows.pretty(name)

    private fun fmt(v: Double, d: Int) = String.format(Locale.US, "%.${d}f", v)

    private fun value(name: String, arr: JSONArray): String {
        val v = arr.optDouble(0)
        val unit = arr.optString(1)
        return when {
            name == "run_time" -> "${(v / 60).toInt()} min"
            unit == "rpm" || unit == "km" || unit == "min" || unit == "kPa" -> "${fmt(v, 0)} $unit"
            unit == "%" || unit == "°C" || unit == "°" || unit == "km/h" -> "${fmt(v, 0)}${if (unit == "%" || unit == "°") "" else " "}$unit"
            unit.isEmpty() -> fmt(v, 0)
            else -> "${fmt(v, if (v >= 100) 0 else 1)} $unit"
        }
    }
}

/** Plain-language meaning of a fault code: the common ones by name, the rest by group. */
object Dtc {
    private val KNOWN = mapOf(
        "P0011" to "Intake cam timing over-advanced, bank 1",
        "P0012" to "Intake cam timing over-retarded, bank 1",
        "P0016" to "Crank/cam position mismatch, bank 1",
        "P0017" to "Crank/cam position mismatch, bank 1 sensor B",
        "P0018" to "Crank/cam position mismatch, bank 2",
        "P0101" to "Mass air flow sensor out of range",
        "P0102" to "Mass air flow sensor reading low",
        "P0103" to "Mass air flow sensor reading high",
        "P0106" to "Manifold pressure sensor out of range",
        "P0113" to "Intake air temp sensor reading high",
        "P0117" to "Coolant temp sensor reading low",
        "P0118" to "Coolant temp sensor reading high",
        "P0121" to "Throttle position sensor out of range",
        "P0125" to "Engine slow to warm up for fuel control",
        "P0128" to "Engine running cold (thermostat?)",
        "P0130" to "O2 sensor circuit, bank 1 sensor 1",
        "P0133" to "O2 sensor slow to respond, bank 1 sensor 1",
        "P0135" to "O2 sensor heater, bank 1 sensor 1",
        "P0141" to "O2 sensor heater, bank 1 sensor 2",
        "P0153" to "O2 sensor slow to respond, bank 2 sensor 1",
        "P0155" to "O2 sensor heater, bank 2 sensor 1",
        "P0161" to "O2 sensor heater, bank 2 sensor 2",
        "P0171" to "Running lean, bank 1",
        "P0172" to "Running rich, bank 1",
        "P0174" to "Running lean, bank 2",
        "P0175" to "Running rich, bank 2",
        "P0191" to "Fuel rail pressure sensor out of range",
        "P0193" to "Fuel rail pressure sensor reading high",
        "P0234" to "Turbo overboost",
        "P0299" to "Turbo underboost",
        "P0300" to "Random or multiple cylinder misfire",
        "P0301" to "Cylinder 1 misfire", "P0302" to "Cylinder 2 misfire",
        "P0303" to "Cylinder 3 misfire", "P0304" to "Cylinder 4 misfire",
        "P0305" to "Cylinder 5 misfire", "P0306" to "Cylinder 6 misfire",
        "P0307" to "Cylinder 7 misfire", "P0308" to "Cylinder 8 misfire",
        "P0316" to "Misfire in the first 1000 revs after start",
        "P0320" to "Crankshaft position signal problem",
        "P0325" to "Knock sensor 1 circuit",
        "P0335" to "Crankshaft position sensor circuit",
        "P0340" to "Camshaft position sensor circuit",
        "P0401" to "EGR flow too low",
        "P0411" to "Secondary air injection flow problem",
        "P0420" to "Catalytic converter below efficiency, bank 1",
        "P0430" to "Catalytic converter below efficiency, bank 2",
        "P0440" to "Evap (fuel vapour) system problem",
        "P0441" to "Evap purge flow incorrect",
        "P0442" to "Small evap leak (check the gas cap)",
        "P0443" to "Evap purge valve circuit",
        "P0446" to "Evap vent control circuit",
        "P0451" to "Evap pressure sensor out of range",
        "P0455" to "Large evap leak (gas cap loose or missing?)",
        "P0456" to "Very small evap leak (check the gas cap)",
        "P0457" to "Evap leak: fuel cap loose or off",
        "P0461" to "Fuel level sensor out of range",
        "P0480" to "Cooling fan relay circuit",
        "P0500" to "Vehicle speed sensor",
        "P0505" to "Idle control system",
        "P0506" to "Idle speed lower than expected",
        "P0507" to "Idle speed higher than expected",
        "P0562" to "System voltage low",
        "P0563" to "System voltage high",
        "P0600" to "Engine computer communication link",
        "P0603" to "Engine computer memory error",
        "P0606" to "Engine computer processor fault",
        "P0700" to "Transmission computer has a fault code",
        "P0705" to "Transmission range (PRNDL) sensor",
        "P0715" to "Transmission input speed sensor",
        "P0720" to "Transmission output speed sensor",
        "P0740" to "Torque converter clutch circuit",
        "P0741" to "Torque converter clutch stuck off",
        "P0750" to "Shift solenoid A",
        "P1000" to "Ford: emissions self-tests not finished yet (normal after a reset)",
        "P1450" to "Ford: can't bleed fuel tank vacuum",
        "U0073" to "Communication bus off",
        "U0100" to "Lost communication with the engine computer",
        "U0101" to "Lost communication with the transmission computer",
        "U0121" to "Lost communication with the ABS module",
        "U0140" to "Lost communication with the body module",
        "U0155" to "Lost communication with the instrument cluster",
    )

    fun describe(code: String): String {
        KNOWN[code]?.let { return it }
        if (code.length != 5) return "Unknown code"
        val maker = if (code[1] == '1' || code[1] == '3') " (Ford-specific)" else ""
        val group = when (code[0]) {
            'P' -> when (code[2]) {
                '0', '1', '2' -> "Fuel and air metering"
                '3' -> "Ignition or misfire"
                '4' -> "Emissions controls"
                '5' -> "Speed, idle or cruise control"
                '6' -> "Engine computer or its outputs"
                '7', '8', '9' -> "Transmission"
                else -> "Powertrain"
            }
            'U' -> if (code[2] == '0' && code[3] == '1') "Lost communication with a module" else "Network communication"
            'B' -> "Body (airbags, doors, lights, comfort)"
            'C' -> "Chassis (brakes, steering, suspension)"
            else -> "Unknown"
        }
        return group + maker
    }
}
