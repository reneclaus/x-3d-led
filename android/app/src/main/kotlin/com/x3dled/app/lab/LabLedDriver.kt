package com.x3dled.app.lab

import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.x3dled.core.lab.LabLedPattern
import com.x3dled.core.lab.LabPatternGenerator
import com.x3dled.core.lab.LabPresets
import com.x3dled.core.lab.LabRecordIo
import com.x3dled.core.lab.LabSettings
import com.x3dled.core.wled.DdpPacketizer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Drives WLED over DDP from a dedicated high-priority thread with sub-millisecond step timing
 * (sleep, then spin to the deadline). While recording it plays the settings' LED schedule and logs
 * every sent frame to wled.bin; otherwise it refreshes an idle frame (aim lights or off) so WLED
 * stays in realtime mode.
 */
class LabLedDriver(
    private val host: String,
    private val port: Int,
    private val ledCount: Int,
    private val onEvent: (String, String) -> Unit
) {
    private class Schedule(
        val settings: LabSettings,
        val writer: LabRecordIo.WledWriter,
        val startNs: Long,
        val onComplete: () -> Unit
    )

    @Volatile private var running = false

    @Volatile private var schedule: Schedule? = null

    @Volatile var idlePattern: LabLedPattern = LabLedPattern.OFF

    @Volatile var idleSettings: LabSettings = LabSettings()

    @Volatile var sentSteps = 0L
        private set

    @Volatile var currentStepHz = 0.0
        private set

    @Volatile var currentPattern: LabLedPattern = LabLedPattern.OFF
        private set

    @Volatile var maxLateMs = 0.0
        private set

    @Volatile var error: String? = null
        private set

    /**
     * Called on the driver thread after each scheduled step is sent: (step, sendStartNs, symbols).
     * Steps are consecutive within a schedule; [symbols] is a fresh copy the listener may keep.
     */
    @Volatile var stepListener: ((Long, Long, ByteArray) -> Unit)? = null

    private var thread: Thread? = null
    private val lock = Object()
    private val packetizer = DdpPacketizer()
    private val rgb = ByteArray(ledCount * 3)

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "LabLedDriver").apply { start() }
    }

    fun startSchedule(settings: LabSettings, writer: LabRecordIo.WledWriter, onComplete: () -> Unit) {
        sentSteps = 0
        maxLateMs = 0.0
        schedule = Schedule(settings, writer, SystemClock.elapsedRealtimeNanos() + 20_000_000L, onComplete)
    }

    /** Returns once no further frame of the old schedule will be written. */
    fun stopSchedule() {
        synchronized(lock) { schedule = null }
    }

    fun stop() {
        running = false
        schedule = null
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
        var lastIdleNs = 0L
        var active: Schedule? = null
        var gen: LabPatternGenerator? = null
        var segIdx = 0
        var segStartNs = 0L
        var stepInSeg = 0L
        var globalStep = 0L
        try {
            while (running) {
                val sched = schedule
                if (sched == null) {
                    active = null
                    val now = SystemClock.elapsedRealtimeNanos()
                    if (now - lastIdleNs > 400_000_000L) {
                        lastIdleNs = now
                        val s = idleSettings
                        LabPatternGenerator(ledCount, s.seed, s.colors, s.subsetPeriodSec)
                            .render(idlePattern, 0L, 0.0, 1.0, rgb)
                        send(socket, addr)
                        currentPattern = idlePattern
                        currentStepHz = 0.0
                    }
                    Thread.sleep(5)
                    continue
                }
                if (active !== sched) {
                    active = sched
                    gen = LabPatternGenerator(ledCount, sched.settings.seed, sched.settings.colors, sched.settings.subsetPeriodSec)
                    segIdx = 0
                    segStartNs = sched.startNs
                    stepInSeg = 0
                    globalStep = 0
                }
                val segs = sched.settings.ledSegments
                if (segIdx >= segs.size) {
                    synchronized(lock) { if (schedule === sched) schedule = null }
                    onEvent("led", "schedule complete")
                    sched.onComplete()
                    lastIdleNs = 0L
                    continue
                }
                val seg = segs[segIdx]
                val periodNs = (1e9 / seg.stepHz.coerceIn(1.0, 240.0)).toLong()
                val target = segStartNs + stepInSeg * periodNs
                val dur = seg.durationSec
                if (dur != null && target >= segStartNs + (dur * 1e9).toLong()) {
                    segStartNs += (dur * 1e9).toLong()
                    segIdx++
                    stepInSeg = 0
                    if (segIdx < segs.size) {
                        onEvent("led", "segment $segIdx ${segs[segIdx].pattern} ${segs[segIdx].stepHz} Hz")
                    }
                    continue
                }
                waitUntil(target)
                val elapsedSec = (target - sched.startNs) / 1e9
                val frac = LabPresets.activeFractionAt(sched.settings, elapsedSec)
                synchronized(lock) {
                    if (schedule === sched) {
                        gen!!.render(seg.pattern, globalStep, elapsedSec, frac, rgb)
                        val t0 = SystemClock.elapsedRealtimeNanos()
                        send(socket, addr)
                        val t1 = SystemClock.elapsedRealtimeNanos()
                        val late = (t0 - target) / 1e6
                        if (late > maxLateMs) maxLateMs = late
                        sched.writer.write(t0, t1, globalStep, segIdx, seg.pattern, seg.stepHz, frac, rgb)
                        stepListener?.invoke(globalStep, t0, gen!!.symbols.copyOf())
                        currentPattern = seg.pattern
                        currentStepHz = seg.stepHz
                        sentSteps++
                        globalStep++
                        stepInSeg++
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
        const val TAG = "LabLedDriver"
    }
}
