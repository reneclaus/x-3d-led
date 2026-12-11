package com.x3dled.core.flashlight

import java.nio.file.Files
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashlightRecordingTest {
    private val w = 1280
    private val h = 960
    private val cam = CameraModel(0.61, 0.4575, 90)

    @Test
    fun aRecordingReplaysThroughTheTracker() {
        val t = PassiveLocalizerTest()
        val cloud = t.cloud
        val rnd = Random(21)
        val s = t.scene(rnd, cam)
        val dir = Files.createTempDirectory("flrec").toFile()
        val meta = FlashlightRecording.Meta(w, h, 2, cam.tanHalfX, cam.tanHalfY, cam.sensorOrientation, cloud.treeId, 0L)
        val writer = FlashlightRecording.Writer(dir, meta, cloud)
        val dim = ByteArray(3 * cloud.ledCount) { 12 }
        var tNs = 1_000_000_000L
        repeat(4) {
            writer.addSent(tNs - 200_000_000L, dim)
            val luma = PassiveLocalizerTest.renderLuma(cloud, s, cam, w, h, rnd)
            val small = SpotFinder.downsample(luma, w, h, w, 2)
            val bytes = ByteArray(small.size) { small[it].toInt().coerceIn(0, 255).toByte() }
            writer.addFrame(FlashlightRecording.Frame(tNs, 8000, 800, s.rot, w / 2, h / 2, bytes))
            writer.addOutcome(tNs, "x")
            tNs += 100_000_000L
        }
        writer.close()
        assertEquals(4, writer.framesWritten)

        val back = FlashlightRecording.readMeta(dir)
        assertEquals(meta, back)
        assertEquals(cloud.ledCount, FlashlightRecording.readTree(dir).ledCount)
        val sent = FlashlightRecording.readSent(dir)
        assertEquals(4, sent.size)
        assertArrayEquals(dim, sent[0].rgb)

        val tracker = PassiveTracker(cloud, back.camera, back.fullWidth, back.fullHeight, back.step)
        val steps = ArrayList<PassiveTracker.Step>()
        FlashlightRecording.forEachFrame(dir) { f ->
            assertArrayEquals(s.rot, f.rot!!, 0.0)
            steps.add(tracker.process(f.image, f.width, f.height, f.timeNs, f.rot!!) { _, _ -> BooleanArray(cloud.ledCount) { true } })
        }
        steps.forEach { println(it.outcome) }
        assertEquals(4, steps.size)
        assertTrue(steps.all { it.accepted })
        assertTrue(steps[0].outcome.searched)
        assertTrue(steps.drop(1).all { it.outcome.tracked && !it.outcome.searched })
        val e = tracker.eye!!
        val d = sqrt((0 until 3).sumOf { (e[it] - s.eye[it]) * (e[it] - s.eye[it]) })
        assertTrue("off by $d m", d < 0.1)
        dir.deleteRecursively()
    }

    @Test
    fun litMaskCoversTheDelayWindow() {
        SentFrames.clear()
        val a = ByteArray(9).also { it[0] = 50 } // LED 0 lit
        val b = ByteArray(9).also { it[4] = 50 } // LED 1 lit
        val c = ByteArray(9).also { it[8] = 50 } // LED 2 lit
        SentFrames.record(100, a)
        SentFrames.record(200, b)
        SentFrames.record(300, c)
        // Window 150..250: frame b, and frame a, which was still showing at 150.
        val m = SentFrames.litMask(150, 250, 3)!!
        assertTrue(m[0] && m[1] && !m[2])
        assertNull(SentFrames.litMask(10, 50, 3))
        assertNotNull(SentFrames.litMask(310, 400, 3)!!.let { if (it[2] && !it[0]) it else null })
        SentFrames.clear()
    }
}
