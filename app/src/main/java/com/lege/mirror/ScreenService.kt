package com.lege.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.View
import android.view.WindowManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CopyOnWriteArrayList

class ScreenService : Service() {

    companion object {
        @Volatile
        var instance: ScreenService? = null
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val CHANNEL = "mirror"
        const val NOTIF = 42
        const val PORT = 8080
    }

    @Volatile
    var frame: ByteArray? = null

    @Volatile
    var url: String = ""

    @Volatile
    var pin: String = "1234"

    @Volatile
    var blankOn: Boolean = false

    @Volatile
    var fps: Int = 0

    @Volatile
    var vw: Int = 0

    @Volatile
    var vh: Int = 0

    @Volatile
    var codecName: String = "avc1.42E01E"

    @Volatile
    var mode: String = "h264"

    private val clients = CopyOnWriteArrayList<WsConn>()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var encoder: VideoEncoder? = null
    private var server: HttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var overlay: View? = null
    private var keepOn: View? = null
    private var dimLock: PowerManager.WakeLock? = null
    private var lastWidth = -1
    private var lastFrameAt = 0L
    private var frameCount = 0
    private var lastFpsAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null

    private var downX = 0f
    private var downY = 0f
    private var segX = 0f
    private var segY = 0f
    private var downAt = 0L
    private var lastSegAt = 0L
    private var touching = false
    private var consumed = false

