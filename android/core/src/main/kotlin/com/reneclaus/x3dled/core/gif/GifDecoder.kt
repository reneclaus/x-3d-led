package com.reneclaus.x3dled.core.gif

/**
 * A small GIF decoder (GIF87a/89a: LZW, interlacing, local palettes, transparency, disposal
 * methods), pure Kotlin so it runs the same on the phone and in tests. Frames come out composited
 * onto the logical screen.
 */
object GifDecoder {
    /** Decodes [data]; null when it is not a readable GIF. Stops quietly at a damaged frame. */
    fun decode(data: ByteArray, maxFrames: Int = 400): GifFrames? =
        runCatching { Reader(data).read(maxFrames) }.getOrNull()

    private class Reader(val d: ByteArray) {
        var p = 0

        fun u8() = d[p++].toInt() and 0xFF

        fun u16() = u8() or (u8() shl 8)

        fun read(maxFrames: Int): GifFrames? {
            if (d.size < 13 || String(d, 0, 3, Charsets.US_ASCII) != "GIF") return null
            p = 6
            val w = u16()
            val h = u16()
            val flags = u8()
            p += 2 // background index, aspect
            if (w <= 0 || h <= 0 || w.toLong() * h > 4_000_000) return null
            var global: IntArray? = null
            if (flags and 0x80 != 0) global = palette(2 shl (flags and 7))

            val frames = ArrayList<IntArray>()
            val delays = ArrayList<Int>()
            var canvas = IntArray(w * h)
            var delay = 100
            var transparent = -1
            var disposal = 0
            while (p < d.size && frames.size < maxFrames) {
                when (u8()) {
                    0x21 -> {
                        val label = u8()
                        if (label == 0xF9 && d[p].toInt() == 4) {
                            p++
                            val packed = u8()
                            delay = u16() * 10
                            val tIdx = u8()
                            disposal = (packed shr 2) and 7
                            transparent = if (packed and 1 != 0) tIdx else -1
                            p++ // terminator
                        } else {
                            skipBlocks()
                        }
                    }
                    0x2C -> {
                        val left = u16()
                        val top = u16()
                        val iw = u16()
                        val ih = u16()
                        val packed = u8()
                        val table = if (packed and 0x80 != 0) palette(2 shl (packed and 7)) else global
                        val interlaced = packed and 0x40 != 0
                        val minCode = u8()
                        val pixels = lzw(minCode, iw * ih)
                        val before = if (disposal == 3) canvas.copyOf() else null
                        paint(canvas, w, h, left, top, iw, ih, interlaced, pixels, table ?: return null, transparent)
                        frames.add(canvas.copyOf())
                        delays.add(if (delay < 20) 100 else delay)
                        when (disposal) {
                            2 -> for (y in top until minOf(top + ih, h)) for (x in left until minOf(left + iw, w)) canvas[y * w + x] = 0
                            3 -> canvas = before!!
                        }
                        delay = 100
                        transparent = -1
                        disposal = 0
                    }
                    0x3B -> break
                    else -> break
                }
            }
            return if (frames.isEmpty()) null else GifFrames(w, h, frames, delays)
        }

        fun palette(n: Int): IntArray {
            val t = IntArray(n)
            for (i in 0 until n) t[i] = (0xFF shl 24) or (u8() shl 16) or (u8() shl 8) or u8()
            return t
        }

        fun skipBlocks() {
            while (true) {
                val n = u8()
                if (n == 0) return
                p += n
            }
        }

        fun lzw(minCode: Int, count: Int): ByteArray {
            val packed = java.io.ByteArrayOutputStream()
            while (true) {
                val n = u8()
                if (n == 0) break
                packed.write(d, p, n)
                p += n
            }
            val src = packed.toByteArray()
            val out = ByteArray(count)
            val clear = 1 shl minCode
            val end = clear + 1
            val prefix = ShortArray(4096)
            val suffix = ByteArray(4096)
            val stack = ByteArray(4097)
            var size = minCode + 1
            var next = clear + 2
            var prev = -1
            var first = 0
            var bits = 0
            var acc = 0
            var sp = 0
            var o = 0
            var i = 0
            for (c in 0 until clear) suffix[c] = c.toByte()
            while (o < count) {
                while (bits < size) {
                    if (i >= src.size) return out
                    acc = acc or ((src[i++].toInt() and 0xFF) shl bits)
                    bits += 8
                }
                val code = acc and ((1 shl size) - 1)
                acc = acc ushr size
                bits -= size
                if (code == clear) {
                    size = minCode + 1
                    next = clear + 2
                    prev = -1
                    continue
                }
                if (code == end) break
                if (prev == -1) {
                    out[o++] = suffix[code]
                    prev = code
                    first = code
                    continue
                }
                var cur = code
                if (code >= next) {
                    stack[sp++] = first.toByte()
                    cur = prev
                }
                while (cur >= clear) {
                    stack[sp++] = suffix[cur]
                    cur = prefix[cur].toInt()
                }
                first = suffix[cur].toInt() and 0xFF
                stack[sp++] = first.toByte()
                if (next < 4096) {
                    prefix[next] = prev.toShort()
                    suffix[next] = first.toByte()
                    next++
                    if (next == (1 shl size) && size < 12) size++
                }
                prev = code
                while (sp > 0 && o < count) out[o++] = stack[--sp]
                sp = 0
            }
            return out
        }

        fun paint(
            canvas: IntArray, w: Int, h: Int, left: Int, top: Int, iw: Int, ih: Int,
            interlaced: Boolean, px: ByteArray, table: IntArray, transparent: Int
        ) {
            val rows = IntArray(ih) { it }
            if (interlaced) {
                var k = 0
                for ((start, inc) in listOf(0 to 8, 4 to 8, 2 to 4, 1 to 2)) {
                    var y = start
                    while (y < ih) {
                        rows[k++] = y
                        y += inc
                    }
                }
            }
            for (r in 0 until ih) {
                val y = top + rows[r]
                if (y >= h) continue
                for (x in 0 until iw) {
                    val cx = left + x
                    if (cx >= w) continue
                    val idx = px[r * iw + x].toInt() and 0xFF
                    if (idx == transparent || idx >= table.size) continue
                    canvas[y * w + cx] = table[idx]
                }
            }
        }
    }
}
