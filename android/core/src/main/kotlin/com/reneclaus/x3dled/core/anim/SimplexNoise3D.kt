package com.reneclaus.x3dled.core.anim

import kotlin.math.floor

/**
 * Deterministic, allocation-free 3D gradient noise based on Ken Perlin's improved 3D noise
 * (reproducible across JVM/Android without per-frame heap allocations).
 */
object SimplexNoise3D {
    private val perm = IntArray(512)

    init {
        val base =
            intArrayOf(
                151, 160, 137, 91, 90, 15, 131, 13, 201, 95, 96, 53, 194, 233, 7, 225,
                140, 36, 103, 30, 69, 142, 8, 99, 37, 240, 21, 10, 23, 190, 6, 148,
                247, 120, 234, 75, 0, 26, 197, 62, 94, 252, 219, 203, 117, 35, 11, 32,
                57, 177, 33, 88, 237, 149, 56, 87, 174, 20, 125, 136, 171, 168, 68, 175,
                74, 165, 71, 134, 139, 48, 27, 166, 77, 146, 158, 231, 83, 111, 229, 122,
                60, 211, 133, 230, 220, 105, 92, 41, 55, 46, 245, 40, 244, 102, 143, 54,
                65, 25, 63, 161, 1, 216, 80, 73, 209, 76, 132, 187, 208, 89, 18, 169,
                200, 196, 135, 130, 116, 188, 159, 86, 164, 100, 109, 198, 173, 186, 3, 64,
                52, 217, 226, 250, 124, 123, 5, 202, 38, 147, 118, 126, 255, 82, 85, 212,
                207, 206, 59, 227, 47, 16, 58, 17, 182, 189, 28, 42, 223, 183, 170, 213,
                119, 248, 152, 2, 44, 154, 163, 70, 221, 153, 101, 155, 167, 43, 172, 9,
                129, 22, 39, 253, 19, 98, 108, 110, 79, 113, 224, 232, 178, 185, 112, 104,
                218, 246, 97, 228, 251, 34, 242, 193, 238, 210, 144, 12, 191, 179, 162, 241,
                81, 51, 145, 235, 249, 14, 239, 107, 49, 192, 214, 31, 181, 199, 106, 157,
                184, 84, 204, 176, 115, 121, 50, 45, 127, 4, 150, 254, 138, 236, 205, 93,
                222, 114, 67, 29, 24, 72, 243, 141, 128, 195, 78, 66, 215, 61, 156, 180
            )
        for (i in 0 until 512) {
            perm[i] = base[i and 255]
        }
    }

    fun noise(x: Double, y: Double, z: Double): Double {
        val xi = floor(x).toInt()
        val yi = floor(y).toInt()
        val zi = floor(z).toInt()

        val xRel = x - xi
        val yRel = y - yi
        val zRel = z - zi

        val cx = xi and 255
        val cy = yi and 255
        val cz = zi and 255

        val u = fade(xRel)
        val v = fade(yRel)
        val w = fade(zRel)

        val a = perm[cx] + cy
        val aa = perm[a] + cz
        val ab = perm[a + 1] + cz
        val b = perm[cx + 1] + cy
        val ba = perm[b] + cz
        val bb = perm[b + 1] + cz

        val x1 = lerp(u, grad(perm[aa], xRel, yRel, zRel), grad(perm[ba], xRel - 1, yRel, zRel))
        val x2 =
            lerp(
                u,
                grad(perm[ab], xRel, yRel - 1, zRel),
                grad(perm[bb], xRel - 1, yRel - 1, zRel)
            )
        val y1 = lerp(v, x1, x2)

        val x3 =
            lerp(
                u,
                grad(perm[aa + 1], xRel, yRel, zRel - 1),
                grad(perm[ba + 1], xRel - 1, yRel, zRel - 1)
            )
        val x4 =
            lerp(
                u,
                grad(perm[ab + 1], xRel, yRel - 1, zRel - 1),
                grad(perm[bb + 1], xRel - 1, yRel - 1, zRel - 1)
            )
        val y2 = lerp(v, x3, x4)

        return lerp(w, y1, y2).coerceIn(-1.0, 1.0)
    }

    private fun fade(t: Double): Double = t * t * t * (t * (t * 6.0 - 15.0) + 10.0)

    private fun lerp(t: Double, a: Double, b: Double): Double = a + t * (b - a)

    private fun grad(hash: Int, x: Double, y: Double, z: Double): Double {
        val h = hash and 15
        val u = if (h < 8) x else y
        val v = if (h < 4) {
            y
        } else if (h == 12 || h == 14) {
            x
        } else {
            z
        }
        return (if ((h and 1) == 0) u else -u) + (if ((h and 2) == 0) v else -v)
    }
}
