package com.pp.jiocall.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.pp.jiocall.MainActivity
import com.pp.jiocall.R

/** One quiet notification channel for newer GitHub releases. */
object UpdateNotifier {
    const val EXTRA_OPEN_UPDATE = "open_update"
    private const val CHANNEL_ID = "app_updates_v1"
    private const val NOTIFICATION_ID = 45
    private const val REQUEST_CODE = 45

    private fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "App Updates",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "New JioCall versions from GitHub"
                setShowBadge(true)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            },
        )
    }

    /** Posts one update notification. Returns false if notifications are blocked. */
    fun show(context: Context, info: UpdateInfo): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
            ensureChannel(context)
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_OPEN_UPDATE, true)
            }
            val openPending = PendingIntent.getActivity(
                context,
                REQUEST_CODE,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

            val notes = info.releaseNotes.trim()
            val expanded = buildString {
                append("JioCall v${info.versionName} is ready to download from GitHub.")
                if (notes.isNotEmpty()) {
                    append("\n\n")
                    append(notes.take(800))
                }
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_call)
                .setContentTitle("JioCall v${info.versionName} is available")
                .setContentText("Tap to see what's new and install the update.")
                .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
                .addAction(R.drawable.ic_call, "Update now", openPending)
                .setColor(0xFF1B72E8.toInt())
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun cancel(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }
}
