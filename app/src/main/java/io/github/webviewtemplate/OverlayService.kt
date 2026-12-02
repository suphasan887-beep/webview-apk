package io.github.webviewtemplate

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * ตัวละครลอยบนหน้าจอ (overlay) — ทำงานเป็น foreground service จึงยังอยู่ต่อแม้ออกจากแอปหรือสลับไปแอปอื่น
 *
 * หน้าต่างลอยเป็น WebView ที่เปิดหน้าล็อบบี้หน้าเดิมในโหมด overlay (#at=<token>&ovl=1)
 * หน้าเว็บจะแสดงเฉพาะตัวเล็ก ส่วนตำแหน่งหน้าต่างและการลากนิ้วจัดการที่ฝั่งนี้
 */
class OverlayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var density = 1f

    // สถานะการลาก (หน่วย px ของหน้าจอ)
    private var dragging = false
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var lastT = 0L
    private var movedPx = 0f

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopOverlay()
            return START_NOT_STICKY
        }
        // ต้องเรียกภายใน 5 วินาทีหลัง startForegroundService
        startInForeground()
        val payload = runCatching { JSONObject(intent?.getStringExtra(EXTRA_PAYLOAD) ?: "{}") }
            .getOrDefault(JSONObject())
        payload.remove("token")
        payload.remove("page")
        if (web == null) {
            val page = intent?.getStringExtra(EXTRA_PAGE)
            val token = intent?.getStringExtra(EXTRA_TOKEN)
            if (page.isNullOrEmpty() || token.isNullOrEmpty() || !createOverlay(page, token, payload)) {
                stopOverlay()
                return START_NOT_STICKY
            }
        } else {
            // เปิดอยู่แล้ว: ส่งแค่ค่าที่เปลี่ยน (เช่น ขนาด) ไปให้หน้าเว็บ
            js("window.__ovl&&__ovl.update($payload)")
        }
        running = true
        return START_NOT_STICKY
    }

    // ---------- foreground notification ----------
    private fun startInForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "ตัวละครบนหน้าจอ", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(applicationInfo.icon)
            .setContentTitle("ตัวละครกำลังอยู่บนหน้าจอ")
            .setContentText("แตะเพื่อกลับไปที่แอป")
            .setContentIntent(open)
            .addAction(0, "เก็บตัวละคร", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // ---------- overlay window ----------
    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createOverlay(page: String, token: String, payload: JSONObject): Boolean {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        density = resources.displayMetrics.density
        val size = payload.optDouble("size", 88.0).coerceIn(30.0, 400.0)
        // ขนาดเริ่มต้นแบบประมาณ หน้าเว็บจะเรียก layout() ปรับให้พอดีทันทีที่โหลดตัวละครเสร็จ
        val wPx = (size * 1.6 * density).toInt()
        val hPx = (size * 2.4 * density).toInt()
        val (sw, sh) = screenPx()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            wPx, hPx, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (40 * density).toInt().coerceIn(0, (sw - wPx).coerceAtLeast(0))
            y = (sh * 0.55f).toInt().coerceIn(0, (sh - hPx).coerceAtLeast(0))
        }
        lp = params

        val v = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(OverlayBridge(), "AndroidOverlay")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    Log.w(TAG, "Overlay WebView renderer gone")
                    main.post { stopOverlay() }
                    return true
                }
            }
            setOnTouchListener { _, e -> onOverlayTouch(e); true }
        }
        web = v

        return try {
            wm.addView(v, params)
            val url = Uri.parse(page).buildUpon()
                .encodedFragment("at=" + Uri.encode(token) + "&ovl=1")
                .build().toString()
            v.loadUrl(url)
            true
        } catch (e: Exception) {
            // ไม่มีสิทธิ์ overlay หรือเพิ่มหน้าต่างไม่ได้
            Log.e(TAG, "Cannot add overlay window", e)
            web = null
            v.destroy()
            false
        }
    }

    /** ลากตัวละคร: ฝั่งนี้ขยับหน้าต่างตามนิ้ว แล้วบอกหน้าเว็บให้ทำท่าทางห้อย/แกว่งตามแรงลาก */
    private fun onOverlayTouch(e: MotionEvent) {
        val params = lp ?: return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                lastRawX = e.rawX
                lastRawY = e.rawY
                lastT = e.eventTime
                movedPx = 0f
                js("window.__ovl&&__ovl.down(${f(e.x / density)},${f(e.y / density)})")
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return
                val dx = e.rawX - lastRawX
                val dy = e.rawY - lastRawY
                val dt = ((e.eventTime - lastT).coerceAtLeast(8L)) / 1000f
                lastRawX = e.rawX
                lastRawY = e.rawY
                lastT = e.eventTime
                movedPx += abs(dx) + abs(dy)
                moveWindow(params.x + dx, params.y + dy)
                js(
                    "window.__ovl&&__ovl.pull(${f(dx / density / dt)},${f(dy / density / dt)}," +
                        "${f(params.x / density)},${f(params.y / density)})"
                )
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return
                dragging = false
                val tap = e.actionMasked == MotionEvent.ACTION_UP && movedPx / density < 8f
                js(
                    "window.__ovl&&__ovl.up($tap,${f(params.x / density)},${f(params.y / density)})"
                )
            }
        }
    }

    private fun moveWindow(xPx: Float, yPx: Float) {
        val v = web ?: return
        val params = lp ?: return
        val (sw, sh) = screenPx()
        params.x = xPx.toInt().coerceIn(0, (sw - params.width).coerceAtLeast(0))
        params.y = yPx.toInt().coerceIn(0, (sh - params.height).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(v, params) }
    }

    private fun resizeWindow(wCss: Double, hCss: Double) {
        val v = web ?: return
        val params = lp ?: return
        params.width = (wCss * density).toInt().coerceAtLeast(1)
        params.height = (hCss * density).toInt().coerceAtLeast(1)
        val (sw, sh) = screenPx()
        params.x = params.x.coerceIn(0, (sw - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (sh - params.height).coerceAtLeast(0))
        runCatching { wm.updateViewLayout(v, params) }
    }

    private fun screenPx(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // หมุนจอ: บอกหน้าเว็บถึงขนาดจอใหม่ และดึงหน้าต่างกลับเข้ามาในจอ
        main.post {
            val (sw, sh) = screenPx()
            js("window.__ovl&&__ovl.screen(${f(sw / density)},${f(sh / density)})")
            lp?.let { moveWindow(it.x.toFloat(), it.y.toFloat()) }
        }
    }

    private fun js(code: String) {
        web?.evaluateJavascript(code, null)
    }

    private fun f(v: Float): String = String.format(Locale.US, "%.2f", v)

    /** ฟังก์ชันที่หน้าเว็บ (โหมด overlay) เรียกได้ผ่าน AndroidOverlay.xxx — ทำงานบน background thread */
    inner class OverlayBridge {
        @JavascriptInterface
        fun info(): String {
            val (sw, sh) = screenPx()
            val p = lp
            return JSONObject()
                .put("sw", sw / density.toDouble())
                .put("sh", sh / density.toDouble())
                .put("x", (p?.x ?: 0) / density.toDouble())
                .put("y", (p?.y ?: 0) / density.toDouble())
                .toString()
        }

        @JavascriptInterface
        fun layout(wCss: Double, hCss: Double) {
            main.post { resizeWindow(wCss, hCss) }
        }

        @JavascriptInterface
        fun moveTo(xCss: Double, yCss: Double) {
            main.post { if (!dragging) moveWindow((xCss * density).toFloat(), (yCss * density).toFloat()) }
        }
    }

    // ---------- stop ----------
    private fun stopOverlay() {
        removeOverlay()
        running = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun removeOverlay() {
        val v = web ?: return
        web = null
        runCatching { wm.removeView(v) }
        v.destroy()
    }

    override fun onDestroy() {
        removeOverlay()
        running = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OverlayService"
        private const val CHANNEL_ID = "character_overlay"
        private const val NOTIF_ID = 4101
        const val ACTION_START = "io.github.webviewtemplate.overlay.START"
        const val ACTION_STOP = "io.github.webviewtemplate.overlay.STOP"
        private const val EXTRA_PAGE = "page"
        private const val EXTRA_TOKEN = "token"
        private const val EXTRA_PAYLOAD = "payload"

        /** true ระหว่างที่ตัวละครลอยอยู่ (MainActivity ใช้เช็คสถานะ) */
        @Volatile
        var running = false

        fun startIntent(ctx: Context, page: String, token: String, payload: String): Intent =
            Intent(ctx, OverlayService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_PAGE, page)
                .putExtra(EXTRA_TOKEN, token)
                .putExtra(EXTRA_PAYLOAD, payload)
    }
}
