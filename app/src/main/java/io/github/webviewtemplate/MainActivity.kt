package io.github.webviewtemplate

import android.Manifest
import android.annotation.SuppressLint
import android.media.MediaScannerConnection
import android.os.Message
import android.provider.OpenableColumns
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.Toast
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.util.Log
import android.view.WindowManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import androidx.core.graphics.toColorInt
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONObject

@SuppressLint("IntentReset", "QueryPermissionsNeeded")
class MainActivity : AppCompatActivity() {
    private data class PendingWebPermissionRequest(
        val request: PermissionRequest,
        val resources: Array<String>
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false

            other as PendingWebPermissionRequest

            if (request != other.request) return false
            if (!resources.contentEquals(other.resources)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = request.hashCode()
            result = 31 * result + resources.contentHashCode()
            return result
        }
    }

    private lateinit var webView: WebView
    private lateinit var rootContainer: FrameLayout
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraCaptureUri: Uri? = null
    private var pendingCameraCaptureFile: File? = null
    private var pendingWebPermissionRequest: PendingWebPermissionRequest? = null
    private val webPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val pending = pendingWebPermissionRequest ?: return@registerForActivityResult
            pendingWebPermissionRequest = null

            val grantedResources = pending.resources.filter { resource ->
                when (resource) {
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                            PackageManager.PERMISSION_GRANTED
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                        checkSelfPermission(Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                    else -> false
                }
            }.toTypedArray()

            Log.d(
                TAG,
                "Runtime permission result. requestedResources=${pending.resources.contentToString()} " +
                    "grantedResources=${grantedResources.contentToString()}"
            )
            if (grantedResources.isNotEmpty()) {
                pending.request.grant(pending.resources)
            } else {
                pending.request.deny()
            }
        }
    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.d(TAG, "Local network permission result. granted=$granted")
            // Requests made before the grant were blocked; reload so the page can retry them.
            if (granted) {
                webView.reload()
            }
        }
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback ?: return@registerForActivityResult
            val cameraUri = pendingCameraCaptureUri
            val uris = when {
                result.resultCode != RESULT_OK -> null
                cameraUri != null &&
                    result.data?.data == null &&
                    result.data?.clipData == null -> arrayOf(cameraUri)
                else -> WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            }
            fileChooserCallback = null
            clearPendingCameraCapture(deleteFile = result.resultCode != RESULT_OK)
            if (uris == null) {
                callback.onReceiveValue(null)
            } else {
                // คัดลอกไฟล์ที่เลือกมาไว้ในแอปก่อน ให้หน้าเว็บได้ไฟล์ที่มีชื่อ/นามสกุลจริง ไม่ติดปัญหา URI ของตัวเลือกรูป
                thread {
                    val copied = uris.map { copyPickedToCache(it) }.toTypedArray()
                    runOnUiThread { callback.onReceiveValue(copied) }
                }
            }
        }

    // ===== Overlay (ตัวละครลอยบนหน้าจอ/แอปอื่น) =====
    private var pendingOverlayJson: String? = null
    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val json = pendingOverlayJson
            pendingOverlayJson = null
            if (Settings.canDrawOverlays(this)) {
                if (json != null) startOverlay(json)
            } else {
                toast("ยังไม่ได้อนุญาต \"แสดงทับแอปอื่น\" ตัวละครจึงยังลงจอไม่ได้")
                notifyOverlayDenied()
            }
        }
    // Android 13+: ต้องขอสิทธิ์แจ้งเตือน เพราะ foreground service ต้องแสดงการแจ้งเตือน
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    // Android 9 ลงไป: ต้องขอสิทธิ์เขียนไฟล์ก่อนจึงจะบันทึกลง Downloads ได้
    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            toast(if (granted) "อนุญาตแล้ว กรุณากดบันทึก/ดาวน์โหลดอีกครั้ง" else "ต้องอนุญาตการเข้าถึงที่เก็บข้อมูลจึงจะบันทึกไฟล์ได้")
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        setContentView(R.layout.activity_main)
        // เต็มจอ: ซ่อนแถบสถานะ/แถบนำทาง (ปัดจากขอบจอเพื่อเรียกชั่วคราว) และให้เนื้อหาขยายเข้าไปใต้รอยบากกล้อง
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        enterImmersive()
        if (savedInstanceState == null) File(cacheDir, "picked").deleteRecursively()

        rootContainer = findViewById(R.id.root_container)
        webView = findViewById(R.id.webview)
        val initialLeft = rootContainer.paddingLeft
        val initialTop = rootContainer.paddingTop
        val initialRight = rootContainer.paddingRight
        val initialBottom = rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                initialLeft + systemBars.left,
                initialTop + systemBars.top,
                initialRight + systemBars.right,
                initialBottom + systemBars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        webView.settings.allowFileAccess = true
        webView.settings.allowContentAccess = true
        webView.settings.javaScriptCanOpenWindowsAutomatically = true
        webView.settings.setSupportMultipleWindows(true)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        // Lets the web page call Android.copy(...) / Android.saveBase64(...)
        webView.addJavascriptInterface(AppBridge(), "Android")
        // Without a DownloadListener a WebView ignores every download link.
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownload(url, userAgent, contentDisposition, mimeType)
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    Log.d(
                        TAG,
                        "Console[${consoleMessage.messageLevel()}] " +
                            "${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} " +
                            consoleMessage.message()
                    )
                }
                return super.onConsoleMessage(consoleMessage)
            }

            // ลิงก์ target=_blank / window.open เดิมไม่ทำอะไรเลย ตอนนี้ส่งต่อให้ดาวน์โหลดหรือเปิดในหน้าเดิม
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(this@MainActivity)
                popup.settings.javaScriptEnabled = true
                popup.settings.domStorageEnabled = true
                popup.setDownloadListener { url, ua, cd, mime, _ ->
                    handleDownload(url, ua, cd, mime)
                    popup.post { popup.destroy() }
                }
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        val u = r.url.toString()
                        when {
                            u.startsWith("blob:") || u.startsWith("data:") -> handleDownload(u, null, null, null)
                            isOAuthUrl(r.url) -> openExternalUrl(r.url) // ล็อกอิน Google/Supabase เปิดนอกแอป
                            u.startsWith("http://") || u.startsWith("https://") -> webView.loadUrl(u)
                            else -> openExternalUrl(r.url)
                        }
                        popup.post { popup.destroy() }
                        return true
                    }
                }
                transport.webView = popup
                resultMsg?.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) {
                    return
                }
                runOnUiThread {
                    Log.d(
                        TAG,
                        "onPermissionRequest origin=${request.origin} resources=${request.resources.contentToString()}"
                    )
                    val requestedResources = request.resources.filter {
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                    }.toTypedArray()
                    if (requestedResources.isEmpty()) {
                        Log.d(TAG, "Deny permission request: no supported resources")
                        request.deny()
                        return@runOnUiThread
                    }

                    val missingPermissions = mutableSetOf<String>()
                    if (
                        requestedResources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) &&
                        checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                            PackageManager.PERMISSION_GRANTED
                    ) {
                        missingPermissions += Manifest.permission.RECORD_AUDIO
                    }
                    if (
                        requestedResources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
                        checkSelfPermission(Manifest.permission.CAMERA) !=
                            PackageManager.PERMISSION_GRANTED
                    ) {
                        missingPermissions += Manifest.permission.CAMERA
                    }

                    if (missingPermissions.isEmpty()) {
                        Log.d(TAG, "Grant web permission directly for resources=${requestedResources.contentToString()}")
                        request.grant(requestedResources)
                    } else {
                        pendingWebPermissionRequest?.request?.deny()
                        pendingWebPermissionRequest =
                            PendingWebPermissionRequest(request, requestedResources)
                        Log.d(
                            TAG,
                            "Request runtime permissions for ${missingPermissions.toTypedArray().contentToString()}"
                        )
                        webPermissionLauncher.launch(missingPermissions.toTypedArray())
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                Log.d(
                    TAG,
                    "onPermissionRequestCanceled origin=${request?.origin} resources=${request?.resources?.contentToString()}"
                )
                super.onPermissionRequestCanceled(request)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) {
                    return false
                }
                Log.d(
                    TAG,
                    "onShowFileChooser called accept=${fileChooserParams?.acceptTypes?.contentToString()}"
                )
                fileChooserCallback?.onReceiveValue(null)
                clearPendingCameraCapture(deleteFile = true)
                fileChooserCallback = filePathCallback

                // ลองเปิดตัวเลือกไฟล์ทีละแบบ ถ้าแบบแรกเปิดไม่ได้ (เช่นเครื่องไม่มีแอปรองรับ) ก็ถอยไปแบบถัดไป
                for (candidate in buildFileChooserIntents(fileChooserParams)) {
                    val launched = runCatching {
                        fileChooserLauncher.launch(candidate)
                        true
                    }.getOrElse {
                        Log.w(TAG, "File chooser candidate failed: ${candidate.action}", it)
                        false
                    }
                    if (launched) return true
                }
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = null
                clearPendingCameraCapture(deleteFile = true)
                return false
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                injectDownloadBridge(view)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                syncTopInsetColorWithPage(view)
                injectClipboardBridge(view)
                injectDownloadBridge(view)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                if (isOAuthUrl(request.url)) return openExternalUrl(request.url) // ล็อกอิน Google/Supabase เปิดนอกแอป
                return when (request.url.scheme?.lowercase(Locale.ROOT)) {
                    null, "http", "https", "file", "about", "javascript", "data", "blob", "content" -> false
                    else -> openExternalUrl(request.url) // tel: mailto: geo: ฯลฯ
                }
            }
        }

        // เปิดจากลิงก์ lobbygame://auth (กลับมาจากล็อกอิน Google ในเบราว์เซอร์) ให้ส่ง code เข้าหน้าเกม
        webView.loadUrl((if (savedInstanceState == null) authReturnUrl(intent) else null) ?: HOME_URL)
        // A recreated activity may already have a request in flight; its result is redelivered.
        if (savedInstanceState == null) {
            requestLocalNetworkPermissionIfNeeded()
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        )
    }

    private fun enterImmersive() {
        val c = WindowInsetsControllerCompat(window, window.decorView)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    override fun onDestroy() {
        pendingWebPermissionRequest?.request?.deny()
        pendingWebPermissionRequest = null
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        clearPendingCameraCapture(deleteFile = true)
        saves.values.forEach { runCatching { it.out.close() }; it.file.delete() }
        saves.clear()
        webView.destroy()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        authReturnUrl(intent)?.let { webView.loadUrl(it) }
    }

    /** ลิงก์ที่ Supabase ส่งกลับมา เช่น lobbygame://auth?code=... → โหลดหน้าเกมพร้อม code (ตัว verifier เก็บอยู่ใน WebView อยู่แล้ว) */
    private fun authReturnUrl(i: Intent?): String? {
        val d = i?.data ?: return null
        if (d.scheme != AUTH_SCHEME) return null
        val b = Uri.parse(HOME_URL).buildUpon()
        d.getQueryParameter("code")?.let { b.appendQueryParameter("code", it) }
        (d.getQueryParameter("error_description") ?: d.getQueryParameter("error"))
            ?.let { b.appendQueryParameter("error_description", it) }
        return b.build().toString()
    }

    /** หน้าล็อกอินของ Google หรือ Supabase OAuth ต้องเปิดนอกแอป (Google ไม่ให้ล็อกอินใน WebView) */
    private fun isOAuthUrl(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host == "accounts.google.com" || uri.path?.startsWith("/auth/v1/authorize") == true
    }

    override fun onResume() {
        super.onResume()
        // ผู้ใช้อาจกด "เก็บตัวละคร" จากการแจ้งเตือน หรือเปิดแอปใหม่ขณะที่ตัวละครยังลอยอยู่
        webView.evaluateJavascript(
            "window.onOverlayState&&window.onOverlayState(${OverlayService.running})",
            null
        )
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        super.onStop()
    }

    private fun notifyOverlayDenied() {
        runOnUiThread {
            webView.evaluateJavascript("window.onOverlayDenied&&window.onOverlayDenied()", null)
        }
    }

    /** หน้าเว็บเรียก Android.setOverlay(json) ตอนกดปล่อย/เก็บตัวละคร หรือเปลี่ยนขนาด */
    private fun handleSetOverlay(json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        if (!o.optBoolean("show", false)) {
            if (OverlayService.running) stopService(Intent(this, OverlayService::class.java))
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            // ยังไม่มีสิทธิ์ "แสดงทับแอปอื่น" → พาไปหน้าตั้งค่าของแอปนี้ แล้วค่อยเริ่มต่อเมื่อกลับมา
            pendingOverlayJson = json
            toast("กรุณาเปิด \"แสดงทับแอปอื่น\" ให้แอปนี้ แล้วกดย้อนกลับ")
            runCatching {
                overlayPermissionLauncher.launch(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }.onFailure {
                Log.e(TAG, "Cannot open overlay permission screen", it)
                pendingOverlayJson = null
                notifyOverlayDenied()
            }
            return
        }
        startOverlay(json)
    }

    private fun startOverlay(json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        val page = o.optString("page")
        val token = o.optString("token")
        val pageUri = Uri.parse(page)
        val mainHost = Uri.parse(webView.url ?: "").host
        // รับเฉพาะหน้าที่อยู่โดเมนเดียวกับหน้าที่กำลังเปิดอยู่ในแอป
        val valid = token.isNotEmpty() && mainHost != null && pageUri.host == mainHost &&
            (pageUri.scheme == "https" || pageUri.scheme == "http")
        if (!valid) {
            toast("เปิดตัวละครบนหน้าจอไม่สำเร็จ")
            notifyOverlayDenied()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        runCatching {
            ContextCompat.startForegroundService(
                this,
                OverlayService.startIntent(this, page, token, json)
            )
        }.onFailure {
            Log.e(TAG, "Cannot start overlay service", it)
            toast("เปิดตัวละครบนหน้าจอไม่สำเร็จ")
            notifyOverlayDenied()
        }
    }

    /**
     * Android 17 blocks local network traffic for apps targeting SDK 37 unless
     * ACCESS_LOCAL_NETWORK is granted. WebView traffic inherits the app's permission
     * state and offers no PermissionRequest resource for it, so the app asks up front.
     * Removing the permission from the manifest opts out of the request.
     */
    private fun requestLocalNetworkPermissionIfNeeded() {
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.CINNAMON_BUN ||
            !isPermissionDeclared(Manifest.permission.ACCESS_LOCAL_NETWORK) ||
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        Log.d(TAG, "Request runtime permission for ${Manifest.permission.ACCESS_LOCAL_NETWORK}")
        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun isPermissionDeclared(permission: String): Boolean {
        val packageInfo = packageManager.getPackageInfo(
            packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
        )
        return packageInfo.requestedPermissions?.contains(permission) == true
    }

    /** สร้างตัวเลือกไฟล์เรียงตามลำดับความเหมาะสม ตัวแรกที่เปิดได้จะถูกใช้ */
    private fun buildFileChooserIntents(params: WebChromeClient.FileChooserParams?): Sequence<Intent> = sequence {
        val types = parseAcceptTypes(params)
        val multiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val imagesOnly = types.isNotEmpty() && types.all { isImageType(it) }

        if (imagesOnly) {
            val mimes = types.mapNotNull { mimeOf(it) }.distinct()
            // ถ้าหน้าเว็บสั่งถ่ายรูป (capture) ให้เปิดกล้องก่อน
            if (params?.isCaptureEnabled == true) createCameraCaptureIntent()?.let { yield(it) }
            val anyImage = mimes.isEmpty() || mimes.all { it == "image/*" }
            // 2) ตัวเลือกไฟล์ของระบบ จำกัดเฉพาะรูป (เปิดได้ทุกเครื่อง ไม่พึ่งแอปแกลเลอรี)
            yield(Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                if (anyImage) {
                    type = "image/*"
                } else {
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
                }
                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            })
            // 1) Photo Picker (Android 13+) — รูปอย่างเดียว ไม่เอาวิดีโอ
            //    (svg/ico/tiff ไม่อยู่ในแกลเลอรี จึงข้ามไปใช้ตัวเลือกไฟล์แทน)
            val notInGallery = types.any { it.contains("svg") || it.contains("ico") || it.contains("tif") }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notInGallery) {
                yield(Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                    type = "image/*"
                    if (multiple) putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit())
                })
            }
            // 3) แกลเลอรีแบบเก่า
            yield(Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply {
                type = "image/*"
                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            })
        } else {
            // ไม่จำกัดชนิดไฟล์ เพราะ params.createIntent() จะกรองตามนามสกุลที่ระบบรู้จัก
            // ทำให้ไฟล์บางชนิด (เช่น .glb .fbx .vrm .zip) กดเลือกไม่ได้
            val baseIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            val supportsImage = types.isEmpty() || types.any { it == "*/*" || isImageType(it) }
            val extraIntents = mutableListOf<Intent>()
            if (supportsImage) {
                createGalleryIntent()?.let { extraIntents += it }
                createCameraCaptureIntent()?.let { extraIntents += it }
            }
            yield(Intent(Intent.ACTION_CHOOSER).apply {
                putExtra(Intent.EXTRA_INTENT, baseIntent)
                putExtra(Intent.EXTRA_TITLE, "Select source")
                if (extraIntents.isNotEmpty()) {
                    putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
                }
            })
        }
        // ทางสุดท้าย: เลือกไฟล์อะไรก็ได้
        yield(Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        })
    }

    // ไม่ใช้ resolveActivity ตรวจก่อน เพราะ Android 11+ มักตอบ null แม้มีแอปรองรับ (package visibility)
    private fun createGalleryIntent(): Intent? =
        Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI).apply { type = "image/*" }

    private fun createCameraCaptureIntent(): Intent? {
        // ถ้าแอปประกาศสิทธิ์ CAMERA ไว้แต่ผู้ใช้ยังไม่อนุญาต การเปิดกล้องจะ SecurityException จึงข้ามตัวเลือกกล้อง
        if (isCameraDeclared() &&
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val captureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        val photoDir = File(cacheDir, "captured").apply { mkdirs() }
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val photoFile = File(photoDir, "IMG_${timestamp}.jpg")
        val authority = "${packageName}.fileprovider"
        val photoUri = runCatching { FileProvider.getUriForFile(this, authority, photoFile) }
            .getOrNull() ?: return null

        pendingCameraCaptureFile = photoFile
        pendingCameraCaptureUri = photoUri

        captureIntent.putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
        captureIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        return captureIntent
    }

    @Suppress("DEPRECATION")
    private fun isCameraDeclared(): Boolean = runCatching {
        packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.contains(Manifest.permission.CAMERA) == true
    }.getOrDefault(false)

    private fun parseAcceptTypes(fileChooserParams: WebChromeClient.FileChooserParams?): List<String> {
        return fileChooserParams
            ?.acceptTypes
            ?.flatMap { it.split(",") }
            ?.map { it.trim().lowercase(Locale.ROOT) }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()
    }

    private fun clearPendingCameraCapture(deleteFile: Boolean) {
        if (deleteFile) {
            pendingCameraCaptureFile?.takeIf { it.exists() }?.delete()
        }
        pendingCameraCaptureUri = null
        pendingCameraCaptureFile = null
    }

    private fun syncTopInsetColorWithPage(view: WebView) {
        view.evaluateJavascript(PAGE_BACKGROUND_JS) { jsValue ->
            val cssColor = decodeJsonString(jsValue) ?: return@evaluateJavascript
            val color = parseCssColor(cssColor) ?: return@evaluateJavascript
            rootContainer.setBackgroundColor(color)

            val useDarkStatusBarIcons = ColorUtils.calculateLuminance(color) > 0.5
            WindowInsetsControllerCompat(window, rootContainer).isAppearanceLightStatusBars =
                useDarkStatusBarIcons
        }
    }

    private fun decodeJsonString(value: String): String? {
        return runCatching { JSONArray("[$value]").getString(0) }.getOrNull()
    }

    private fun parseCssColor(input: String): Int? {
        val value = input.trim().lowercase()
        if (value == "transparent" || value == "rgba(0, 0, 0, 0)") {
            return Color.WHITE
        }
        runCatching { value.toColorInt() }.getOrNull()?.let { return it }

        val rgbRegex =
            Regex("""rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})(?:\s*,\s*([0-9.]+))?\s*\)""")
        val match = rgbRegex.matchEntire(value) ?: return null
        val r = match.groupValues[1].toInt().coerceIn(0, 255)
        val g = match.groupValues[2].toInt().coerceIn(0, 255)
        val b = match.groupValues[3].toInt().coerceIn(0, 255)
        val alpha = match.groupValues.getOrNull(4)?.takeIf { it.isNotBlank() }?.toFloatOrNull()
        return if (alpha == null) {
            Color.rgb(r, g, b)
        } else {
            Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), r, g, b)
        }
    }

    /** Functions the web page can call as Android.xxx(...). Runs on a background thread. */
    inner class AppBridge {
        @JavascriptInterface
        fun copy(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("text", text))
                Toast.makeText(this@MainActivity, "คัดลอกแล้ว", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun openExternal(url: String) {
            runOnUiThread { openExternalUrl(Uri.parse(url)) }
        }

        @JavascriptInterface
        fun setOverlay(json: String) {
            runOnUiThread { handleSetOverlay(json) }
        }

        @JavascriptInterface
        fun isOverlayOn(): Boolean = OverlayService.running

        @JavascriptInterface
        fun hasOverlayPermission(): Boolean = Settings.canDrawOverlays(this@MainActivity)

        @JavascriptInterface
        fun saveBase64(base64: String, mime: String, baseName: String) {
            runCatching {
                saveBytes(Base64.decode(base64, Base64.DEFAULT), baseName, mime)
            }.onFailure {
                Log.e(TAG, "saveBase64 failed", it)
                toast("บันทึกไม่สำเร็จ")
            }
        }

        // ไฟล์ใหญ่: หน้าเว็บส่งมาทีละชิ้น (beginSave -> appendSave... -> endSave)
        @JavascriptInterface
        fun beginSave(name: String, mime: String): Int = runCatching {
            val id = saveSeq.incrementAndGet()
            val f = File(cacheDir, "save_$id.tmp")
            saves[id] = TempSave(f, FileOutputStream(f), name, mime)
            id
        }.getOrDefault(-1)

        @JavascriptInterface
        fun appendSave(id: Int, base64: String): Boolean = runCatching {
            saves[id]!!.out.write(Base64.decode(base64, Base64.DEFAULT))
            true
        }.getOrElse {
            Log.e(TAG, "appendSave failed", it)
            saves.remove(id)?.let { s -> runCatching { s.out.close() }; s.file.delete() }
            toast("บันทึกไม่สำเร็จ")
            false
        }

        @JavascriptInterface
        fun endSave(id: Int, ok: Boolean) {
            val s = saves.remove(id)
            if (s == null) {
                if (!ok) toast("บันทึกไม่สำเร็จ")
                return
            }
            runCatching { s.out.close() }
            try {
                if (ok) publishFile(s.file, s.name, s.mime) else toast("บันทึกไม่สำเร็จ")
            } finally {
                s.file.delete()
            }
        }
    }

    private fun toast(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
    }

    // ===== ดาวน์โหลด / บันทึกไฟล์ =====
    private class TempSave(val file: File, val out: FileOutputStream, val name: String, val mime: String)
    private val saves = ConcurrentHashMap<Int, TempSave>()
    private val saveSeq = AtomicInteger()

    private fun handleDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        if (!ensureStoragePermission()) return
        // ชื่อไฟล์จาก <a download="..."> ที่สคริปต์ในหน้าจดไว้ (WebView ไม่ส่งชื่อนี้มาให้เอง)
        runOnUiThread {
            webView.evaluateJavascript(PAGE_DL_NAME_JS) { raw ->
                val pageName = decodeJsonString(raw)?.takeIf { it.isNotBlank() }
                when {
                    url.startsWith("blob:") -> saveBlob(url, mimeType, pageName)
                    url.startsWith("data:") -> saveDataUrl(url, pageName)
                    url.startsWith("http://") || url.startsWith("https://") ->
                        downloadHttp(url, userAgent, contentDisposition, mimeType, pageName)
                    else -> toast("ไม่รองรับลิงก์ชนิดนี้")
                }
            }
        }
    }

    /** Android 9 ลงไปต้องมีสิทธิ์ WRITE_EXTERNAL_STORAGE; Android 10+ ไม่ต้อง */
    private fun ensureStoragePermission(): Boolean {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return true
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return true
        runOnUiThread { storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
        return false
    }

    private fun saveDataUrl(url: String, pageName: String?) {
        thread {
            runCatching {
                val comma = url.indexOf(',')
                require(comma > 5)
                val header = url.substring(5, comma)
                val mime = header.substringBefore(';').ifEmpty { "application/octet-stream" }
                val body = url.substring(comma + 1)
                val bytes = if (header.contains(";base64")) {
                    Base64.decode(if (body.contains('%')) Uri.decode(body) else body, Base64.DEFAULT)
                } else {
                    Uri.decode(body).toByteArray()
                }
                saveBytes(bytes, pageName ?: "", mime)
            }.onFailure {
                Log.e(TAG, "data: save failed", it)
                toast("บันทึกไม่สำเร็จ")
            }
        }
    }

    /**
     * ดาวน์โหลด http(s) เอง (แทน DownloadManager) เพื่อให้ได้ไฟล์จริงลง Downloads เสมอ
     * ส่งคุกกี้ + User-Agent + Referer ตามหน้าเว็บ และตามการ redirect เอง
     */
    private fun downloadHttp(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?, pageName: String?) {
        val referer = webView.url
        toast("กำลังดาวน์โหลด…")
        thread {
            var tmp: File? = null
            try {
                var current = url
                var conn: HttpURLConnection? = null
                for (i in 0..5) {
                    val c = URL(current).openConnection() as HttpURLConnection
                    c.instanceFollowRedirects = false
                    c.connectTimeout = 20000
                    c.readTimeout = 60000
                    if (!userAgent.isNullOrEmpty()) c.setRequestProperty("User-Agent", userAgent)
                    CookieManager.getInstance().getCookie(current)?.let { c.setRequestProperty("Cookie", it) }
                    if (!referer.isNullOrEmpty()) c.setRequestProperty("Referer", referer)
                    c.setRequestProperty("Accept", "*/*")
                    val code = c.responseCode
                    if (code in 300..399) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        if (loc == null) error("redirect without Location")
                        current = URL(URL(current), loc).toString()
                        continue
                    }
                    if (code !in 200..299) {
                        c.disconnect()
                        error("HTTP $code")
                    }
                    conn = c
                    break
                }
                val c = conn ?: error("too many redirects")
                val ctype = c.contentType?.substringBefore(';')?.trim()
                val mime = ctype?.takeIf { it.isNotEmpty() && it != "application/octet-stream" }
                    ?: mimeType ?: "application/octet-stream"
                val disposition = c.getHeaderField("Content-Disposition") ?: contentDisposition
                val name = pageName ?: URLUtil.guessFileName(current, disposition, mime)
                val f = File(cacheDir, "dl_${System.nanoTime()}.tmp")
                tmp = f
                c.inputStream.use { input -> FileOutputStream(f).use { out -> input.copyTo(out) } }
                c.disconnect()
                publishFile(f, name, mime)
            } catch (e: Exception) {
                Log.e(TAG, "Download failed", e)
                toast("ดาวน์โหลดไม่สำเร็จ")
            } finally {
                tmp?.delete()
            }
        }
    }

    /**
     * blob: อยู่ได้เฉพาะในหน้าเว็บ จึงให้หน้าเว็บส่งข้อมูลมาทีละ ~768KB
     * ใช้ blob ที่หน้าจำไว้ (window.__blobs) ก่อน เพราะหลายหน้าเรียก revokeObjectURL ทันทีหลังกดดาวน์โหลด
     */
    private fun saveBlob(url: String, mime: String?, pageName: String?) {
        val q = { t: String -> JSONObject.quote(t) }
        val js = """
            (function() {
              var url = ${q(url)}, fm = ${q(mime ?: "application/octet-stream")}, nm = (window.__dlNames && window.__dlNames[url]) || ${q(pageName ?: "")};
              function fail() { Android.endSave(-1, false); }
              function go(b) {
                var id = Android.beginSave(nm, b.type || fm);
                if (id < 0) { fail(); return; }
                var CH = 786432, pos = 0;
                (function next() {
                  if (pos >= b.size) { Android.endSave(id, true); return; }
                  var r = new FileReader();
                  r.onload = function() {
                    var d = r.result;
                    if (!Android.appendSave(id, d.substring(d.indexOf(',') + 1))) return;
                    pos += CH;
                    next();
                  };
                  r.onerror = function() { Android.endSave(id, false); };
                  r.readAsDataURL(b.slice(pos, pos + CH));
                })();
              }
              var kept = window.__blobs && window.__blobs[url];
              if (kept) { go(kept); return; }
              var x = new XMLHttpRequest();
              x.open('GET', url, true);
              x.responseType = 'blob';
              x.onload = function() { go(x.response); };
              x.onerror = fail;
              x.send();
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun saveBytes(bytes: ByteArray, baseName: String, mime: String) {
        val f = File(cacheDir, "sv_${System.nanoTime()}.tmp")
        try {
            f.writeBytes(bytes)
            publishFile(f, baseName, mime)
        } finally {
            f.delete()
        }
    }

    /** คัดลอกไฟล์ชั่วคราวเข้าโฟลเดอร์ Downloads จริง ๆ แล้วค่อยแจ้งว่าบันทึกแล้ว (ล้มเหลวจะแจ้งตามจริง) */
    private fun publishFile(file: File, rawName: String, rawMime: String) {
        if (!ensureStoragePermission()) return
        runCatching {
            val (name, mime) = finalFileName(rawName, rawMime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("insert failed")
                try {
                    val out = resolver.openOutputStream(uri) ?: error("openOutputStream null")
                    out.use { o -> file.inputStream().use { it.copyTo(o) } }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var target = File(dir, name)
                var n = 1
                while (target.exists()) {
                    val dot = name.lastIndexOf('.')
                    target = File(dir, if (dot > 0) name.substring(0, dot) + " ($n)" + name.substring(dot) else "$name ($n)")
                    n++
                }
                file.copyTo(target)
                MediaScannerConnection.scanFile(this, arrayOf(target.absolutePath), arrayOf(mime), null)
            }
            toast("บันทึกแล้ว: $name (โฟลเดอร์ Downloads)")
        }.onFailure {
            Log.e(TAG, "publishFile failed", it)
            toast("บันทึกไม่สำเร็จ")
        }
    }

    /** ทำชื่อไฟล์ให้ปลอดภัย + มีนามสกุลเสมอ + ชนิดไฟล์ตรงกับนามสกุล (ไม่งั้นบางเครื่องเปลี่ยนชื่อหรือหาไฟล์ไม่เจอ) */
    private fun finalFileName(raw: String, rawMime: String): Pair<String, String> {
        var n = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimStart('.')
        if (n.isEmpty()) n = "file_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var mime = rawMime.lowercase(Locale.ROOT).substringBefore(';').trim().ifEmpty { "application/octet-stream" }
        val ext = n.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty() && ext.length <= 8) {
            (EXTRA_MIME[ext] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext))?.let { mime = it }
        } else {
            val e = EXTRA_MIME.entries.firstOrNull { it.value == mime }?.key
                ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                ?: "bin"
            n = "$n.$e"
        }
        return n to mime
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    /** คัดลอกไฟล์ที่ผู้ใช้เลือกเข้า cache/picked/<เลข>/<ชื่อเดิม> แล้วส่งเป็นไฟล์ธรรมดาให้ WebView (ล้มเหลวจะใช้ URI เดิม) */
    private fun copyPickedToCache(uri: Uri): Uri {
        if (uri.scheme == "file") return uri
        return runCatching {
            var name = (queryDisplayName(uri) ?: "").replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            if (name.isEmpty()) name = "file_${System.currentTimeMillis()}"
            if (!name.contains('.')) {
                MimeTypeMap.getSingleton().getExtensionFromMimeType(contentResolver.getType(uri))?.let { name = "$name.$it" }
            }
            val dir = File(cacheDir, "picked/${System.nanoTime()}").apply { mkdirs() }
            val f = File(dir, name)
            val input = contentResolver.openInputStream(uri) ?: error("cannot open $uri")
            input.use { i -> FileOutputStream(f).use { o -> i.copyTo(o) } }
            Uri.fromFile(f)
        }.getOrElse {
            Log.w(TAG, "copyPickedToCache failed for $uri", it)
            uri
        }
    }

    private fun openExternalUrl(uri: Uri): Boolean {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
            .onFailure { toast("เปิดลิงก์นี้ไม่ได้") }
        return true
    }

    /** ฝังสคริปต์ให้หน้าเว็บ: จำ blob ไว้ไม่ให้ถูกลบก่อนบันทึก และจดชื่อไฟล์จาก a[download] */
    private fun injectDownloadBridge(view: WebView) {
        view.evaluateJavascript(DOWNLOAD_BRIDGE_JS, null)
    }

    /** WebView often blocks navigator.clipboard; route it to the native clipboard instead. */
    private fun injectClipboardBridge(view: WebView) {
        view.evaluateJavascript(
            """
            (function() {
              if (!window.Android || window.__clipPatched) return;
              window.__clipPatched = true;
              var api = {
                writeText: function(t) { Android.copy(String(t)); return Promise.resolve(); },
                readText: function() { return Promise.resolve(''); }
              };
              try { Object.defineProperty(navigator, 'clipboard', { value: api, configurable: true }); } catch (e) {}
            })();
            """.trimIndent(),
            null
        )
    }

    // ชนิดไฟล์รูปทุกแบบ เช่น image (ทุกชนิดย่อย) หรือนามสกุลรูป (.jpg .png .webp .gif .bmp .heic .avif .svg ...)
    private fun isImageType(t: String): Boolean =
        t.startsWith("image/") || (t.startsWith(".") && t.substring(1) in IMAGE_EXTENSIONS)

    private fun mimeOf(t: String): String? = when {
        t.contains('/') -> t
        t.startsWith(".") -> when (val e = t.substring(1)) {
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"
            "jfif", "jpe" -> "image/jpeg"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(e)
        }
        else -> null
    }

    companion object {
        private const val TAG = "WebViewTemplate"
        private const val AUTH_SCHEME = "lobbygame"
        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "jpe", "jfif", "png", "apng", "webp", "gif", "bmp",
            "heic", "heif", "avif", "svg", "tif", "tiff", "ico"
        )
        private const val HOME_URL = BuildConfig.HOME_URL
        private val EXTRA_MIME = mapOf(
            "glb" to "model/gltf-binary",
            "gltf" to "model/gltf+json",
            "vrm" to "model/gltf-binary",
            "fbx" to "application/octet-stream"
        )
        private const val PAGE_DL_NAME_JS = """
            (function(){var q=window.__dlQ||[];var now=Date.now();
              while(q.length&&now-q[0].t>15000)q.shift();
              var d=q.shift();return d?(d.n||''):'';})();
        """
        private const val DOWNLOAD_BRIDGE_JS = """
            (function(){
              if(window.__dlPatched)return; window.__dlPatched=true;
              var blobs={}, names={}, q=[]; window.__blobs=blobs; window.__dlNames=names; window.__dlQ=q;
              var oc=URL.createObjectURL, orv=URL.revokeObjectURL;
              URL.createObjectURL=function(o){var u=oc.call(URL,o);try{if(o instanceof Blob)blobs[u]=o;}catch(e){}return u;};
              URL.revokeObjectURL=function(u){setTimeout(function(){try{orv.call(URL,u);}catch(e){}delete blobs[u];delete names[u];},60000);};
              function note(a){try{
                if(!a||!a.hasAttribute||!a.hasAttribute('download'))return;
                var n=a.getAttribute('download')||'';
                if(n&&a.href&&a.href.indexOf('blob:')===0)names[a.href]=n;
                var l=q[q.length-1];
                if(l&&l.n===n&&Date.now()-l.t<80)return;
                q.push({n:n,t:Date.now()});}catch(e){}}
              var ac=HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click=function(){note(this);return ac.apply(this,arguments);};
              var ad=EventTarget.prototype.dispatchEvent;
              HTMLAnchorElement.prototype.dispatchEvent=function(e){if(e&&e.type==='click')note(this);return ad.call(this,e);};
              document.addEventListener('click',function(e){
                var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;if(a)note(a);},true);
            })();
        """
        private const val PAGE_BACKGROUND_JS = """
            (() => {
              const htmlColor = window.getComputedStyle(document.documentElement).backgroundColor;
              const bodyColor = window.getComputedStyle(document.body).backgroundColor;
              const candidates = [bodyColor, htmlColor];
              for (const color of candidates) {
                if (!color) continue;
                const normalized = color.trim().toLowerCase();
                if (normalized !== "transparent" && normalized !== "rgba(0, 0, 0, 0)") {
                  return color;
                }
              }
              return "#ffffff";
            })();
        """
    }
}
