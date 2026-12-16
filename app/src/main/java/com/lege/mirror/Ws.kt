package com.lege.mirror

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

class WsConn(
    private val input: InputStream,
    private val output: OutputStream,
    private val onText: (String) -> Unit,
    private val onClose: () -> Unit
) {
    @Volatile
    var open = true

    @Volatile
    var busy = false

    private val lock = Any()

    companion object {
        const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun accept(key: String): String {
            val md = MessageDigest.getInstance("SHA-1")
            val d = md.digest((key + GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(d)
        }
    }

    fun sendText(s: String) {
        sendFrame(0x1, s.toByteArray(Charsets.UTF_8))
    }

    fun sendBinary(b: ByteArray) {
        if (!open) return
        if (busy) return
        busy = true
        try {
            sendFrame(0x2, b)
        } finally {
            busy = false
        }
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        if (!open) return
        synchronized(lock) {
            try {
                output.write(0x80 or opcode)
                val len = payload.size
                if (len < 126) {
                    output.write(len)
                } else if (len < 65536) {
                    output.write(126)
                    output.write((len shr 8) and 0xFF)
                    output.write(len and 0xFF)
                } else {
                    output.write(127)
                    var i = 7
                    while (i >= 0) {
                        output.write(((len.toLong() shr (8 * i)) and 0xFF).toInt())
                        i--
                    }
                }
                output.write(payload)
                output.flush()
            } catch (e: Exception) {
                open = false
                onClose()
            }
        }
    }

    fun readLoop() {
        try {
            while (open) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    val a = input.read()
                    val b = input.read()
                    if (a < 0 || b < 0) break
                    len = (((a shl 8) or b) and 0xFFFF).toLong()
                } else if (len == 127L) {
                    var v = 0L
                    var i = 0
                    while (i < 8) {
                        val x = input.read()
                        if (x < 0) return
                        v = (v shl 8) or x.toLong()
                        i++
                    }
                    len = v
                }
                val mask = ByteArray(4)
                if (masked) {
                    var r = 0
                    while (r < 4) {
                        val n = input.read(mask, r, 4 - r)
                        if (n <= 0) return
                        r += n
                    }
                }
                if (len > 4_000_000L) break
                val data = ByteArray(len.toInt())
                var read = 0
                while (read < data.size) {
                    val n = input.read(data, read, data.size - read)
                    if (n <= 0) return
                    read += n
                }
                if (masked) {
                    var i = 0
                    while (i < data.size) {
                        data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                        i++
                    }
                }
                when (opcode) {
                    0x1 -> onText(String(data, Charsets.UTF_8))
                    0x8 -> open = false
                    0x9 -> sendFrame(0xA, data)
                }
            }
        } catch (e: Exception) {
        } finally {
            open = false
            onClose()
        }
    }
}
