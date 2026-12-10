package com.nuvio.app.car.screens

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Base screen with a coroutine scope tied to the screen and a rate-limited invalidate. */
abstract class NuvioCarScreen(carContext: CarContext) : Screen(carContext) {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lastInvalidateAt = 0L
    private var pendingInvalidate: Job? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                scope.cancel()
            }
        })
    }

    /**
     * Hosts limit how often a template may be refreshed, so updates that stream in (stream
     * lists, poster images) are batched to at most one refresh per [minIntervalMs].
     */
    protected fun invalidateSoon(minIntervalMs: Long = 1_500L) {
        if (pendingInvalidate?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        val wait = (lastInvalidateAt + minIntervalMs - now).coerceAtLeast(0L)
        pendingInvalidate = scope.launch {
            if (wait > 0) delay(wait)
            lastInvalidateAt = SystemClock.elapsedRealtime()
            invalidate()
        }
    }

    /** Re-reads the template whenever this screen comes back on top (e.g. after a sub-menu). */
    protected fun refreshOnReturn() {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            private var started = false
            override fun onStart(owner: LifecycleOwner) {
                if (started) invalidate()
                started = true
            }
        })
    }

    protected fun listLimit(): Int =
        runCatching {
            carContext.getCarService(ConstraintManager::class.java)
                .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        }.getOrDefault(6).coerceIn(1, 100)
}

/** Loads poster art for list rows and caches it for the whole car session. */
internal object CarImages {
    private val cache = ConcurrentHashMap<String, CarIcon>()

    fun cached(url: String?): CarIcon? = url?.let(cache::get)

    suspend fun load(carContext: CarContext, url: String?, sizePx: Int = 192): CarIcon? {
        if (url.isNullOrBlank()) return null
        cache[url]?.let { return it }
        val request = ImageRequest.Builder(carContext)
            .data(url)
            .size(sizePx)
            .allowHardware(false)
            .build()
        val result = runCatching { SingletonImageLoader.get(carContext).execute(request) }.getOrNull()
        val bitmap: Bitmap = (result as? SuccessResult)?.image?.toBitmap() ?: return null
        val icon = CarIcon.Builder(IconCompat.createWithBitmap(bitmap)).build()
        cache[url] = icon
        return icon
    }
}

internal fun String.carLine(maxChars: Int = 80): String {
    val line = lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString("  ")
    return if (line.length <= maxChars) line else line.take(maxChars - 1).trimEnd() + "…"
}
