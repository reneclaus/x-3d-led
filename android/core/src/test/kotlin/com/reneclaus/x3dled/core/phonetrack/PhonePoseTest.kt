package com.reneclaus.x3dled.core.phonetrack

import com.reneclaus.x3dled.core.colorscan.CsMath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PhonePoseTest {
    @After
    fun tidy() = PhoneTracking.end()

    private val ident = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

    /** A sensor reading for a portrait phone whose camera looks along world +y. */
    private val rot = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, -1.0, 0.0, 1.0, 0.0)

    @Test
    fun poseMatchesTheBeamAndIsARotation() {
        val f = PoseFilter()
        // Sensor world turned 90 degrees about z into the tree frame.
        val corr = doubleArrayOf(0.0, -1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0)
        f.onFix(doubleArrayOf(1.0, 2.0, 1.2), corr, 1L)
        val p = f.pose(rot, null, 0.0, 2L)!!
        val a = f.aim(rot, null, 0.0, 2L)!!
        val d = p.viewDir
        assertEquals(a.dx, d[0], 1e-9)
        assertEquals(a.dy, d[1], 1e-9)
        assertEquals(a.dz, d[2], 1e-9)
        // Looking along world +y, turned to tree -x; the screen's top stays up.
        assertEquals(-1.0, d[0], 1e-9)
        assertEquals(1.0, p.upDir[2], 1e-9)
        val m = p.deviceToTree
        val i = CsMath.mul3(m, CsMath.transpose3(m))
        for (k in 0 until 9) assertEquals(if (k % 4 == 0) 1.0 else 0.0, i[k], 1e-9)
        assertEquals(1.0, p.eye[0], 1e-9)
    }

    @Test
    fun trackingStates() {
        assertEquals(PhoneTracking.State.OFF, PhoneTracking.state(0L))
        PhoneTracking.publish(PoseFilter().apply { onFix(DoubleArray(3), ident, 1L) }.pose(rot, null, 0.0, 1L)!!)
        assertNull("ignored while no tracker runs", PhoneTracking.pose)
        PhoneTracking.begin()
        assertEquals(PhoneTracking.State.SEARCHING, PhoneTracking.state(0L))
        val p = PoseFilter().apply { onFix(DoubleArray(3), ident, 1L) }.pose(rot, null, 0.0, 1L)!!
        PhoneTracking.publish(p)
        PhoneTracking.onFix(1_000_000_000L)
        assertNotNull(PhoneTracking.pose)
        assertEquals(PhoneTracking.State.TRACKING, PhoneTracking.state(1_100_000_000L))
        assertEquals(PhoneTracking.State.HOLDING, PhoneTracking.state(2_000_000_000L))
        PhoneTracking.end()
        assertNull(PhoneTracking.pose)
        assertEquals(PhoneTracking.State.OFF, PhoneTracking.state(2_000_000_000L))
    }
}
