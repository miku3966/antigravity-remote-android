package com.antigravity.keepalive

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bridges Web Notification API calls from the WebView into native Android system notifications.
 */
object WebNotificationHelper {
    private const val TAG = "WebNotificationHelper"
    private const val CHANNEL_ID = "antigravity_task_notifications"
    private const val BASE_NOTIFICATION_ID = 20000
    private val nextNotificationId = AtomicInteger(1)

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun show(context: Context, title: String?, body: String?, tag: String?) {
        val appContext = context.applicationContext
        if (!hasNotificationPermission(appContext)) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted; skipping web notification")
            return
        }

        val safeTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: "Antigravity"
        val safeBody = body?.trim().orEmpty()

        try {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureChannel(nm)

            val launchIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val notificationId = if (!tag.isNullOrBlank()) {
                BASE_NOTIFICATION_ID + (tag.hashCode() and 0x7FFF)
            } else {
                BASE_NOTIFICATION_ID + nextNotificationId.getAndIncrement()
            }

            val contentIntent = PendingIntent.getActivity(
                appContext,
                notificationId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_antigravity)
                .setContentTitle(safeTitle)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

            if (safeBody.isNotEmpty()) {
                builder.setContentText(safeBody)
                builder.setStyle(NotificationCompat.BigTextStyle().bigText(safeBody))
            }

            nm.notify(notificationId, builder.build())
            Log.i(TAG, "Posted web notification (id=$notificationId, title=$safeTitle)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to post web notification", e)
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Antigravity 任务完成提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "当 Antigravity 远程任务完成或需要关注时弹出系统通知"
                enableVibration(true)
            }
            nm.createNotificationChannel(channel)
        }
    }
}
