package dev.cplusdroid.screenshot

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Injects zero-fling 60 Hz touch glide swipes inside privileged Shizuku (`UserService`)
 * or Root (`app_process`) contexts using `InputManagerGlobal` / `InputManager` reflection,
 * with instant cancellation and `/system/bin/input` fallback.
 */
object TouchInjector {

    private const val STEP_MS = 16L
    private const val INJECT_MODE_ASYNC = 0

    @Volatile
    private var cachedInjector: Pair<Any, Method>? = null
    @Volatile
    private var reflectionFailed = false

    @SuppressLint("PrivateApi")
    private fun resolveInjector(): Pair<Any, Method>? {
        cachedInjector?.let { return it }
        if (reflectionFailed) return null

        val candidateClasses = listOf(
            "android.hardware.input.InputManagerGlobal",
            "android.hardware.input.InputManager"
        )
        for (className in candidateClasses) {
            try {
                val cls = Class.forName(className)
                val getInstance = cls.getMethod("getInstance")
                val instance = getInstance.invoke(null) ?: continue
                val injectMethod = cls.methods.firstOrNull { m ->
                    m.name == "injectInputEvent" &&
                        m.parameterTypes.size == 2 &&
                        InputEvent::class.java.isAssignableFrom(m.parameterTypes[0]) &&
                        (m.parameterTypes[1] == Int::class.javaPrimitiveType ||
                            m.parameterTypes[1] == Int::class.javaObjectType)
                } ?: continue
                val pair = instance to injectMethod
                cachedInjector = pair
                return pair
            } catch (_: Throwable) {
            }
        }
        reflectionFailed = true
        return null
    }

    private fun injectEvent(
        target: Any,
        method: Method,
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ): Boolean {
        val ev = MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            x,
            y,
            1.0f, // pressure
            1.0f, // size
            0,    // metaState
            1.0f, // xPrecision
            1.0f, // yPrecision
            0,    // deviceId = 0 (synthetic, distinct from physical touchscreen)
            0     // edgeFlags
        )
        return try {
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            val res = method.invoke(target, ev, INJECT_MODE_ASYNC)
            (res as? Boolean) ?: true
        } catch (_: Throwable) {
            false
        } finally {
            ev.recycle()
        }
    }

    fun performGlideSwipe(
        x: Float,
        yStart: Float,
        yEnd: Float,
        glideMs: Long,
        holdMs: Long,
        screenWidthPx: Int,
        cancelled: AtomicBoolean
    ): Boolean {
        if (cancelled.get()) return false
        val pair = resolveInjector()
        if (pair == null) {
            return fallbackShellSwipe(x, yStart, yEnd, glideMs + holdMs)
        }
        val (target, method) = pair
        val totalGlide = max(80L, glideMs)
        val totalHold = max(32L, holdMs)
        val downTime = SystemClock.uptimeMillis()

        if (!injectEvent(target, method, downTime, downTime, MotionEvent.ACTION_DOWN, x, yStart)) {
            return fallbackShellSwipe(x, yStart, yEnd, glideMs + holdMs)
        }

        var lastX = x
        var lastY = yStart
        var elapsed = 0L
        while (elapsed < totalGlide) {
            if (cancelled.get()) {
                val now = SystemClock.uptimeMillis()
                injectEvent(target, method, downTime, now, MotionEvent.ACTION_CANCEL, lastX, lastY)
                return false
            }
            val sleepMs = minOf(STEP_MS, totalGlide - elapsed)
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                val now = SystemClock.uptimeMillis()
                injectEvent(target, method, downTime, now, MotionEvent.ACTION_CANCEL, lastX, lastY)
                return false
            }
            if (cancelled.get()) {
                val now = SystemClock.uptimeMillis()
                injectEvent(target, method, downTime, now, MotionEvent.ACTION_CANCEL, lastX, lastY)
                return false
            }
            val now = SystemClock.uptimeMillis()
            elapsed = (now - downTime).coerceAtMost(totalGlide)
            val frac = (elapsed.toFloat() / totalGlide.toFloat()).coerceIn(0f, 1f)
            lastY = yStart + (yEnd - yStart) * frac
            injectEvent(target, method, downTime, now, MotionEvent.ACTION_MOVE, x, lastY)
        }

        // Micro-hold with 2px horizontal jitter (dy=0) to kill fling velocity cleanly.
        val holdX = if (x + 2f < screenWidthPx) x + 2f else x - 2f
        val holdStart = SystemClock.uptimeMillis()
        var holdSent = false
        while (true) {
            if (cancelled.get()) {
                val now = SystemClock.uptimeMillis()
                injectEvent(target, method, downTime, now, MotionEvent.ACTION_CANCEL, holdX, yEnd)
                return false
            }
            val now = SystemClock.uptimeMillis()
            if (!holdSent || now - holdStart < totalHold) {
                injectEvent(target, method, downTime, now, MotionEvent.ACTION_MOVE, holdX, yEnd)
                holdSent = true
            }
            val rem = (holdStart + totalHold) - SystemClock.uptimeMillis()
            if (rem <= 0L) break
            try {
                Thread.sleep(minOf(STEP_MS, rem))
            } catch (_: InterruptedException) {
                val cancelNow = SystemClock.uptimeMillis()
                injectEvent(target, method, downTime, cancelNow, MotionEvent.ACTION_CANCEL, holdX, yEnd)
                return false
            }
        }

        val upTime = SystemClock.uptimeMillis()
        injectEvent(target, method, downTime, upTime, MotionEvent.ACTION_UP, holdX, yEnd)
        return true
    }

    private fun fallbackShellSwipe(x: Float, yStart: Float, yEnd: Float, durationMs: Long): Boolean {
        return try {
            val proc = ProcessBuilder(
                "/system/bin/input",
                "swipe",
                x.roundToLong().toString(),
                yStart.roundToLong().toString(),
                x.roundToLong().toString(),
                yEnd.roundToLong().toString(),
                max(100L, durationMs).toString()
            ).start()
            proc.waitFor(max(2000L, durationMs + 1500L), TimeUnit.MILLISECONDS)
            proc.exitValue() == 0
        } catch (_: Throwable) {
            false
        }
    }
}
