package com.x3dled.app.scan

import android.content.Context
import android.graphics.Bitmap
import com.x3dled.core.model.GrayscaleFrame
import com.x3dled.core.model.ScanFrameMeta
import com.x3dled.core.model.ScanSession
import java.io.File
import java.io.FileOutputStream

/**
 * Optionally records raw grayscale scan frames + `session.json` into `filesDir/recordings/<id>/`
 * for offline debugging or simulator replay.
 */
class SessionRecorder(context: Context, sessionName: String) {
    val outputDir: File =
        File(File(context.filesDir, "recordings"), sessionName).apply { mkdirs() }
    private val framesDir = File(outputDir, "frames").apply { mkdirs() }

    fun saveFrame(meta: ScanFrameMeta, image: GrayscaleFrame): ScanFrameMeta {
        val fileName = "frame_%04d.png".format(meta.frameIndex)
        val outFile = File(framesDir, fileName)
        val argb = IntArray(image.width * image.height)
        for (i in argb.indices) {
            val y = image.luma[i].toInt() and 0xFF
            argb[i] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
        }
        val bmp = Bitmap.createBitmap(argb, image.width, image.height, Bitmap.Config.ARGB_8888)
        FileOutputStream(outFile).use { fos ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
        bmp.recycle()
        return meta.copy(imagePath = "frames/$fileName")
    }

    fun writeSession(session: ScanSession) {
        val json = ScanSession.jsonFormat.encodeToString(ScanSession.serializer(), session)
        File(outputDir, "session.json").writeText(json)
    }
}
