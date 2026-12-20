package com.reneclaus.x3dled.app.scan

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import java.io.BufferedWriter
import java.io.File

/**
 * Reads gyroscope, accelerometer and game-rotation-vector samples at the fastest rate, passes
 * the game rotation vector to [grvListener] and, when a file is given, logs all three to
 * imu.csv (`sensor,tNs,x,y,z,w`). SensorEvent timestamps share the camera's elapsedRealtime clock.
 */
class ScanImuRecorder(context: Context) {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var thread: HandlerThread? = null
    private var out: BufferedWriter? = null
    private val counts = HashMap<String, Long>()

    /** Also receives every game-rotation-vector sample (tNs, values) on the IMU thread. */
    @Volatile var grvListener: ((Long, FloatArray) -> Unit)? = null

    private val sensors: List<Pair<String, Sensor>> =
        listOfNotNull(
            sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { "gyro" to it },
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { "accel" to it },
            sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)?.let { "grv" to it }
        )

    private val listener =
        object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val name = sensors.firstOrNull { it.second == e.sensor }?.first ?: return
                val v = e.values
                val w = if (v.size > 3) v[3] else 0f
                out?.write("$name,${e.timestamp},${v[0]},${v[1]},${v[2]},$w\n")
                counts[name] = (counts[name] ?: 0L) + 1
                if (name == "grv") grvListener?.invoke(e.timestamp, v.copyOf())
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }

    fun describe(): Map<String, String> =
        sensors.associate { (n, s) -> n to "${s.name} (${s.vendor}) minDelayUs=${s.minDelay}" }

    fun start(file: File?) {
        val t = HandlerThread("ScanImu").apply { start() }
        thread = t
        out = file?.bufferedWriter()?.also { it.write("sensor,tNs,x,y,z,w\n") }
        counts.clear()
        val h = Handler(t.looper)
        for ((_, s) in sensors) sm.registerListener(listener, s, 0, h)
    }

    /** Stops logging and returns per-sensor sample counts. */
    fun stop(): Map<String, Long> {
        sm.unregisterListener(listener)
        val t = thread
        if (t != null) {
            Handler(t.looper).post {
                runCatching { out?.close() }
                out = null
            }
            t.quitSafely()
            t.join(2000)
        }
        thread = null
        return HashMap(counts)
    }
}
