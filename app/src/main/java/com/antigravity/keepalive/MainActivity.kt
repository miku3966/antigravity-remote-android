package com.antigravity.keepalive

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlin.system.exitProcess

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val DEFAULT_URL = "https://antigravity.google.com"
        private const val PREFS_NAME = "ag_keepalive_prefs"
        private const val KEY_BATTERY_PROMPTED = "battery_optimization_prompted"
        private const val BACKGROUND_PAUSE_GRACE_MS = 1200L
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: KeepAliveWebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var isReceiverRegistered = false
    private var isActivityResumed = false
    private var lastActivityHeartbeatElapsedMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingPauseRunnable: Runnable? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        KeepAliveService.start(this, resolveDebugIdleTimeoutMs(intent))
        maybeRequestIgnoreBatteryOptimizations()
    }

    private val serviceActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                KeepAliveService.BROADCAST_KEEPALIVE_STATE_CHANGED -> {
                    val enabled = intent.getBooleanExtra(
                        KeepAliveService.EXTRA_KEEPALIVE_ENABLED,
                        true
                    )
                    val idleTimedOut = intent.getBooleanExtra(
                        KeepAliveService.EXTRA_IDLE_TIMED_OUT,
                        false
                    )
                    applyWebViewPowerMode(
                        activeKeepAlive = enabled,
                        inBackground = !isActivityResumed
                    )
                    if (!idleTimedOut) {
                        val msg = if (enabled) "已开启后台与息屏保活" else "已暂停后台保活"
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }

                KeepAliveService.BROADCAST_REFRESH_WEBVIEW -> {
                    if (webView.url.isNullOrBlank()) {
                        webView.loadUrl(DEFAULT_URL)
                    } else {
                        webView.reload()
                    }
                    Toast.makeText(this@MainActivity, "正在刷新远程页面…", Toast.LENGTH_SHORT).show()
                }

                KeepAliveService.BROADCAST_EXIT_APP -> {
                    performCleanExit()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#0F1117"))
        }

        webView = createAndAttachWebView()
        setContentView(rootContainer)

        setupBackNavigation()
        registerServiceReceiver()
        ensurePermissionsAndStartService()

        val initialUrl = resolveIntentUrl(intent) ?: DEFAULT_URL
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl(initialUrl)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        val debugIdleTimeoutMs = resolveDebugIdleTimeoutMs(intent)
        if (debugIdleTimeoutMs != null) {
            KeepAliveService.start(this, debugIdleTimeoutMs)
        }
        val targetUrl = resolveIntentUrl(intent)
        if (!targetUrl.isNullOrBlank()) {
            webView.loadUrl(targetUrl)
        }
    }

    private fun resolveDebugIdleTimeoutMs(intent: Intent?): Long? {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0 || intent == null) {
            return null
        }
        if (!intent.hasExtra(KeepAliveService.EXTRA_DEBUG_IDLE_TIMEOUT_MS)) {
            return null
        }
        return intent.getLongExtra(
            KeepAliveService.EXTRA_DEBUG_IDLE_TIMEOUT_MS,
            IdleKeepAlivePolicy.DEFAULT_IDLE_TIMEOUT_MS
        ).takeIf { it > 0L }
    }

    private fun resolveIntentUrl(intent: Intent?): String? {
        val data = intent?.data ?: return null
        val scheme = data.scheme?.lowercase() ?: return null
        val host = data.host?.lowercase() ?: return null
        if (scheme == "https" && isTrustedAntigravityHost(host)) {
            return data.toString()
        }
        return null
    }

    private fun isTrustedAntigravityHost(host: String): Boolean {
        return host == "antigravity.google.com" ||
            host == "antigravity.google" ||
            host.endsWith(".antigravity.google.com") ||
            host == "antigravity.static.usercontent.goog"
    }

    /** Creates a configured [KeepAliveWebView] and mounts it inside [rootContainer]. */
    private fun createAndAttachWebView(): KeepAliveWebView {
        val created = KeepAliveWebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            keepAliveEnabled = KeepAliveService.isKeepAliveEnabled
        }
        setupWebViewClients(created)
        rootContainer.addView(created)
        return created
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebViewClients(targetWebView: KeepAliveWebView) {
        targetWebView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                Log.i(TAG, "onPageStarted: $url")
                targetWebView.injectFallbackKeepAliveScript()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                Log.i(TAG, "onPageFinished: $url")
                targetWebView.injectFallbackKeepAliveScript()
                CookieManager.getInstance().flush()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    Log.w(TAG, "MainFrame error on ${request.url}: ${error?.errorCode} ${error?.description}")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                    Log.w(TAG, "MainFrame HTTP ${errorResponse?.statusCode} on ${request.url}")
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                Log.e(
                    TAG,
                    "WebView render process gone (didCrash=${detail?.didCrash()}, priority=${detail?.rendererPriorityAtExit()})"
                )
                if (view === webView) {
                    val lastUrl = webView.url?.takeIf { it.isNotBlank() } ?: DEFAULT_URL
                    rootContainer.removeView(webView)
                    try {
                        webView.destroy()
                    } catch (_: Exception) {
                    }
                    webView = createAndAttachWebView()
                    webView.loadUrl(lastUrl)
                    return true
                }
                return super.onRenderProcessGone(view, detail)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        targetWebView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.w(
                        TAG,
                        "WebView console error (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}): ${consoleMessage.message()}"
                    )
                }
                return super.onConsoleMessage(consoleMessage)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                val req = request ?: return
                val origin = req.origin
                val scheme = origin?.scheme?.lowercase()
                val host = origin?.host?.lowercase()
                if (scheme == "https" && host != null && isTrustedAntigravityHost(host)) {
                    req.grant(req.resources)
                } else {
                    Log.w(TAG, "Denied WebView permission request from untrusted origin: $origin")
                    req.deny()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val chooserIntent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    fileChooserLauncher.launch(chooserIntent)
                    true
                } catch (e: Exception) {
                    this@MainActivity.filePathCallback = null
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popupDialog = Dialog(
                    this@MainActivity,
                    android.R.style.Theme_Black_NoTitleBar_Fullscreen
                )
                val popupWebView = KeepAliveWebView(this@MainActivity).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                popupWebView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        CookieManager.getInstance().flush()
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val uri = request?.url ?: return false
                        val scheme = uri.scheme?.lowercase() ?: return false
                        if (scheme == "http" || scheme == "https") {
                            return false
                        }
                        return try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                            true
                        } catch (_: Exception) {
                            true
                        }
                    }
                }
                popupWebView.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        try {
                            popupDialog.dismiss()
                        } catch (_: Exception) {
                        }
                        window?.destroy()
                    }
                }
                popupDialog.setContentView(popupWebView)
                popupDialog.setOnDismissListener {
                    CookieManager.getInstance().flush()
                    try {
                        popupWebView.stopLoading()
                        (popupWebView.parent as? ViewGroup)?.removeView(popupWebView)
                        popupWebView.destroy()
                    } catch (_: Exception) {
                    }
                }
                popupDialog.show()
                transport.webView = popupWebView
                resultMsg.sendToTarget()
                return true
            }
        }

        targetWebView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            try {
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val request = DownloadManager.Request(Uri.parse(url)).apply {
                        val cookies = CookieManager.getInstance().getCookie(url)
                        if (!cookies.isNullOrEmpty()) {
                            addRequestHeader("Cookie", cookies)
                        }
                        addRequestHeader("User-Agent", userAgent)
                        setMimeType(mimetype)
                        val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                        setTitle(fileName)
                        setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                        )
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                    }
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(request)
                    Toast.makeText(this, "已开始下载文件…", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "下载失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        // Move task to background instead of destroying the activity
                        moveTaskToBack(true)
                    }
                }
            }
        )
    }

    private fun registerServiceReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(KeepAliveService.BROADCAST_KEEPALIVE_STATE_CHANGED)
            addAction(KeepAliveService.BROADCAST_REFRESH_WEBVIEW)
            addAction(KeepAliveService.BROADCAST_EXIT_APP)
        }
        ContextCompat.registerReceiver(
            this,
            serviceActionReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isReceiverRegistered = true
    }

    private fun ensurePermissionsAndStartService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        KeepAliveService.start(this, resolveDebugIdleTimeoutMs(intent))
        maybeRequestIgnoreBatteryOptimizations()
    }

    @SuppressLint("BatteryLife")
    private fun maybeRequestIgnoreBatteryOptimizations() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (pm.isIgnoringBatteryOptimizations(packageName)) return

            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getBoolean(KEY_BATTERY_PROMPTED, false)) return
            prefs.edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()

            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.actionMasked == MotionEvent.ACTION_DOWN) {
            maybeNotifyUserActivity()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event?.action == KeyEvent.ACTION_DOWN) {
            maybeNotifyUserActivity()
        }
        return super.dispatchKeyEvent(event)
    }

    private fun maybeNotifyUserActivity() {
        val now = SystemClock.elapsedRealtime()
        if (IdleKeepAlivePolicy.shouldDispatchHeartbeat(lastActivityHeartbeatElapsedMs, now)) {
            lastActivityHeartbeatElapsedMs = now
            KeepAliveService.reportUserActivity(this)
        }
    }

    private fun cancelPendingWebViewPause() {
        pendingPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPauseRunnable = null
    }

    private fun applyWebViewPowerMode(activeKeepAlive: Boolean, inBackground: Boolean) {
        cancelPendingWebViewPause()
        webView.inBackground = inBackground
        webView.keepAliveEnabled = activeKeepAlive
        webView.notifyJsPowerState(activeKeepAlive, inBackground)

        if (activeKeepAlive || !inBackground) {
            webView.onResume()
            webView.resumeTimers()
        } else {
            // Allow a short grace period before freezing WebView timers so both the main frame
            // and cross-origin guest iframe can handle visibilitychange/pagehide and release
            // WebRTC connections (including chromium:PowerSaveBlocker).
            val pauseTask = Runnable {
                pendingPauseRunnable = null
                if (!isActivityResumed && !KeepAliveService.isKeepAliveEnabled) {
                    webView.onPause()
                    webView.pauseTimers()
                }
            }
            pendingPauseRunnable = pauseTask
            mainHandler.postDelayed(pauseTask, BACKGROUND_PAUSE_GRACE_MS)
        }
    }

    override fun onStart() {
        super.onStart()
        webView.inBackground = false
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        lastActivityHeartbeatElapsedMs = SystemClock.elapsedRealtime()
        val canStartService = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        if (canStartService && !KeepAliveService.isManuallyPaused) {
            val debugIdleTimeoutMs = resolveDebugIdleTimeoutMs(intent)
            if (debugIdleTimeoutMs != null ||
                KeepAliveService.isIdleTimedOut ||
                !KeepAliveService.isKeepAliveEnabled
            ) {
                KeepAliveService.start(this, debugIdleTimeoutMs)
            } else {
                KeepAliveService.reportUserActivity(this)
            }
        }
        val activeKeepAlive = KeepAliveService.isKeepAliveEnabled ||
            (canStartService && !KeepAliveService.isManuallyPaused)
        applyWebViewPowerMode(activeKeepAlive = activeKeepAlive, inBackground = false)
    }

    override fun onPause() {
        isActivityResumed = false
        CookieManager.getInstance().flush()
        // CRITICAL: Do NOT call webView.onPause() or webView.pauseTimers() when keep-alive is active!
        if (!KeepAliveService.isKeepAliveEnabled) {
            applyWebViewPowerMode(activeKeepAlive = false, inBackground = true)
        } else {
            Log.i(TAG, "onPause: keeping WebView active in background")
        }
        super.onPause()
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        if (KeepAliveService.isKeepAliveEnabled) {
            webView.inBackground = true
            Log.i(TAG, "onStop: keeping WebView and KeepAliveService running")
        } else {
            applyWebViewPowerMode(activeKeepAlive = false, inBackground = true)
        }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            try {
                webView.clearCache(false)
            } catch (_: Exception) {
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    private fun performCleanExit() {
        try {
            webView.keepAliveEnabled = false
            CookieManager.getInstance().flush()
            KeepAliveService.stop(this)
            rootContainer.removeAllViews()
            webView.stopLoading()
            webView.onPause()
            webView.pauseTimers()
            webView.destroy()
        } catch (_: Exception) {
        }
        finishAndRemoveTask()
        exitProcess(0)
    }

    override fun onDestroy() {
        cancelPendingWebViewPause()
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(serviceActionReceiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
        CookieManager.getInstance().flush()
        super.onDestroy()
    }
}
