package com.antigravity.keepalive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Foreground Service keeping CPU, Wi-Fi, and Chromium renderer active during app switching
 * and screen-off on Xiaomi HyperOS / MIUI without relying on silent audio.
 *
 * Automatically releases keep-alive locks and falls back to normal low-power web standby after
 * [IdleKeepAlivePolicy.DEFAULT_IDLE_TIMEOUT_MS] (20 minutes) without user interaction.
 *
 * Controlled entirely from the Android notification shade (zero extra UI overlay in the app):
 * - Button 1: 暂停保活 / 恢复保活 (Toggle Keep-Alive)
 * - Button 2: 刷新网页 (Reload WebView)
 * - Button 3: 彻底退出 (Stop service, release all locks, and close app)
 */
class KeepAliveService : Service() {

    companion object {
        private const val TAG = "KeepAliveService"
        private const val CHANNEL_ID = "antigravity_keepalive_channel"
        private const val NOTIFICATION_ID = 10042

        // WakeLock timeout 4 hours, automatically renewed every 3 hours while active
        private const val WAKELOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 3 * 60 * 60 * 1000L
        private const val STOP_ON_IDLE_DELAY_MS = 300L

        const val ACTION_START = "com.antigravity.keepalive.action.START"
        const val ACTION_USER_ACTIVITY = "com.antigravity.keepalive.action.USER_ACTIVITY"
        const val ACTION_TOGGLE_KEEPALIVE = "com.antigravity.keepalive.action.TOGGLE_KEEPALIVE"
        const val ACTION_REFRESH_WEBVIEW = "com.antigravity.keepalive.action.REFRESH_WEBVIEW"
        const val ACTION_EXIT_APP = "com.antigravity.keepalive.action.EXIT_APP"

        const val BROADCAST_KEEPALIVE_STATE_CHANGED = "com.antigravity.keepalive.broadcast.STATE_CHANGED"
        const val BROADCAST_REFRESH_WEBVIEW = "com.antigravity.keepalive.broadcast.REFRESH_WEBVIEW"
        const val BROADCAST_EXIT_APP = "com.antigravity.keepalive.broadcast.EXIT_APP"
        const val EXTRA_KEEPALIVE_ENABLED = "extra_keepalive_enabled"
        const val EXTRA_IDLE_TIMED_OUT = "extra_idle_timed_out"
        const val EXTRA_DEBUG_IDLE_TIMEOUT_MS = "extra_debug_idle_timeout_ms"

        @Volatile
        var isKeepAliveEnabled: Boolean = true
            private set

        @Volatile
        var isManuallyPaused: Boolean = false
            private set

        @Volatile
        var isIdleTimedOut: Boolean = false
            private set

        @Volatile
        var lastUserActivityElapsedMs: Long = 0L
            private set

        fun start(context: Context, debugIdleTimeoutMs: Long? = null) {
            dispatchAction(context, ACTION_START, foreground = true, debugIdleTimeoutMs = debugIdleTimeoutMs)
        }

        fun reportUserActivity(context: Context) {
            if (!isKeepAliveEnabled && !isIdleTimedOut) return
            dispatchAction(context, ACTION_USER_ACTIVITY, foreground = isIdleTimedOut)
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, KeepAliveService::class.java))
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop KeepAliveService", e)
            }
        }

        private fun dispatchAction(
            context: Context,
            action: String,
            foreground: Boolean,
            debugIdleTimeoutMs: Long? = null
        ) {
            val intent = Intent(context, KeepAliveService::class.java).apply {
                this.action = action
                if (debugIdleTimeoutMs != null &&
                    (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
                ) {
                    putExtra(EXTRA_DEBUG_IDLE_TIMEOUT_MS, debugIdleTimeoutMs)
                }
            }
            try {
                if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to dispatch $action to KeepAliveService", e)
            }
        }
    }

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val handler = Handler(Looper.getMainLooper())
    private var activeIdleTimeoutMs: Long = IdleKeepAlivePolicy.DEFAULT_IDLE_TIMEOUT_MS
    private var isNetworkCallbackRegistered = false
    private val isDebuggable: Boolean by lazy {
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post { syncWifiLockForConnectivity() }
        }

        override fun onLost(network: Network) {
            handler.post { syncWifiLockForConnectivity() }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            handler.post { syncWifiLockForConnectivity() }
        }
    }

    private val renewWakeLockRunnable = object : Runnable {
        override fun run() {
            if (isKeepAliveEnabled) {
                WakeLockCompat.releaseCpuWakeLock(cpuWakeLock)
                cpuWakeLock = WakeLockCompat.acquireCpuWakeLock(
                    this@KeepAliveService,
                    "Antigravity:KeepAliveWakeLock",
                    WAKELOCK_TIMEOUT_MS
                )
                handler.postDelayed(this, WAKELOCK_RENEW_INTERVAL_MS)
            }
        }
    }

    private val idleCheckRunnable = object : Runnable {
        override fun run() {
            if (!isKeepAliveEnabled) return
            val now = SystemClock.elapsedRealtime()
            val remaining = IdleKeepAlivePolicy.remainingMs(
                lastUserActivityElapsedMs,
                now,
                activeIdleTimeoutMs
            )
            if (remaining > 0L) {
                handler.postDelayed(this, remaining)
            } else {
                enterIdleLowPowerMode()
            }
        }
    }

    private val stopIdleServiceRunnable = Runnable {
        if (isIdleTimedOut && !isKeepAliveEnabled) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        applyDebugIdleOverrideIfAllowed(intent)

        when (intent?.action) {
            ACTION_USER_ACTIVITY -> {
                touchActivityTimestamp()
                if (isIdleTimedOut && !isManuallyPaused) {
                    activateKeepAlive(broadcastState = true)
                } else if (isKeepAliveEnabled) {
                    scheduleIdleCheck()
                }
            }

            ACTION_TOGGLE_KEEPALIVE -> {
                if (isKeepAliveEnabled) {
                    isKeepAliveEnabled = false
                    isManuallyPaused = true
                    isIdleTimedOut = false
                    cancelIdleCheck()
                    cancelPendingIdleStop()
                    applyKeepAliveState()
                    updateNotification()
                    broadcastKeepAliveState(enabled = false, idleTimedOut = false)
                } else {
                    isManuallyPaused = false
                    touchActivityTimestamp()
                    activateKeepAlive(broadcastState = true)
                }
            }

            ACTION_REFRESH_WEBVIEW -> {
                touchActivityTimestamp()
                if (isIdleTimedOut && !isManuallyPaused) {
                    activateKeepAlive(broadcastState = true)
                } else if (isKeepAliveEnabled) {
                    scheduleIdleCheck()
                }
                sendBroadcast(
                    Intent(BROADCAST_REFRESH_WEBVIEW).apply {
                        setPackage(packageName)
                    }
                )
            }

            ACTION_EXIT_APP -> {
                isKeepAliveEnabled = false
                isManuallyPaused = false
                isIdleTimedOut = false
                cancelIdleCheck()
                cancelPendingIdleStop()
                releaseAllResources()
                sendBroadcast(
                    Intent(BROADCAST_EXIT_APP).apply {
                        setPackage(packageName)
                    }
                )
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                touchActivityTimestamp()
                if (isManuallyPaused) {
                    isKeepAliveEnabled = false
                    startForegroundCompat(buildNotification())
                    applyKeepAliveState()
                    broadcastKeepAliveState(enabled = false, idleTimedOut = false)
                } else {
                    val wasIdleTimedOut = isIdleTimedOut
                    activateKeepAlive(broadcastState = wasIdleTimedOut)
                }
            }
        }
        return if (isIdleTimedOut) START_NOT_STICKY else START_STICKY
    }

    private fun applyDebugIdleOverrideIfAllowed(intent: Intent?) {
        if (!isDebuggable || intent == null) return
        if (intent.hasExtra(EXTRA_DEBUG_IDLE_TIMEOUT_MS)) {
            val customTimeout = intent.getLongExtra(
                EXTRA_DEBUG_IDLE_TIMEOUT_MS,
                IdleKeepAlivePolicy.DEFAULT_IDLE_TIMEOUT_MS
            )
            if (customTimeout > 0L) {
                activeIdleTimeoutMs = customTimeout
                Log.i(TAG, "Debug idle timeout override set to ${activeIdleTimeoutMs}ms")
            }
        }
    }

    private fun touchActivityTimestamp() {
        lastUserActivityElapsedMs = SystemClock.elapsedRealtime()
    }

    private fun activateKeepAlive(broadcastState: Boolean) {
        isIdleTimedOut = false
        isKeepAliveEnabled = true
        cancelPendingIdleStop()
        startForegroundCompat(buildNotification())
        applyKeepAliveState()
        updateNotification()
        scheduleIdleCheck()
        if (broadcastState) {
            broadcastKeepAliveState(enabled = true, idleTimedOut = false)
        }
    }

    private fun enterIdleLowPowerMode() {
        Log.i(TAG, "No user activity for ${activeIdleTimeoutMs}ms; releasing keep-alive for web low-power standby")
        cancelIdleCheck()
        cancelPendingIdleStop()
        isKeepAliveEnabled = false
        isIdleTimedOut = true
        isManuallyPaused = false
        releaseAllResources()
        broadcastKeepAliveState(enabled = false, idleTimedOut = true)
        handler.postDelayed(stopIdleServiceRunnable, STOP_ON_IDLE_DELAY_MS)
    }

    private fun scheduleIdleCheck() {
        cancelIdleCheck()
        if (!isKeepAliveEnabled) return
        val now = SystemClock.elapsedRealtime()
        if (lastUserActivityElapsedMs <= 0L) {
            lastUserActivityElapsedMs = now
        }
        val remaining = IdleKeepAlivePolicy.remainingMs(
            lastUserActivityElapsedMs,
            now,
            activeIdleTimeoutMs
        )
        handler.postDelayed(idleCheckRunnable, remaining)
    }

    private fun cancelIdleCheck() {
        handler.removeCallbacks(idleCheckRunnable)
    }

    private fun cancelPendingIdleStop() {
        handler.removeCallbacks(stopIdleServiceRunnable)
    }

    private fun broadcastKeepAliveState(enabled: Boolean, idleTimedOut: Boolean) {
        sendBroadcast(
            Intent(BROADCAST_KEEPALIVE_STATE_CHANGED).apply {
                setPackage(packageName)
                putExtra(EXTRA_KEEPALIVE_ENABLED, enabled)
                putExtra(EXTRA_IDLE_TIMED_OUT, idleTimedOut)
            }
        )
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground with type failed, falling back to basic startForeground", e)
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    private fun applyKeepAliveState() {
        handler.removeCallbacks(renewWakeLockRunnable)
        if (isKeepAliveEnabled) {
            if (cpuWakeLock?.isHeld != true) {
                cpuWakeLock = WakeLockCompat.acquireCpuWakeLock(
                    this,
                    "Antigravity:KeepAliveWakeLock",
                    WAKELOCK_TIMEOUT_MS
                )
            }
            registerWifiConnectivityMonitor()
            syncWifiLockForConnectivity()
            handler.postDelayed(renewWakeLockRunnable, WAKELOCK_RENEW_INTERVAL_MS)
            Log.i(TAG, "Keep-alive locks ACTIVE (specialUse FGS, idleTimeout=${activeIdleTimeoutMs}ms)")
        } else {
            releaseAllResources()
            Log.i(TAG, "Keep-alive locks PAUSED")
        }
    }

    private fun syncWifiLockForConnectivity() {
        if (!isKeepAliveEnabled) {
            WakeLockCompat.releaseWifiLock(wifiLock)
            wifiLock = null
            return
        }
        if (isCurrentlyOnWifi()) {
            if (wifiLock?.isHeld != true) {
                wifiLock = WakeLockCompat.acquireWifiLock(this, "Antigravity:KeepAliveWifiLock")
            }
        } else if (wifiLock != null) {
            WakeLockCompat.releaseWifiLock(wifiLock)
            wifiLock = null
            Log.d(TAG, "Not on Wi-Fi; released WifiLock to save radio power")
        }
    }

    private fun isCurrentlyOnWifi(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } catch (_: Exception) {
            false
        }
    }

    private fun registerWifiConnectivityMonitor() {
        if (isNetworkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(wifiNetworkCallback)
            isNetworkCallbackRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback for WifiLock", e)
        }
    }

    private fun unregisterWifiConnectivityMonitor() {
        if (!isNetworkCallbackRegistered) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(wifiNetworkCallback)
        } catch (_: Exception) {
        }
        isNetworkCallbackRegistered = false
    }

    private fun releaseAllResources() {
        handler.removeCallbacks(renewWakeLockRunnable)
        unregisterWifiConnectivityMonitor()
        WakeLockCompat.releaseCpuWakeLock(cpuWakeLock)
        cpuWakeLock = null
        WakeLockCompat.releaseWifiLock(wifiLock)
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Antigravity 远程保活服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 Antigravity 网页远程在切应用或息屏时不断连，超过20分钟无操作将自动休眠省电"
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = Intent(this, KeepAliveService::class.java).apply {
            action = ACTION_TOGGLE_KEEPALIVE
        }
        val togglePendingIntent = PendingIntent.getService(
            this,
            101,
            toggleIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val refreshIntent = Intent(this, KeepAliveService::class.java).apply {
            action = ACTION_REFRESH_WEBVIEW
        }
        val refreshPendingIntent = PendingIntent.getService(
            this,
            102,
            refreshIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = Intent(this, KeepAliveService::class.java).apply {
            action = ACTION_EXIT_APP
        }
        val exitPendingIntent = PendingIntent.getService(
            this,
            103,
            exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusTitle = if (isKeepAliveEnabled) {
            "Antigravity 保活运行中"
        } else {
            "Antigravity 保活已暂停"
        }

        val statusText = if (isKeepAliveEnabled) {
            "切应用/息屏保持不断连 · 20分钟无操作自动低功耗休眠"
        } else {
            "后台保活已关闭，息屏将恢复网页低功耗 · 点击恢复"
        }

        val toggleActionText = if (isKeepAliveEnabled) "暂停保活" else "恢复保活"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_antigravity)
            .setContentTitle(statusTitle)
            .setContentText(statusText)
            .setContentIntent(contentPendingIntent)
            .setOngoing(isKeepAliveEnabled)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, toggleActionText, togglePendingIntent)
            .addAction(0, "刷新网页", refreshPendingIntent)
            .addAction(0, "彻底退出", exitPendingIntent)
            .build()
    }

    override fun onDestroy() {
        cancelIdleCheck()
        cancelPendingIdleStop()
        releaseAllResources()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
