package dev.cplusdroid.screenshot

/**
 * Distinguishes our own Accessibility gesture injection (`dispatchGesture`)
 * `ACTION_DOWN` from real user screen touches received via `ACTION_OUTSIDE`.
 *
 * When Android delivers `ACTION_OUTSIDE`, its `deviceId` may either reflect the
 * input device or be masked depending on OS version. Physical touchscreen events
 * always switch immediately; otherwise, at most one `ACTION_OUTSIDE` within
 * [INJECTED_DOWN_WINDOW_MS] of dispatching segment 0 of our synthetic glide is
 * absorbed as our own synthetic touch-down.
 */
class AutoTouchGuard {

    @Volatile
    private var expectingInjectedDown = false

    @Volatile
    private var injectedDownSentAtMs = 0L

    fun reset() {
        expectingInjectedDown = false
        injectedDownSentAtMs = 0L
    }

    fun onInjectedDownSent(nowMs: Long) {
        injectedDownSentAtMs = nowMs
        expectingInjectedDown = true
    }

    fun onInjectedGestureEnded() {
        expectingInjectedDown = false
    }

    fun shouldSwitchToManual(nowMs: Long, isRealPhysicalTouch: Boolean): Boolean {
        if (isRealPhysicalTouch) return true
        if (expectingInjectedDown && nowMs - injectedDownSentAtMs in 0L..INJECTED_DOWN_WINDOW_MS) {
            expectingInjectedDown = false
            return false
        }
        expectingInjectedDown = false
        return true
    }

    companion object {
        const val INJECTED_DOWN_WINDOW_MS = 100L
    }
}
