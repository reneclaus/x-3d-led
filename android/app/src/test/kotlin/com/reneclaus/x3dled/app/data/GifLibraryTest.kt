package com.reneclaus.x3dled.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class GifLibraryTest {
    @Test
    fun keepsTheLastFewNewestFirstAndRemembersTheChoice() {
        val dir = Files.createTempDirectory("gifs").toFile()
        val lib = GifLibrary(dir, maxEntries = 3)
        assertNull(lib.selected.value)
        // The built-in Santa has a thumbnail with something in it.
        assertTrue(lib.thumbnail(null)!!.argb.first().count { it ushr 24 != 0 } > 500)

        val ids = (1..4).map { lib.add(tinyGif(it))!! }
        // Newest first, only three kept, the newest shown.
        assertEquals(listOf(ids[3], ids[2], ids[1]), lib.recent.value)
        assertEquals(ids[3], lib.selected.value)
        assertEquals(3, dir.listFiles { f -> f.name.endsWith(".gif") }!!.size)
        assertEquals(1, lib.frames(ids[2])!!.width)
        assertNotNull(lib.thumbnail(ids[1]))

        // Adding one again moves it to the front instead of keeping two copies.
        assertEquals(ids[1], lib.add(tinyGif(2)))
        assertEquals(listOf(ids[1], ids[3], ids[2]), lib.recent.value)

        lib.select(ids[2])
        val reopened = GifLibrary(dir, maxEntries = 3)
        assertEquals(listOf(ids[1], ids[3], ids[2]), reopened.recent.value)
        assertEquals(ids[2], reopened.selected.value)

        reopened.select(null)
        assertNull(GifLibrary(dir, maxEntries = 3).selected.value)
    }

    @Test
    fun refusesWhatIsNotAGif() {
        val lib = GifLibrary(null)
        assertNull(lib.add("not a gif".toByteArray()))
        assertTrue(lib.recent.value.isEmpty())
        assertNotNull(lib.add(tinyGif(9)))
        assertEquals(1, lib.recent.value.size)
    }

    companion object {
        /** A 1×1 GIF whose pixel's red level is [shade] (so each shade is a different file). */
        fun tinyGif(shade: Int): ByteArray =
            intArrayOf(
                0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, 0x80, 0x00, 0x00,
                shade and 0xFF, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
                0x02, 0x02, 0x44, 0x01, 0x00, 0x3B
            ).map { it.toByte() }.toByteArray()
    }
}
