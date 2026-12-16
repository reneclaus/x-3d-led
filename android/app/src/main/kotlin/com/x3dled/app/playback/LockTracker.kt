package com.x3dled.app.playback

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.content.ContextCompat
import com.x3dled.core.model.LedCloud
import com.x3dled.core.phonetrack.CameraGeometry
import com.x3dled.core.phonetrack.CameraModel
import com.x3dled.core.phonetrack.LockDecoder
import com.x3dled.core.phonetrack.LockResult
import com.x3dled.core.phonetrack.LockState
import com.x3dled.core.phonetrack.LockSweep
import kotlin.math.hypot

/** How a lock ended: [message] is for the user. */
data class LockOutcome(
    val success: Boolean,
    val message: String,
    /** The solved pose when [success]. */
    val result: LockResult? = null
)

/** Finds where the phone is relative to the tree when the user presses Lock. */
interface LockSource {
    /** Runs the lock sweep and calls [onDone] (on any thread) when it has finished or failed. */
    fun lock(cloud: LedCloud, onDone: (LockOutcome) -> Unit)

    fun cancel()
}

/**
 * Plays the [LockSweep] on the tree and watches it with the back camera: the camera looks at the
 * tree, the sweep tells which LED is which (see [LockDecoder]), and PnP gives the phone's position,
 * which the projection uses as the viewer's eye and the phone tracker starts from. The rotation
 * sensor stabilizes the image against hand shake.
 */
class LockTracker(private val context: Context) : LockSource {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var thread: HandlerThread? = null
    private var camera: LumaCamera? = null
    private var running = false
    private val rotation = DoubleArray(9)
    private val rotF = FloatArray(9)
    @Volatile private var haveRotation = false

    private val sensorListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rotF, event.values)
                synchronized(rotation) { for (i in 0 until 9) rotation[i] = rotF[i].toDouble() }
                haveRotation = true
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

    @Synchronized
    override fun lock(cloud: LedCloud, onDone: (LockOutcome) -> Unit) {
        if (running) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onDone(LockOutcome(false, "Allow camera access to lock the view."))
            return
        }
        running = true
        val t = HandlerThread("LockTracker").apply { start() }
        thread = t
        val h = Handler(t.looper)
        val cam = LumaCamera(context, h)
        camera = cam
        val (w, hgt) = cam.pickSize(1280)
        val model: CameraModel =
            cam.model(w, hgt)
                ?: return finish(onDone, LockOutcome(false, "The camera's field of view is unknown."))
        val sensor =
            sensorManager?.let {
                it.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                    ?: it.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            }
        sensor?.let { sensorManager?.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME, h) }

        val decoder =
            LockDecoder(
                cloud,
                CameraGeometry(model),
                w,
                hgt,
                LockDecoder.Config(step = (w / 320).coerceAtLeast(1))
            )
        var startNs = 0L
        var frames = 0
        var firstFrameNs = 0L
        var finished = false
        val rot = DoubleArray(9)

        cam.open(
            w,
            hgt,
            LumaCamera.Exposure(timeUs = 1000, iso = 400),
            minIntervalMs = 25,
            onFrame = { f ->
                if (finished) return@open
                if (firstFrameNs == 0L) firstFrameNs = f.timeNs
                // Let the exposure settle for a few frames before the sweep begins.
                if (startNs == 0L) {
                    if (f.timeNs - firstFrameNs < SETTLE_NS) return@open
                    startNs = LockState.begin()
                }
                val t = (f.timeNs - startNs) / 1e9
                if (t >= 0) {
                    val r =
                        if (haveRotation) synchronized(rotation) { rotation.copyInto(rot) } else null
                    decoder.addFrame(t, f.luma, f.rowStride, r)
                    frames++
                }
                if (t > LockSweep.TOTAL_SEC + 0.3) {
                    finished = true
                    val result = runCatching { decoder.solve() }.getOrNull()
                    Log.i(TAG, "lock: $frames frames, result=$result")
                    LockState.end()
                    finish(
                        onDone,
                        if (result != null) {
                            val d = hypot(result.eye[0], result.eye[1])
                            LockOutcome(true, "Locked: you are %.1f m from the tree.".format(d), result)
                        } else {
                            LockOutcome(
                                false,
                                "Couldn't see the tree clearly. Hold the phone still with the whole tree in view and try again (a darker room helps)."
                            )
                        }
                    )
                }
            },
            onFail = { why ->
                Log.w(TAG, "lock failed: $why")
                if (!finished) {
                    finished = true
                    LockState.end()
                    finish(onDone, LockOutcome(false, "Camera problem: $why"))
                }
            }
        )
        // Safety net: never leave the tree in the sweep.
        h.postDelayed(
            {
                if (!finished) {
                    finished = true
                    LockState.end()
                    finish(onDone, LockOutcome(false, "No camera frames arrived."))
                }
            },
            ((SETTLE_NS / 1e6) + (LockSweep.TOTAL_SEC + 4.0) * 1000).toLong()
        )
    }

    @Synchronized
    override fun cancel() {
        if (!running) return
        LockState.end()
        teardown()
    }

    private fun finish(onDone: (LockOutcome) -> Unit, outcome: LockOutcome) {
        teardown()
        onDone(outcome)
    }

    @Synchronized
    private fun teardown() {
        running = false
        sensorManager?.unregisterListener(sensorListener)
        camera?.close()
        camera = null
        thread?.quitSafely()
        thread = null
        haveRotation = false
    }

    private companion object {
        const val TAG = "LockTracker"
        const val SETTLE_NS = 400_000_000L
    }
}