    private val longPress = Runnable {
        if (touching && !consumed) {
            consumed = true
            tapAt(downX, downY, 650L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val t = HandlerThread("mirror")
        t.start()
        thread = t
        bg = Handler(t.looper)

        val sp = getSharedPreferences("lege", Context.MODE_PRIVATE)
        val saved = sp.getString("pin", null)
        pin = saved ?: (1000 + (Math.random() * 9000).toInt()).toString()
        if (saved == null) sp.edit().putString("pin", pin).apply()

        url = "http://" + localIp() + ":" + PORT
        startServer()
        keepAwake()
        keepScreenOn()
        watchRotation()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNow()
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else
            intent?.getParcelableExtra(EXTRA_DATA) as? Intent
        if (data != null && code != 0) {
            main.postDelayed({ startProjection(code, data) }, 500)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNow() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "العرض", NotificationManager.IMPORTANCE_LOW))
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val n = builder
            .setContentTitle("شاشة التلفون شغالة")
            .setContentText(url)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF, n)
        }
    }

    private fun startProjection(code: Int, data: Intent) {
        if (projection != null) return
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try {
            mpm.getMediaProjection(code, data)
        } catch (e: Exception) {
            null
        } ?: return
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, main)
        buildDisplay()
    }

    private fun metrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun buildDisplay() {
        val dm = metrics()
        val maxDim = 1280f
        val scale = minOf(1f, maxDim / maxOf(dm.widthPixels, dm.heightPixels).toFloat())
        var w = ((dm.widthPixels * scale).toInt() / 16) * 16
        var h = ((dm.heightPixels * scale).toInt() / 16) * 16
        if (w < 16) w = 16
        if (h < 16) h = 16
        vw = w
        vh = h
        val handler = bg ?: return
        val currentMode = mode
        handler.post {
            releaseDisplay()
            if (currentMode == "h264") {
                val bitrate = if (w * h > 800000) 6000000 else 3500000
                val enc = VideoEncoder(w, h, bitrate, 60,
                    { c ->
                        codecName = c
                        broadcastCfg()
                    },
                    { data, key -> onFrame(data, key) })
                if (enc.start()) {
                    encoder = enc
                    virtualDisplay = projection?.createVirtualDisplay(
                        "lege-mirror", w, h, dm.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, enc.surface, null, handler
                    )
                    broadcastCfg()
                    enc.requestKeyFrame()
                } else {
                    mode = "mjpeg"
                    handler.post { buildDisplay() }
                }
            } else {
                val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                r.setOnImageAvailableListener({ rd -> onImage(rd) }, handler)
                reader = r
                virtualDisplay = projection?.createVirtualDisplay(
                    "lege-mirror", w, h, dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
                )
            }
        }
    }

    private fun releaseDisplay() {
        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
        }
        virtualDisplay = null
        try {
            reader?.close()
        } catch (e: Exception) {
        }
        reader = null
        try {
            encoder?.release()
        } catch (e: Exception) {
        }
        encoder = null
    }

    fun switchMode(m: String) {
        if (mode == m) return
        mode = m
        buildDisplay()
    }

    private fun onImage(rd: ImageReader) {
        val now = SystemClock.uptimeMillis()
        val img = rd.acquireLatestImage() ?: return
        try {
            if (now - lastFrameAt < 60) return
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val padding = rowStride - pixelStride * vw
            val bmp = Bitmap.createBitmap(vw + padding / pixelStride, vh, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = if (padding == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, vw, vh)
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 60, out)
            frame = out.toByteArray()
            lastFrameAt = now
            if (cropped !== bmp) cropped.recycle()
            bmp.recycle()
        } catch (e: Exception) {
        } finally {
            img.close()
        }
    }

    private fun onFrame(data: ByteArray, key: Boolean) {
        frameCount++
        val now = SystemClock.uptimeMillis()
        if (now - lastFpsAt >= 1000) {
            fps = frameCount
            frameCount = 0
            lastFpsAt = now
        }
        if (clients.isEmpty()) return
        val out = ByteArray(data.size + 1)
        out[0] = if (key) 1 else 0
        System.arraycopy(data, 0, out, 1, data.size)
        for (c in clients) {
            if (c.open) c.sendBinary(out)
        }
    }

    private fun broadcastCfg() {
        val o = JSONObject()
        o.put("t", "cfg")
        o.put("codec", codecName)
        o.put("w", vw)
        o.put("h", vh)
        val s = o.toString()
        for (c in clients) {
            if (c.open) c.sendText(s)
        }
    }

    fun attachWs(conn: WsConn) {
        clients.add(conn)
        if (mode != "h264") {
            mode = "h264"
            buildDisplay()
        } else {
            broadcastCfg()
            encoder?.requestKeyFrame()
        }
    }

    fun detachWs(conn: WsConn) {
        clients.remove(conn)
    }

    fun clientCount(): Int = clients.size

    fun onClientText(text: String) {
        try {
            val j = JSONObject(text)
            when (j.optString("t")) {
                "d" -> touchDown(j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat())
                "m" -> touchMove(j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat())
                "u" -> touchUp(j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat())
                "key" -> {
                    val a = j.optString("a", "")
                    if (a == "wake") wakeScreen() else global(a)
                }
                "text" -> typeText(j.optString("s", ""))
                "blank" -> setBlank(j.optBoolean("on", false))
                "mode" -> switchMode(j.optString("v", "h264"))
            }
        } catch (e: Exception) {
        }
    }

    private fun touchDown(x: Float, y: Float) {
        downX = x
        downY = y
        segX = x
        segY = y
        downAt = SystemClock.uptimeMillis()
        lastSegAt = downAt
        touching = true
        consumed = false
        main.removeCallbacks(longPress)
        main.postDelayed(longPress, 480L)
    }

    private fun touchMove(x: Float, y: Float) {
        if (!touching || consumed) return
        val now = SystemClock.uptimeMillis()
        val dx = x - downX
        val dy = y - downY
        if (Math.abs(dx) > 0.01f || Math.abs(dy) > 0.01f) main.removeCallbacks(longPress)
        if (now - lastSegAt >= 90) {
            val dur = (now - lastSegAt).coerceIn(50L, 180L)
            segment(segX, segY, x, y, dur)
            segX = x
            segY = y
            lastSegAt = now
        }
    }

    private fun touchUp(x: Float, y: Float) {
        if (!touching) return
        touching = false
        main.removeCallbacks(longPress)
        if (consumed) return
        val now = SystemClock.uptimeMillis()
        val dx = x - downX
        val dy = y - downY
        val dist = Math.sqrt((dx * dx + dy * dy).toDouble())
        if (dist < 0.02 && now - downAt < 500) {
            tapAt(x, y, 60L)
        } else if (dist >= 0.02) {
            val dur = (now - lastSegAt).coerceIn(40L, 150L)
            segment(segX, segY, x, y, dur)
        }
    }

    private fun tapAt(nx: Float, ny: Float, ms: Long) {
        val svc = ControlAccessibilityService.instance ?: return
        val dm = metrics()
        val path = Path()
        path.moveTo((nx.coerceIn(0f, 1f) * dm.widthPixels).coerceIn(0f, dm.widthPixels - 1f),
            (ny.coerceIn(0f, 1f) * dm.heightPixels).coerceIn(0f, dm.heightPixels - 1f))
        svc.gesture(path, ms)
    }

    private fun segment(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) {
        val svc = ControlAccessibilityService.instance ?: return
        val dm = metrics()
        val path = Path()
        path.moveTo((x1.coerceIn(0f, 1f) * dm.widthPixels).coerceIn(0f, dm.widthPixels - 1f),
            (y1.coerceIn(0f, 1f) * dm.heightPixels).coerceIn(0f, dm.heightPixels - 1f))
        path.lineTo((x2.coerceIn(0f, 1f) * dm.widthPixels).coerceIn(0f, dm.widthPixels - 1f),
            (y2.coerceIn(0f, 1f) * dm.heightPixels).coerceIn(0f, dm.heightPixels - 1f))
        svc.gesture(path, ms)
    }

    fun injectTap(nx: Float, ny: Float, ms: Long): Boolean {
        if (ControlAccessibilityService.instance == null) return false
        tapAt(nx, ny, ms)
        return true
    }

    fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        if (ControlAccessibilityService.instance == null) return false
        segment(x1, y1, x2, y2, ms)
        return true
    }

    fun global(action: String): Boolean {
        val svc = ControlAccessibilityService.instance ?: return false
        return when (action) {
            "back" -> svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            "recents" -> svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
            "notifications" -> svc.global(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            else -> false
        }
    }

    fun typeText(text: String): Boolean {
        val svc = ControlAccessibilityService.instance ?: return false
        return svc.typeText(text)
    }

    fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val w = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "lege:wake"
            )
            w.acquire(3000L)
        } catch (e: Exception) {
        }
    }

    fun setBlank(on: Boolean) {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (on) {
            if (overlay != null) return
            if (!Settings.canDrawOverlays(this)) return
            val v = View(this)
            v.setBackgroundColor(Color.BLACK)
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_SECURE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            val type = if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type, flags, PixelFormat.TRANSLUCENT
            )
            lp.screenBrightness = 0.01f
            try {
                wm.addView(v, lp)
                overlay = v
                blankOn = true
            } catch (e: Exception) {
                blankOn = false
            }
        } else {
            overlay?.let {
                try {
                    wm.removeView(it)
                } catch (e: Exception) {
                }
            }
            overlay = null
            blankOn = false
        }
    }

    private fun keepScreenOn() {
        if (Settings.canDrawOverlays(this)) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = View(this)
            v.setBackgroundColor(Color.TRANSPARENT)
            val type = if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type, flags, PixelFormat.TRANSLUCENT
            )
            try {
                wm.addView(v, lp)
                keepOn = v
                return
            } catch (e: Exception) {
            }
        }
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val w = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "lege:screen")
            w.setReferenceCounted(false)
            w.acquire()
            dimLock = w
        } catch (e: Exception) {
        }
    }

    private fun keepAwake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lege:mirror")
            w.setReferenceCounted(false)
            w.acquire()
            wakeLock = w
        } catch (e: Exception) {
        }
    }

    private fun watchRotation() {
        val dmr = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dmr.registerDisplayListener(object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val m = metrics()
                if (m.widthPixels != lastWidth) {
                    lastWidth = m.widthPixels
                    if (projection != null) buildDisplay()
                }
            }
        }, main)
    }

    private fun startServer() {
        if (server != null) return
        val s = HttpServer(PORT, this)
        server = s
        Thread({
            try {
                s.start()
            } catch (e: Exception) {
            }
        }, "http").start()
    }

    private fun localIp(): String {
        try {
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                    }
                }
            }
            for (nif in NetworkInterface.getNetworkInterfaces()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) return addr.hostAddress ?: ""
                }
            }
        } catch (e: Exception) {
        }
        return "127.0.0.1"
    }

    override fun onDestroy() {
        for (c in clients) {
            try {
                c.open = false
            } catch (e: Exception) {
            }
        }
        clients.clear()
        try {
            server?.stop()
        } catch (e: Exception) {
        }
        server = null
        setBlank(false)
        keepOn?.let {
            try {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it)
            } catch (e: Exception) {
            }
        }
        keepOn = null
        try {
            dimLock?.release()
        } catch (e: Exception) {
        }
        dimLock = null
        releaseDisplay()
        try {
            projection?.stop()
        } catch (e: Exception) {
        }
        projection = null
        try {
            wakeLock?.release()
        } catch (e: Exception) {
        }
        wakeLock = null
        if (instance === this) instance = null
        super.onDestroy()
    }
}
