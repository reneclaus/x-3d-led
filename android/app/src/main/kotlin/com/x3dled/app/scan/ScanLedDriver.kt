package com.x3dled.app.scan

import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.x3dled.core.colorscan.ColorCodePattern
import com.x3dled.core.colorscan.ColorScanSettings
import com.x3dled.core.colorscan.TakeIo
import com.x3dled.core.wled.DdpPacketizer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Drives WLED over DDP from a dedicated high-priority thread with sub-millisecond step timing
 * (sleep, then spin to the deadline). While scanning it sends the colour code at the settings'
 * step rate and reports every step; otherwise it refreshes an idle frame (white for aiming, or
 * off) so WLED stays in realtime mode.
 */
class ScanLedDriver(
    private val host: String,
    private val port: Int,
    private val ledCount: Int,
    private val settings: ColorScanSettings
) {
    private class Code(val writer: TakeIo.WledWriter?, val startNs: Long)

    @Volatile private var running = false

    @Volatile private var code: Code? = null

    /** Idle frame: steady white (aiming) or off. */
    @Volatile var aimLights = true

    @Volatile var sentSteps = 0L
        private set

    @Volatile var maxLateMs = 0.0
        private set

    @Volatile var error: String? = null
        private set

    /**
     * Per-LED drive states during the code ([ColorCodePattern.FULL], DIM or OFF), read before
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
    private val pattern = ColorCodePattern(ledCount, settings.seed, settings.colors)

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "ScanLedDriver").apply { start() }
    }

    /** Starts the colour code; every sent step goes to [writer] when given. */
    fun startCode(writer: TakeIo.WledWriter?) {
        sentSteps = 0
        maxLateMs = 0.0
        code = Code(writer, SystemClock.elapsedRealtimeNanos() + 20_000_000L)
    }

    /** Returns once no further code step will be written. */
    fun stopCode() {
        synchronized(lock) { code = null }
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
        var active: Code? = null
        var step = 0L
        try {
            while (running) {
                val c = code
                if (c == null) {
                    active = null
                    val now = SystemClock.elapsedRealtimeNanos()
                    if (now - lastIdleNs > 400_000_000L) {
                        lastIdleNs = now
                        pattern.renderSolid(aimLights, rgb)
                        send(socket, addr)
                    }
                    Thread.sleep(5)
                    continue
                }
                if (active !== c) {
                    active = c
                    step = 0
                }
                val target = c.startNs + step * periodNs
                waitUntil(target)
                synchronized(lock) {
                    if (code === c) {
                        pattern.renderCode(step, rgb, ledStates?.invoke(), settings.anchorLevel)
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
