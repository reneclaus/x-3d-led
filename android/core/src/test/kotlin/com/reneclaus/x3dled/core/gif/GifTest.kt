package com.reneclaus.x3dled.core.gif

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.metadata.IIOMetadataNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GifTest {
    /** Encodes frames with ImageIO's GIF writer, each [delayCs] hundredths of a second. */
    private fun encode(frames: List<BufferedImage>, delayCs: Int): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("gif").next()
        val out = ByteArrayOutputStream()
        val ios = ImageIO.createImageOutputStream(out)
        writer.output = ios
        writer.prepareWriteSequence(null)
        for (f in frames) {
            val meta = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(f), null)
            val root = meta.getAsTree(meta.nativeMetadataFormatName) as IIOMetadataNode
            val gce = IIOMetadataNode("GraphicControlExtension")
            gce.setAttribute("disposalMethod", "none")
            gce.setAttribute("userInputFlag", "FALSE")
            gce.setAttribute("transparentColorFlag", "FALSE")
            gce.setAttribute("delayTime", delayCs.toString())
            gce.setAttribute("transparentColorIndex", "0")
            root.appendChild(gce)
            meta.setFromTree(meta.nativeMetadataFormatName, root)
            writer.writeToSequence(IIOImage(f, null, meta), null)
        }
        writer.endWriteSequence()
        ios.close()
        return out.toByteArray()
    }

    private fun solid(w: Int, h: Int, rgb: Int, leftRgb: Int = rgb): BufferedImage =
        BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).also { img ->
            for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, if (x < w / 2) leftRgb else rgb)
        }

    @Test
    fun decodesFramesColorsAndDelays() {
        val data = encode(listOf(solid(20, 10, 0x0000FF, leftRgb = 0xFF0000), solid(20, 10, 0x00FF00)), 7)
        val gif = GifDecoder.decode(data)
        assertNotNull(gif)
        assertEquals(20, gif!!.width)
        assertEquals(10, gif.height)
        assertEquals(2, gif.argb.size)
        assertEquals(70, gif.delaysMs[0])
        // 5 fully-colored pixels survive quantization to the palette within a few levels.
        fun near(a: Int, b: Int) = (0..2).all { Math.abs(((a shr (8 * it)) and 0xFF) - ((b shr (8 * it)) and 0xFF)) < 12 }
        assertEquals(true, near(gif.argb[0][2], 0xFF0000))
        assertEquals(true, near(gif.argb[0][15], 0x0000FF))
        assertEquals(true, near(gif.argb[1][2], 0x00FF00))
    }

    @Test
    fun framesLoopByTime() {
        val g = GifFrames(1, 1, listOf(intArrayOf(1), intArrayOf(2), intArrayOf(3)), listOf(100, 200, 100))
        assertEquals(1, g.frameAt(0.05)[0])
        assertEquals(2, g.frameAt(0.15)[0])
        assertEquals(3, g.frameAt(0.35)[0])
        assertEquals(1, g.frameAt(0.45)[0])
    }

    @Test
    fun notAGifIsNull() {
        assertNull(GifDecoder.decode(ByteArray(40) { 7 }))
    }

    @Test
    fun santaHasFramesAndColor() {
        val s = DancingSanta.frames
        assertEquals(DancingSanta.FRAMES, s.argb.size)
        assertEquals(true, s.argb[0].count { it ushr 24 != 0 } > 600)
    }

    @Test
    fun downscaleKeepsAspectAndAveragesColor() {
        val g = GifFrames(8, 4, listOf(IntArray(32) { 0xFFFF0000.toInt() }), listOf(100)).downscaled(4)
        assertEquals(4, g.width)
        assertEquals(2, g.height)
        assertEquals(0xFFFF0000.toInt(), g.argb[0][0])
    }
}
