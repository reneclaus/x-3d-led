package com.reneclaus.x3dled.app.scan

import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.reneclaus.x3dled.core.colorscan.ColorCodePattern
import com.reneclaus.x3dled.core.colorscan.ColorLevels
import com.reneclaus.x3dled.core.colorscan.ColorScanSettings
import com.reneclaus.x3dled.core.colorscan.TakeIo
import com.reneclaus.x3dled.core.wled.DdpPacketizer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Drives WLED over DDP from a dedicated high-priority thread with sub-millisecond step timing
 * (sleep, then spin to the deadline). While scanning it sends the color code at the settings'
 * step rate and reports every step; otherwise it refreshes an idle frame (white for aiming, or
 * off) so WLED stays in realtime mode.
 */
class ScanLedDriver(
    private val host: String,
    private val port: Int,
    val ledCount: Int,
    private val settings: ColorScanSettings
) {
    /** A run of code steps from [firstStep], the first sent at [startNs]. */
    private class Code(val writer: TakeIo.WledWriter?, val startNs: Long, val firstStep: Long)

    @Volatile private var running = false

    @Volatile private var code: Code? = null

    /** Idle frame: steady white (aiming) or off. */
    @Volatile var aimLights = true

    /** Shown instead of the idle frame while set (RGB per LED, e.g. the scan's progress on the tree). */
    @Volatile var idleFrame: ByteArray? = null

    /** The code run that [pauseCode] stopped, for [resumeCode]. */
    @Volatile private var paused: Code? = null

    @Volatile var sentSteps = 0L
        private set

    @Volatile var maxLateMs = 0.0
        private set

    @Volatile var error: String? = null
        private set

    /**
     * Per-LED drive states during the code ([ColorCodePattern.FULL] or OFF), read before
     * every step; the [stepListener] gets the symbols as sent, off LEDs as 0.
     */
    @Volatile var ledStates: (() -> ByteArray?)? = null

    /**
     * Called on the driver thread after each code step is sent: (step, sendStartNs, symbols).
     * Steps are consecutive from 0; [symbols] is a fresh copy the listener may keep.
     */
    @Volatile var stepListener: ((Long, Long, ByteArray) -> Unit)? = null

    private var thread: Thread? = null
    private val lock = Object()
    private val packetizer = DdpPacketizer()
    private val rgb = ByteArray(ledCount * 3)
    @Volatile private var pattern = ColorCodePattern(ledCount, settings.seed, settings.colors, settings.code)

    /** New drive levels for the code and the aiming white (the scan's calibration); not while the code runs. */
    fun setColors(colors: ColorLevels) {
        synchronized(lock) { pattern = ColorCodePattern(ledCount, settings.seed, colors, settings.code) }
        // The idle frame is redrawn with the new levels at once.
        idleFrame = idleFrame?.copyOf()
    }

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "ScanLedDriver").apply { start() }
    }

    /** Starts the color code; every sent step goes to [writer] when given. */
    fun startCode(writer: TakeIo.WledWriter?) {
        sentSteps = 0
        maxLateMs = 0.0
        paused = null
        code = Code(writer, SystemClock.elapsedRealtimeNanos() + 20_000_000L, 0)
    }

    /** Returns once no further code step will be written. */
    fun stopCode() {
        synchronized(lock) {
            code = null
            paused = null
        }
    }

    /** Stops the code until [resumeCode]; the idle frame shows meanwhile. */
    fun pauseCode() {
        synchronized(lock) {
            paused = code ?: return
            code = null
        }
    }

    /**
     * Continues a paused code with the next step: step numbers stay consecutive (the decoder
     * needs them so), with a gap in their send times.
     */
    fun resumeCode() {
        synchronized(lock) {
            val p = paused ?: return
            paused = null
            code = Code(p.writer, SystemClock.elapsedRealtimeNanos() + 20_000_000L, sentSteps)
        }
    }

    fun stop() {
        running = false
        code = null
        thread?.join(2000)
        thread = null
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        val socket =
            try {
                DatagramSocket()
            } catch (t: Throwable) {
                error = "UDP socket: ${t.message}"
                return
            }
        val addr =
            try {
                InetAddress.getByName(host)
            } catch (t: Throwable) {
                error = "Resolve $host: ${t.message}"
                socket.close()
                return
            }
        val periodNs = (1e9 / settings.stepHz).toLong()
        var lastIdleNs = 0L
        var lastIdleFrame: ByteArray? = null
        var active: Code? = null
        var step = 0L
        try {
            while (running) {
                val c = code
                if (c == null) {
                    active = null
                    val now = SystemClock.elapsedRealtimeNanos()
                    val frame = idleFrame
                    if (now - lastIdleNs > 400_000_000L || frame !== lastIdleFrame) {
                        lastIdleNs = now
                        lastIdleFrame = frame
                        if (frame != null && frame.size == rgb.size) frame.copyInto(rgb) else pattern.renderSolid(aimLights, rgb)
                        send(socket, addr)
                    }
                    Thread.sleep(5)
                    continue
                }
                if (active !== c) {
                    active = c
                    step = c.firstStep
                }
                val target = c.startNs + (step - c.firstStep) * periodNs
                waitUntil(target)
                synchronized(lock) {
                    if (code === c) {
                        pattern.renderCode(step, rgb, ledStates?.invoke())
                        val t0 = SystemClock.elapsedRealtimeNanos()
                        send(socket, addr)
                        val t1 = SystemClock.elapsedRealtimeNanos()
                        val late = (t0 - target) / 1e6
                        if (late > maxLateMs) maxLateMs = late
                        c.writer?.write(t0, t1, step, settings.stepHz, rgb)
                        stepListener?.invoke(step, t0, pattern.symbols.copyOf())
                        sentSteps++
                        step++
                    }
                }
            }
        } catch (t: Throwable) {
            error = "LED driver: ${t.message}"
            Log.e(TAG, "loop", t)
        } finally {
            runCatching {
                rgb.fill(0)
                send(socket, addr)
            }
            socket.close()
        }
    }

    private fun send(socket: DatagramSocket, addr: InetAddress) {
        for (p in packetizer.buildPackets(rgb)) {
            socket.send(DatagramPacket(p, p.size, addr, port))
        }
    }

    private fun waitUntil(targetNs: Long) {
        while (true) {
            val remain = targetNs - SystemClock.elapsedRealtimeNanos()
            if (remain <= 0) return
            if (remain > 2_000_000L) {
                Thread.sleep((remain - 1_500_000L) / 1_000_000L)
            } else {
                Thread.yield()
            }
        }
    }

    private companion object {
        const val TAG = "ScanLedDriver"
    }
}
