package com.x3dled.app.lab

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import android.view.Surface
import java.io.File

/**
 * H.264 encoder whose input [Surface] is a direct camera output, muxed to MP4. Frames are stored
 * in sensor orientation (the MP4 rotation hint says how to display them) and their presentation
 * times are the camera sensor timestamps (elapsedRealtime base), so video frames match
 * blobs.bin / capture.csv by timestamp.
 */
class LabVideoEncoder(
    file: File,
    width: Int,
    height: Int,
    fps: Int,
    bitrateMbps: Int,
    orientationHint: Int
) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val inputSurface: Surface
    private var track = -1
    private var muxerStarted = false
    private val drainThread: Thread

    @Volatile var writtenFrames = 0L
        private set

    @Volatile var error: String? = null
        private set

    @Volatile private var lastPtsUs = Long.MIN_VALUE

    init {
        val format =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        muxer.setOrientationHint(orientationHint)
        codec.start()
        drainThread = Thread({ drainLoop() }, "LabVideoDrain").apply { start() }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 20_000)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buf != null && info.size > 0 && !isConfig && muxerStarted &&
                            info.presentationTimeUs > lastPtsUs
                        ) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, buf, info)
                            lastPtsUs = info.presentationTimeUs
                            writtenFrames++
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (t: Throwable) {
            error = "Video encoder: ${t.message}"
            Log.e(TAG, "drain", t)
        }
    }

    /** Call once the camera no longer writes to [inputSurface]. Blocks until the MP4 is closed. */
    fun finish() {
        runCatching { codec.signalEndOfInputStream() }
        drainThread.join(5000)
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { if (muxerStarted) muxer.stop() }
        runCatching { muxer.release() }
        runCatching { inputSurface.release() }
    }

    private companion object {
        const val TAG = "LabVideoEncoder"
    }
}
