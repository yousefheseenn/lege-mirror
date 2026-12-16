package com.lege.mirror

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var root: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var urlView: TextView
    private lateinit var blankBtn: Button
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
        }

        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(22), dp(34), dp(22), dp(34))
        root.setBackgroundColor(Color.parseColor("#0b0b0f"))

        root.addView(label("شاشة التلفون", 26f, "#ffffff"))
        root.addView(label("التلفون بيبعت شاشته للتابلت على نفس الواي فاي. اعمل الخطوات بالترتيب.", 15f, "#9a9aac"))

        addAction("١) فعّل التحكم", "السماح للتطبيق إنه يدوس و يكتب على الشاشة بدالك") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        addAction("٢) سماح الرسم فوق التطبيقات", "محتاجينه لوضع الشاشة السودا بس") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
        }

        addAction("٣) ابدأ العرض", "هيسألك تسمح بالتصوير: دوس «ابدأ الآن»") {
            startProjection()
        }

        addAction("٤) وقف", "يقفل العرض و السيرفر") {
            stopService(Intent(this, ScreenService::class.java))
            ui.postDelayed({ refresh() }, 600)
        }

        blankBtn = addAction("وضع الشاشة السودا: مقفول", "الشاشة تبقى سودا على التلفون و التابلت يشتغل عادي") {
            val svc = ScreenService.instance
            if (svc == null) {
                toast("شغّل العرض الأول")
            } else if (!Settings.canDrawOverlays(this)) {
                toast("لسه محتاج إذن «الرسم فوق التطبيقات»")
            } else {
                svc.setBlank(!svc.blankOn)
                refresh()
            }
        }

        statusView = label("", 16f, "#d8d8e4")
        statusView.setPadding(0, dp(24), 0, dp(8))
        root.addView(statusView)

        urlView = label("", 17f, "#7fb0ff")
        urlView.setPadding(0, dp(6), 0, dp(6))
        root.addView(urlView)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun label(text: String, size: Float, color: String): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(Color.parseColor(color))
        t.setPadding(0, dp(6), 0, dp(6))
        return t
    }

    private fun addAction(label: String, hint: String, run: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 17f
        b.isAllCaps = false
        b.setOnClickListener { run() }
        val h = TextView(this)
        h.text = hint
        h.textSize = 13f
        h.setTextColor(Color.parseColor("#7a7a8c"))
        h.setPadding(dp(6), dp(2), dp(6), dp(10))
        root.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(h)
        return b
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun startProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), 1001)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            val i = Intent(this, ScreenService::class.java)
            i.putExtra(ScreenService.EXTRA_CODE, resultCode)
            i.putExtra(ScreenService.EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            ui.postDelayed({ refresh() }, 1500)
        }
    }

    private fun refresh() {
        val a11y = ControlAccessibilityService.instance != null
        val svc = ScreenService.instance
        val overlay = Settings.canDrawOverlays(this)
        statusView.text = (if (a11y) "✅ التحكم شغال\n" else "❌ التحكم لسه مقفول\n") +
                (if (overlay) "✅ إذن الرسم فوق التطبيقات\n" else "❌ إذن الرسم فوق التطبيقات لسه\n") +
                (if (svc != null) "✅ العرض شغال\n" else "❌ العرض واقف\n")
        if (svc != null) {
            urlView.text = "افتح العنوان ده على التابلت:\n" + svc.url + "\n\nالرقم السري: " + svc.pin
            blankBtn.text = if (svc.blankOn) "وضع الشاشة السودا: شغال" else "وضع الشاشة السودا: مقفول"
        } else {
            urlView.text = "لسه مش شغال. دوس ٣."
        }
    }
}
