package com.reneclaus.x3dled.app.playback

/**
 * Decides when the phone tracker should reopen its camera. Android takes the camera away when
 * the app leaves the screen (the playback service is not a camera service) or when another app
 * claims it; the tracker keeps running on the rotation sensor, and without this it never saw a
 * frame again until playback was stopped and started (HISTORY 6.71).
 *
 * The camera needs reopening when it reported an error, or when no frame has arrived for
 * [stallMs]. Attempts are spaced [firstRetryMs] apart, doubling up to [maxRetryMs] while they
 * keep failing (in the background every attempt fails); [nudge] (the camera may be free again)
 * allows the next attempt at once. A frame resets everything.
 *
 * Times are milliseconds on one monotonic clock.
 */
class CameraWatchdog(
    private val stallMs: Long = 1500,
    private val firstRetryMs: Long = 1000,
    private val maxRetryMs: Long = 4000
) {
    private var lastFrameMs = 0L
    private var failed = false
    private var lastAttemptMs = 0L
    private var retryMs = firstRetryMs
    private var nudged = false

    /** Attempts since the camera last delivered a frame. */
    var attempts = 0
        private set

    /** The camera was (re)opened at [nowMs]: frames should follow within [stallMs]. */
    @Synchronized
    fun opened(nowMs: Long) {
        lastFrameMs = nowMs
        failed = false
    }

    /** A frame arrived. */
    @Synchronized
    fun frame(nowMs: Long) {
        lastFrameMs = nowMs
        failed = false
        attempts = 0
        retryMs = firstRetryMs
        nudged = false
    }

    /** The camera reported an error or was disconnected. */
    @Synchronized
    fun failed() {
        failed = true
    }

    /** The camera may be free again (another app released it, or this one came back on screen). */
    @Synchronized
    fun nudge() {
        nudged = true
    }

    /** True when the camera should be reopened now; the caller then reopens it. */
    @Synchronized
    fun shouldReopen(nowMs: Long): Boolean {
        val broken = failed || nowMs - lastFrameMs > stallMs
        if (!broken) return false
        if (attempts > 0 && !nudged && nowMs - lastAttemptMs < retryMs) return false
        if (attempts > 0) retryMs = (retryMs * 2).coerceAtMost(maxRetryMs)
        attempts++
        lastAttemptMs = nowMs
        nudged = false
        // The reopened camera gets its own stall window before the next attempt.
        lastFrameMs = nowMs
        failed = false
        return true
    }
}
