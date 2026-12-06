package com.antigravity.keepalive

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

@SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : WebView(context, attrs) {

    companion object {
        private const val TAG = "KeepAliveWebView"

        /**
         * Strips Android WebView markers (`; wv` and `Version/X.X`) from the User-Agent string
         * so Google OAuth (`accounts.google.com`) recognizes it as standard Chrome Mobile
         * and never blocks login with `403 disallowed_useragent`.
         */
        fun buildCleanChromeUserAgent(rawUa: String): String {
            return rawUa
                .replace("; wv)", ")")
                .replace("; wv;", ";")
                .replace(Regex("Version/\\d+\\.\\d+\\s+"), "")
        }

        fun stripEnterAction(imeOptions: Int): Int =
            (imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or
                EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
    }

    val jsBridge = KeepAliveJsBridge(context.applicationContext)
    private var hasDocumentStartScript = false
    private val isDebuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    var keepAliveEnabled: Boolean = true
        set(value) {
            field = value
            jsBridge.enabled = value
            setRendererImportance(value)
            evaluateJavascript("window.__agKeepAliveFlag=${value};", null)
        }

    var inBackground: Boolean = false
        set(value) {
            field = value
            jsBridge.inBackground = value
            evaluateJavascript("window.__agInBackgroundFlag=${value};", null)
        }

    fun notifyJsPowerState(activeKeepAlive: Boolean, backgrounded: Boolean) {
        evaluateJavascript(
            "if(typeof window.__agNotifyPowerState==='function'){window.__agNotifyPowerState(${activeKeepAlive},${backgrounded});}",
            null
        )
    }

    init {
        setRendererImportance(true)
        if (isDebuggable) {
            setWebContentsDebuggingEnabled(true)
        }
        configureWebSettings()
        installDocumentStartKeepAlive()
        setNetworkAvailable(true)
    }

    fun setRendererImportance(important: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (important) {
                setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
            } else {
                setRendererPriorityPolicy(RENDERER_PRIORITY_WAIVED, true)
            }
        }
    }

    private fun configureWebSettings() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(this, true)

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            userAgentString = buildCleanChromeUserAgent(userAgentString)
        }

        addJavascriptInterface(jsBridge, KeepAliveJs.JS_BRIDGE_NAME)
    }

    private fun installDocumentStartKeepAlive() {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(
                    this,
                    KeepAliveJs.DOCUMENT_START_SCRIPT,
                    setOf("*")
                )
                hasDocumentStartScript = true
                Log.i(TAG, "Installed DocumentStart keep-alive & compatibility script across all frames")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to install DocumentStart script, will rely on page lifecycle fallback", e)
        }
    }

    fun injectFallbackKeepAliveScript() {
        if (!hasDocumentStartScript) {
            evaluateJavascript(KeepAliveJs.DOCUMENT_START_SCRIPT, null)
        }
    }

    /**
     * Core defense #1:
     * When the user switches to another app or turns off the screen, Android normally notifies
     * the WebView with View.GONE / View.INVISIBLE, causing Chromium to fire `visibilitychange`
     * (`document.visibilityState = "hidden"`) and tear down the WebRTC `mesh-dc` DataChannel
     * (`User Initiated Abort: Close called`).
     *
     * By always reporting `View.VISIBLE` while keepAliveEnabled is true, Chromium keeps both
     * the main frame (`antigravity.google.com`) and the cross-origin guest iframe
     * (`antigravity.static.usercontent.goog`) in the active foreground state.
     */
    override fun dispatchWindowVisibilityChanged(visibility: Int) {
        if (keepAliveEnabled && visibility != View.VISIBLE) {
            Log.d(TAG, "Intercepted dispatchWindowVisibilityChanged($visibility) -> View.VISIBLE")
            super.dispatchWindowVisibilityChanged(View.VISIBLE)
            return
        }
        super.dispatchWindowVisibilityChanged(visibility)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepAliveEnabled && visibility != View.VISIBLE) {
            Log.d(TAG, "Intercepted onWindowVisibilityChanged($visibility) -> View.VISIBLE")
            super.onWindowVisibilityChanged(View.VISIBLE)
            return
        }
        super.onWindowVisibilityChanged(visibility)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        if (keepAliveEnabled && !isVisible) {
            super.onVisibilityAggregated(true)
            return
        }
        super.onVisibilityAggregated(isVisible)
    }

    /**
     * Core defense #2:
     * Keep window focus reported as true while keepAliveEnabled is true so `document.hasFocus()`
     * inside the guest iframe remains true and `blur` events are not triggered by window switching.
     */
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (keepAliveEnabled && !hasWindowFocus) {
            super.onWindowFocusChanged(true)
            return
        }
        super.onWindowFocusChanged(hasWindowFocus)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        if (resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY) {
            outAttrs.imeOptions = stripEnterAction(outAttrs.imeOptions)
        }
        return connection
    }
}
