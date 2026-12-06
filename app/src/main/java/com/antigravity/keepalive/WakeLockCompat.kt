package com.antigravity.keepalive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Fail-soft WakeLock and WifiLock helpers tailored for Xiaomi HyperOS / MIUI.
 *
 * Some OEM permission managers can revoke even install-time permissions; this helper
 * ensures acquiring/releasing locks never crashes the app.
 */
object WakeLockCompat {
    private const val TAG = "WakeLockCompat"

    fun acquireCpuWakeLock(context: Context, tag: String, timeoutMs: Long): PowerManager.WakeLock? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WAKE_LOCK) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "WAKE_LOCK permission not granted; skipping CPU WakeLock ($tag)")
            return null
        }
        return try {
            val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire CPU WakeLock ($tag)", e)
            null
        }
    }

    fun releaseCpuWakeLock(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release CPU WakeLock", e)
        }
    }

    @Suppress("DEPRECATION")
    fun acquireWifiLock(context: Context, tag: String): WifiManager.WifiLock? {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wm.createWifiLock(lockMode, tag).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire WifiLock ($tag)", e)
            null
        }
    }

    fun releaseWifiLock(wifiLock: WifiManager.WifiLock?) {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WifiLock", e)
        }
    }
}
