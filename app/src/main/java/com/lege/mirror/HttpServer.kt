package com.lege.mirror

import android.content.Context
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class HttpServer(private val port: Int, private val ctx: Context) {

    private var socket: ServerSocket? = null

    @Volatile
    private var running = false

    private val pool = Executors.newCachedThreadPool()

    private class Head(val line: String, val length: Int, val headers: Map<String, String>)

    fun start() {
        val ss = ServerSocket(port)
        socket = ss
        running = true
        while (running) {
            val s = try {
                ss.accept()
            } catch (e: Exception) {
                break
            }
            pool.execute { serve(s) }
        }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (e: Exception) {
        }
    }

    private fun serve(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 20000
            val input = s.getInputStream()
            val out = BufferedOutputStream(s.getOutputStream())
            val head = readHead(input) ?: return
            val parts = head.line.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val qi = target.indexOf('?')
            val path = if (qi >= 0) target.substring(0, qi) else target
            val query = if (qi >= 0) target.substring(qi + 1) else ""
            val q = parseQuery(query)
            val body = readBody(input, head.length)

            val svc = ScreenService.instance

            if (path == "/api/ping") {
                respond(out, 200, "text/plain; charset=utf-8", "ok".toByteArray())
                return
            }
            if (svc == null) {
                respond(out, 503, "text/plain; charset=utf-8", "stopped".toByteArray())
                return
            }

            if (path == "/ws") {
                if (q["pin"] != svc.pin) {
                    respond(out, 401, "text/plain; charset=utf-8", "pin".toByteArray())
                    return
                }
                val key = head.headers["sec-websocket-key"]
                if (key == null) {
                    respond(out, 400, "text/plain; charset=utf-8", "no key".toByteArray())
                    return
                }
                val accept = WsConn.accept(key)
                out.write(("HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").toByteArray())
                out.flush()
                try {
                    s.soTimeout = 0
                } catch (e: Exception) {
                }
                val c = WsConn(input, out, { t -> svc.onClientText(t) }, { })
                svc.attachWs(c)
                try {
                    c.readLoop()
                } finally {
                    c.open = false
                    svc.detachWs(c)
                }
                return
            }

            if (path == "/stream") {
                if (q["pin"] != svc.pin) {
                    respond(out, 401, "text/plain; charset=utf-8", "pin".toByteArray())
                    return
                }
                svc.switchMode("mjpeg")
                var waited = 0
                while (svc.frame == null && waited < 3000) {
                    Thread.sleep(50)
                    waited += 50
                }
                stream(s, out, svc)
                return
            }

            if (path.startsWith("/api/")) {
                if (q["pin"] != svc.pin) {
                    respond(out, 401, "text/plain; charset=utf-8", "pin".toByteArray())
                    return
                }
                when (path) {
                    "/api/status" -> {
                        val o = JSONObject()
                        o.put("ok", true)
                        o.put("url", svc.url)
                        o.put("blank", svc.blankOn)
                        o.put("fps", svc.fps)
                        o.put("mode", svc.mode)
                        o.put("clients", svc.clientCount())
                        o.put("w", svc.vw)
                        o.put("h", svc.vh)
                        respond(out, 200, "application/json; charset=utf-8", o.toString().toByteArray())
                    }
                    "/api/tap" -> {
                        val j = parse(body)
                        val ok = svc.injectTap(
                            j.optDouble("x", 0.5).toFloat(),
                            j.optDouble("y", 0.5).toFloat(),
                            j.optLong("ms", 60L)
                        )
                        respond(out, 200, "text/plain; charset=utf-8", (if (ok) "ok" else "no").toByteArray())
                    }
                    "/api/swipe" -> {
                        val j = parse(body)
                        val ok = svc.injectSwipe(
                            j.optDouble("x1", 0.5).toFloat(),
                            j.optDouble("y1", 0.5).toFloat(),
                            j.optDouble("x2", 0.5).toFloat(),
                            j.optDouble("y2", 0.5).toFloat(),
                            j.optLong("ms", 200L)
                        )
                        respond(out, 200, "text/plain; charset=utf-8", (if (ok) "ok" else "no").toByteArray())
                    }
                    "/api/key" -> {
                        val j = parse(body)
                        val a = j.optString("a", "")
                        val ok = if (a == "wake") {
                            svc.wakeScreen()
                            true
                        } else {
                            svc.global(a)
                        }
                        respond(out, 200, "text/plain; charset=utf-8", (if (ok) "ok" else "no").toByteArray())
                    }
                    "/api/text" -> {
                        val j = parse(body)
                        val ok = svc.typeText(j.optString("t", ""))
                        respond(out, 200, "text/plain; charset=utf-8", (if (ok) "ok" else "no").toByteArray())
                    }
                    "/api/blank" -> {
                        val j = parse(body)
                        svc.setBlank(j.optBoolean("on", false))
                        respond(out, 200, "text/plain; charset=utf-8", (if (svc.blankOn) "on" else "off").toByteArray())
                    }
                    else -> respond(out, 404, "text/plain; charset=utf-8", "no".toByteArray())
                }
                return
            }

            val name = if (path == "/" || path.isEmpty()) "index.html" else path.trimStart('/')
            if (name.contains("..")) {
                respond(out, 400, "text/plain; charset=utf-8", "bad".toByteArray())
                return
            }
            val bytes = asset(name)
            if (bytes == null) {
                respond(out, 404, "text/plain; charset=utf-8", "not found".toByteArray())
            } else {
                respond(out, 200, mime(name), bytes)
            }
        } catch (e: Exception) {
        } finally {
            try {
                s.close()
            } catch (e: Exception) {
            }
        }
    }

    private fun parse(body: String): JSONObject {
        return try {
            JSONObject(body.ifEmpty { "{}" })
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun stream(s: Socket, out: OutputStream, svc: ScreenService) {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
        var last: ByteArray? = null
        while (running) {
            val f = svc.frame
            if (f != null && f !== last) {
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + f.size + "\r\n\r\n").toByteArray())
                out.write(f)
                out.write("\r\n".toByteArray())
                out.flush()
                last = f
            }
            Thread.sleep(20)
        }
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $code OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private fun readHead(input: InputStream): Head? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            val n = sb.length
            if (n >= 4 && sb[n - 4] == '\r' && sb[n - 3] == '\n' && sb[n - 2] == '\r' && sb[n - 1] == '\n') break
            if (n > 16384) break
        }
        val text = sb.toString()
        val lines = text.split("\r\n")
        val headers = HashMap<String, String>()
        var len = 0
        for (i in 1 until lines.size) {
            val l = lines[i]
            val idx = l.indexOf(':')
            if (idx > 0) {
                val k = l.substring(0, idx).trim().lowercase()
                val v = l.substring(idx + 1).trim()
                headers[k] = v
                if (k == "content-length") len = v.toIntOrNull() ?: 0
            }
        }
        return Head(lines.firstOrNull() ?: "", len, headers)
    }

    private fun readBody(input: InputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n <= 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (q.isEmpty()) return map
        for (pair in q.split("&")) {
            if (pair.isEmpty()) continue
            val i = pair.indexOf('=')
            val k = if (i >= 0) pair.substring(0, i) else pair
            val v = if (i >= 0) pair.substring(i + 1) else ""
            try {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (e: Exception) {
                map[k] = v
            }
        }
        return map
    }

    private fun mime(name: String): String {
        return when {
            name.endsWith(".html") -> "text/html; charset=utf-8"
            name.endsWith(".js") -> "application/javascript; charset=utf-8"
            name.endsWith(".css") -> "text/css; charset=utf-8"
            name.endsWith(".webmanifest") -> "application/manifest+json; charset=utf-8"
            name.endsWith(".json") -> "application/json; charset=utf-8"
            name.endsWith(".png") -> "image/png"
            name.endsWith(".svg") -> "image/svg+xml"
            else -> "application/octet-stream"
        }
    }

    private fun asset(name: String): ByteArray? {
        return try {
            val ins = ctx.assets.open(name)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            ins.close()
            out.toByteArray()
        } catch (e: Exception) {
            null
        }
    }
}
