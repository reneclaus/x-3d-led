package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.ColorScanSession
import com.reneclaus.x3dled.core.model.LedCloud
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrackingRecordingTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun roundTripsFramesAndSentFrames() {
        val cloud = LedCloud.jsonFormat.decodeFromString(LedCloud.serializer(), javaClass.getResource("/phonetrack/tree-dec10.json")!!.readText())
        val dir = tmp.newFolder("rec")
        val w = TrackingRecording.Writer(dir, cloud)
        val spots = RawSpots(2, floatArrayOf(10f, 20f), floatArrayOf(30f, 40f), floatArrayOf(100f, 200f), floatArrayOf(9f, 8f), floatArrayOf(1f, 2f), floatArrayOf(3f, 4f), floatArrayOf(5f, 6f))
        val k = ColorScanSession.Intrinsics(1060.0, 1060.0, 720.0, 540.0, doubleArrayOf(0.08, -0.2, 0.0, 0.0, 0.18))
        val rot = DoubleArray(9) { it * 0.1 }
        w.addFrame(TrackingRecording.Frame(123L, 8_000_000L, 15_000_000L, rot, 1440, 1080, k, spots))
        w.addSent(100L, ByteArray(cloud.ledCount * 3) { 7 })
        w.close()
        val frames = ArrayList<TrackingRecording.Frame>()
        TrackingRecording.forEachFrame(dir) { frames.add(it) }
        assertEquals(1, frames.size)
        val f = frames[0]
        assertEquals(123L, f.timeNs)
        assertEquals(15_000_000L, f.skewNs)
        assertArrayEquals(rot, f.rot, 0.0)
        assertEquals(1060.0, f.k.fx, 0.0)
        assertArrayEquals(spots.py, f.spots.py, 0f)
        assertArrayEquals(spots.b, f.spots.b, 0f)
        val shown = TrackingRecording.readShown(dir)
        assertEquals(7, shown.levelAt(150L, 3))
        assertEquals(cloud.ledCount, TrackingRecording.readTree(dir).ledCount)
    }
}
