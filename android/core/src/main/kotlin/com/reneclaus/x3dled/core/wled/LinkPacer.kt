package com.reneclaus.x3dled.core.wled

/**
 * Keeps the tree close behind the app when the Wi-Fi to the WLED controller cannot carry every
 * frame.
 *
 * DDP is UDP: nothing tells the sender that frames are arriving late. When the link to the
 * controller is slower than the stream (a weak signal, a far mesh node), the frames wait in the
 * phone's and the access point's queues and the tree falls seconds behind; it even keeps playing
 * the queued frames after the app stops sending. So a probe (a ping, answered by the controller
 * through the same queues) measures the round trip twice a second, and the pacer lowers the frame
 * rate when the round trip grows above the quickest one seen (the queue is filling), stops sending
 * while probes go unanswered (so the queue drains), and raises the rate again step by step while
 * probes come back quickly.
 *
 * Starting cold ([start] with `warm = false`, after a while without streaming), nothing is sent
 * until a probe has come back (the link is awake) or [warmupTimeoutMs] has passed, and the rate
 * starts at [startFps]. A warm start goes straight to [maxFps].
 *
 * If probing turns out to be unavailable ([probeUnavailable] before any probe came back), the
 * pacer streams at [maxFps] as if it were not there; while no probe has come back yet the rate
 * rises step by step anyway, so a network that drops pings also ends up at the full rate. Thread-safe: probes arrive on another thread.
 */
class LinkPacer(
    private val maxFps: Double = WledClient.DEFAULT_MAX_FRAME_RATE_HZ,
    private val minFps: Double = 5.0,
    private val startFps: Double = 10.0,
    /** Added per quick probe. */
    private val stepFps: Double = 5.0,
    /** A round trip this much above the quickest is quick: the rate may rise. */
    private val quickExtraMs: Long = 80,
    /** A round trip this much above the quickest (or none) is slow: the rate halves. */
    private val slowExtraMs: Long = 250,
    /** A warm-up probe answered within this long wakes the link. */
    private val warmupAnswerMs: Long = 300,
    private val warmupTimeoutMs: Long = 2_000
) {
    enum class Phase {
        /** Not streaming. */
        IDLE,

        /** Waiting for the link to answer before the first frame. */
        WARMING,
        STREAMING,

        /** Probes are not coming back: sending nothing until the queue drains. */
        PAUSED
    }

    var phase: Phase = Phase.IDLE
        @Synchronized get
        private set

    /** Frames per second allowed now (0 while warming up or paused). */
    val fps: Double
        @Synchronized get() = if (phase == Phase.STREAMING) rateFps else 0.0

    private var rateFps = maxFps
    private var startNs = 0L
    private var nextFrameNs = Long.MIN_VALUE
    private var quickestMs = Long.MAX_VALUE
    private var answered = false
    private var probing = true
    private var slowStreak = 0

    /** Streaming begins; [warm] when the tree was streamed to a moment ago. */
    @Synchronized
    fun start(nowNs: Long, warm: Boolean) {
        startNs = nowNs
        nextFrameNs = Long.MIN_VALUE
        quickestMs = Long.MAX_VALUE
        answered = false
        probing = true
        slowStreak = 0
        if (warm) {
            phase = Phase.STREAMING
            rateFps = maxFps
        } else {
            phase = Phase.WARMING
            rateFps = startFps
        }
    }

    @Synchronized
    fun stop() {
        phase = Phase.IDLE
    }

    /** The probe cannot run here (it failed at once): stream as if there were no pacer. */
    @Synchronized
    fun probeUnavailable() {
        if (answered || phase == Phase.IDLE) return
        probing = false
        phase = Phase.STREAMING
        rateFps = maxFps
    }

    /** A probe came back after [rttMs], or not at all (null) within its timeout. */
    @Synchronized
    fun onProbe(rttMs: Long?) {
        if (phase == Phase.IDLE || !probing) return
        if (rttMs != null) {
            answered = true
            quickestMs = minOf(quickestMs, rttMs)
        }
        if (phase == Phase.WARMING) {
            if (rttMs != null && rttMs <= warmupAnswerMs) phase = Phase.STREAMING
            return
        }
        // Until a probe has come back there is nothing to compare with: rise blindly, so a
        // network that drops pings still ends up at the full rate.
        if (!answered) {
            rateFps = minOf(maxFps, rateFps + stepFps)
            return
        }
        val extra = if (rttMs == null) Long.MAX_VALUE else rttMs - quickestMs
        when {
            extra > slowExtraMs -> {
                rateFps = maxOf(minFps, rateFps / 2)
                slowStreak++
                if (slowStreak >= 2) phase = Phase.PAUSED
            }
            else -> {
                slowStreak = 0
                phase = Phase.STREAMING
                if (extra <= quickExtraMs) rateFps = minOf(maxFps, rateFps + stepFps)
            }
        }
    }

    /** Whether to send a frame now (and if so, takes the slot). */
    @Synchronized
    fun admit(nowNs: Long): Boolean {
        if (phase == Phase.WARMING && nowNs - startNs >= warmupTimeoutMs * 1_000_000L) {
            phase = Phase.STREAMING
        }
        if (phase != Phase.STREAMING) return false
        // At the full rate the client's own limit paces the frames.
        if (rateFps >= maxFps) return true
        if (nextFrameNs != Long.MIN_VALUE && nowNs < nextFrameNs) return false
        nextFrameNs = nowNs + (1e9 / rateFps).toLong()
        return true
    }

    /** A line for the user while the link holds the stream back; null when it does not. */
    @Synchronized
    fun note(): String? = when (phase) {
        Phase.WARMING -> "Waking the tree's Wi-Fi…"
        Phase.PAUSED -> "The tree's Wi-Fi is behind: waiting for it to catch up"
        Phase.STREAMING ->
            if (rateFps < maxFps) "Slow Wi-Fi to the tree: %.0f frames/s".format(rateFps) else null
        Phase.IDLE -> null
    }
}
