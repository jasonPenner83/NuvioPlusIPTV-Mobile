package com.nuvio.app.carscreen

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * An on-screen keyboard drawn inside the app, for parked apps on the Android Auto screen, where
 * Android puts its own keyboard on the phone instead. Keys are sent as hardware key events to
 * whatever has focus, so it works with Compose text fields and EditTexts alike. Self-contained:
 * it only needs an Activity, so other parked apps can copy this file as is.
 *
 * [poll] (call it a few times a second while on the car screen) opens the keyboard by itself when
 * a text field starts taking input; the ⌨ button opens or closes it by hand.
 */
class CarKeyboard(private val activity: Activity) {
    private val imm = activity.getSystemService(InputMethodManager::class.java)
    private val keyMap = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
    private var root: LinearLayout? = null
    private var shift = false
    private var symbols = false
    private var wasAcceptingText = false

    val isShowing: Boolean get() = root?.visibility == View.VISIBLE

    fun toggle() = if (isShowing) hide() else show()

    fun show() {
        val view = root ?: build().also { root = it }
        render()
        view.visibility = View.VISIBLE
        view.bringToFront()
        // Android's own keyboard would open on the phone's screen; keep it closed.
        runCatching { imm?.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0) }
    }

    fun hide() {
        root?.visibility = View.GONE
    }

    /** Opens the keyboard when a text field starts taking input. */
    fun poll() {
        val accepting = runCatching { imm?.isAcceptingText == true }.getOrDefault(false)
        if (accepting && !wasAcceptingText) show()
        if (!accepting && wasAcceptingText) hide()
        if (accepting && isShowing) {
            runCatching { imm?.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0) }
        }
        wasAcceptingText = accepting
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics).toInt()

    private fun build(): LinearLayout {
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF20E1116.toInt())
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            isClickable = true // touches between keys don't fall through to the app
            isFocusable = false
        }
        activity.addContentView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )
        return view
    }

    private fun render() {
        val view = root ?: return
        view.removeAllViews()
        val rows = if (symbols) {
            listOf("1234567890", "-/:;()$&@\"", ".,?!'#%*+=")
        } else {
            listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
        }
        rows.forEachIndexed { index, chars ->
            val row = newRow()
            val last = index == rows.lastIndex
            if (last && !symbols) row.addView(key(if (shift) "⇧" else "⇪", 1.5f) { shift = !shift; render() })
            chars.forEach { c ->
                val label = if (shift && !symbols) c.uppercaseChar().toString() else c.toString()
                row.addView(key(label) { type(label) })
            }
            if (last) row.addView(key("⌫", 1.5f, repeat = true) { press(KeyEvent.KEYCODE_DEL) })
            view.addView(row)
        }
        val bottom = newRow()
        bottom.addView(key(if (symbols) "ABC" else "?123", 1.6f) { symbols = !symbols; render() })
        bottom.addView(key(",") { type(",") })
        bottom.addView(key("space", 5f) { type(" ") })
        bottom.addView(key(".") { type(".") })
        bottom.addView(key("Enter", 1.8f) { press(KeyEvent.KEYCODE_ENTER) })
        bottom.addView(key("Hide", 1.6f) { hide() })
        view.addView(bottom)
    }

    private fun newRow() = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40f))
    }

    private fun key(label: String, weight: Float = 1f, repeat: Boolean = false, onPress: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = if (label.length > 1) 14f else 18f
            gravity = Gravity.CENTER
            isFocusable = false // keep focus on the text field
            background = GradientDrawable().apply {
                cornerRadius = dp(6f).toFloat()
                setColor(0xFF2A303A.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2f), dp(2f), dp(2f), dp(2f))
            }
            if (repeat) {
                // Hold to keep deleting.
                val repeater = object : Runnable {
                    override fun run() {
                        onPress()
                        postDelayed(this, 80L)
                    }
                }
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { onPress(); v.postDelayed(repeater, 450L) }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.removeCallbacks(repeater)
                    }
                    true
                }
            } else {
                setOnClickListener { onPress() }
            }
        }

    private fun type(text: String) {
        val events = keyMap.getEvents(text.toCharArray())
        if (events != null) {
            events.forEach { activity.dispatchKeyEvent(it) }
        } else {
            val now = SystemClock.uptimeMillis()
            @Suppress("DEPRECATION")
            activity.dispatchKeyEvent(KeyEvent(now, text, KeyCharacterMap.VIRTUAL_KEYBOARD, 0))
        }
        if (shift) {
            shift = false
            render()
        }
    }

    private fun press(code: Int) {
        val now = SystemClock.uptimeMillis()
        activity.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        activity.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }
}
