package com.jason.truckdata

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * A plain list of everything the Pi reports. Page 0 starts with the link status; if there are
 * more rows than the car allows on one list, the last row opens the next page.
 * Refreshes at most once a second, and only while it's on screen.
 */
class VehicleScreen(carContext: CarContext, private val page: Int) : Screen(carContext) {

    private val handler = Handler(Looper.getMainLooper())
    private var lastInvalidate = 0L
    private var pending = false

    private val onData: () -> Unit = {
        val since = SystemClock.elapsedRealtime() - lastInvalidate
        if (since >= 1000) {
            refresh()
        } else if (!pending) {
            pending = true
            handler.postDelayed({ pending = false; refresh() }, 1000 - since)
        }
    }

    // Ticks "Ns ago" and the link status even when nothing new arrives.
    private val ticker = object : Runnable {
        override fun run() {
            onData()
            handler.postDelayed(this, 5000)
        }
    }

    private fun refresh() {
        lastInvalidate = SystemClock.elapsedRealtime()
        invalidate()
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                VehicleData.acquire(carContext, onData)
                handler.postDelayed(ticker, 5000)
            }

            override fun onStop(owner: LifecycleOwner) {
                handler.removeCallbacksAndMessages(null)
                pending = false
                VehicleData.release(onData)
            }
        })
    }

    private fun listLimit(): Int {
        if (carContext.carAppApiLevel < 2) return 6
        return runCatching {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6).coerceIn(3, 100)
    }

    override fun onGetTemplate(): Template {
        val rows = Rows.build(VehicleData.snapshot())
        val limit = listLimit()
        val perPage = limit - 1 // keep one slot for "More"
        val start = page * perPage
        val slice = rows.drop(start)
        val hasMore = slice.size > limit
        val shown = if (hasMore) slice.take(perPage) else slice.take(limit)

        val list = ItemList.Builder()
        for (r in shown) {
            val row = Row.Builder().setTitle(r.title)
            r.lines.take(2).forEach { row.addText(it) }
            list.addItem(row.build())
        }
        if (hasMore) {
            list.addItem(
                Row.Builder()
                    .setTitle("More…")
                    .addText("${slice.size - perPage} more")
                    .setOnClickListener { screenManager.push(VehicleScreen(carContext, page + 1)) }
                    .build()
            )
        }

        @Suppress("DEPRECATION")
        val t = ListTemplate.Builder()
            .setTitle(if (page == 0) "Truck Data" else "Truck Data (${page + 1})")
            .setHeaderAction(if (page == 0) Action.APP_ICON else Action.BACK)
        if (shown.isEmpty()) t.setLoading(true) else t.setSingleList(list.build())
        return t.build()
    }
}
