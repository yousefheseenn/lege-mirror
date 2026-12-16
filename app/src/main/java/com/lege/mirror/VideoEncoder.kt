package com.lege.mirror

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.io.ByteArrayOutputStream

class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val fps: Int = 60,
    private val onFormat: (String) -> Unit,
    private val onFrame: (ByteArray, Boolean) -> Unit
) {
    var surface: Surface? = null
        private set

    private var codec: MediaCodec? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    fun start(): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            if (Build.VERSION.SDK_INT >= 23) {
                try {
                    format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                } catch (e: Exception) {
                }
                try {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                } catch (e: Exception) {
                }
                try {
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                } catch (e: Exception) {
                }
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = c.createInputSurface()
            c.start()
            codec = c
            running = true
            val t = Thread({ drain() }, "encoder-drain")
            t.start()
            thread = t
            true
        } catch (e: Exception) {
            release()
            false
        }
    }

    fun requestKeyFrame() {
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec?.setParameters(b)
        } catch (e: Exception) {
        }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val c = codec ?: break
            try {
                val idx = c.dequeueOutputBuffer(info, 10000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    sps = readBuf(f, "csd-0")
                    pps = readBuf(f, "csd-1")
                    onFormat(codecString(sps))
                } else if (idx >= 0) {
                    val buf = c.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val data = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(data)
                        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        if (key && sps != null && pps != null) {
                            val bo = ByteArrayOutputStream()
                            bo.write(sps)
                            bo.write(pps)
                            bo.write(data)
                            onFrame(bo.toByteArray(), true)
                        } else {
                            onFrame(data, key)
                        }
                    }
                    c.releaseOutputBuffer(idx, false)
                }
            } catch (e: Exception) {
                if (!running) break
            }
        }
    }

    private fun readBuf(f: MediaFormat, key: String): ByteArray? {
        return try {
            val b = f.getByteBuffer(key) ?: return null
            val out = ByteArray(b.remaining())
            b.get(out)
            out
        } catch (e: Exception) {
            null
        }
    }

    private fun codecString(sps: ByteArray?): String {
        if (sps == null || sps.size < 8) return "avc1.42E01E"
        var i = 0
        while (i + 3 < sps.size) {
            if (sps[i].toInt() == 0 && sps[i + 1].toInt() == 0 && sps[i + 2].toInt() == 1) break
            i++
        }
        val p = i + 4
        if (p + 2 >= sps.size) return "avc1.42E01E"
        val profile = sps[p].toInt() and 0xFF
        val compat = sps[p + 1].toInt() and 0xFF
        val level = sps[p + 2].toInt() and 0xFF
        return "avc1." + String.format("%02X%02X%02X", profile, compat, level)
    }

    fun release() {
        running = false
        try {
            thread?.join(500)
        } catch (e: Exception) {
        }
        thread = null
        try {
            codec?.stop()
        } catch (e: Exception) {
        }
        try {
            codec?.release()
        } catch (e: Exception) {
        }
        codec = null
        try {
            surface?.release()
        } catch (e: Exception) {
        }
        surface = null
    }
}
