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
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface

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

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var server: HttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var overlay: View? = null
    private var keepOn: View? = null
    private var dimLock: PowerManager.WakeLock? = null
    private var width = 0
    private var height = 0
    private var lastWidth = -1
    private var lastFrameAt = 0L

    private val main = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var bg: Handler? = null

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
        width = (dm.widthPixels * scale).toInt().let { if (it % 2 == 1) it + 1 else it }
        height = (dm.heightPixels * scale).toInt().let { if (it % 2 == 1) it + 1 else it }
        val h = bg ?: return
        h.post {
            try {
                reader?.close()
                virtualDisplay?.release()
            } catch (e: Exception) {
            }
            val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            r.setOnImageAvailableListener({ rd -> onImage(rd) }, h)
            reader = r
            virtualDisplay = projection?.createVirtualDisplay(
                "lege-mirror", width, height, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, h
            )
        }
    }

    private fun onImage(rd: ImageReader) {
        val now = SystemClock.uptimeMillis()
        val img = rd.acquireLatestImage() ?: return
        try {
            if (now - lastFrameAt < 90) return
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val padding = rowStride - pixelStride * width
            val bmp = Bitmap.createBitmap(width + padding / pixelStride, height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = if (padding == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, width, height)
            val out = ByteArrayOutputStream()
            cropped.compress(Bitmap.CompressFormat.JPEG, 55, out)
            frame = out.toByteArray()
            lastFrameAt = now
            if (cropped !== bmp) cropped.recycle()
            bmp.recycle()
        } catch (e: Exception) {
        } finally {
            img.close()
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

    fun injectTap(nx: Float, ny: Float, ms: Long): Boolean {
        val svc = ControlAccessibilityService.instance ?: return false
        val dm = metrics()
        val x = nx.coerceIn(0f, 1f) * dm.widthPixels
        val y = ny.coerceIn(0f, 1f) * dm.heightPixels
        val path = Path()
        path.moveTo(x.coerceIn(0f, dm.widthPixels - 1f), y.coerceIn(0f, dm.heightPixels - 1f))
        return svc.gesture(path, 0L, ms.coerceIn(40L, 3000L))
    }

    fun injectSwipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val svc = ControlAccessibilityService.instance ?: return false
        val dm = metrics()
        val path = Path()
        path.moveTo((x1.coerceIn(0f, 1f) * dm.widthPixels).coerceIn(0f, dm.widthPixels - 1f),
            (y1.coerceIn(0f, 1f) * dm.heightPixels).coerceIn(0f, dm.heightPixels - 1f))
        path.lineTo((x2.coerceIn(0f, 1f) * dm.widthPixels).coerceIn(0f, dm.widthPixels - 1f),
            (y2.coerceIn(0f, 1f) * dm.heightPixels).coerceIn(0f, dm.heightPixels - 1f))
        return svc.gesture(path, 0L, ms.coerceIn(80L, 3000L))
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
        try {
            virtualDisplay?.release()
            reader?.close()
            projection?.stop()
        } catch (e: Exception) {
        }
        virtualDisplay = null
        reader = null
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
