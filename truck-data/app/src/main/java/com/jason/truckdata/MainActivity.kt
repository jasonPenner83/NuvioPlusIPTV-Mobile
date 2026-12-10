package com.jason.truckdata

import android.app.Activity
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView

/** Phone view of the same data: handy for checking the link without the car screen. */
class MainActivity : Activity() {
    private lateinit var text: TextView
    private val onData: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        text = TextView(this).apply {
            setPadding(40, 60, 40, 60)
            textSize = 15f
            setTextIsSelectable(true)
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }

    override fun onStart() {
        super.onStart()
        VehicleData.acquire(this, onData)
        render()
    }

    override fun onStop() {
        VehicleData.release(onData)
        super.onStop()
    }

    private fun render() {
        val rows = Rows.build(VehicleData.snapshot())
        text.text = buildString {
            append("Truck Data ").append(BuildConfigVersion.NAME).append("\n\n")
            for (r in rows) {
                append(r.title).append('\n')
                r.lines.forEach { append("   ").append(it).append('\n') }
                append('\n')
            }
            append("Open it in Android Auto for the car screen. Data comes from aa-proxy-rs on the Pi (ws://10.0.0.1/ws).")
        }
    }
}

private object BuildConfigVersion {
    const val NAME = "0.1.0"
}
