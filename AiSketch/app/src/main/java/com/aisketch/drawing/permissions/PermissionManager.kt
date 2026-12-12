package com.aisketch.drawing.permissions

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Central place for the permissions the app uses, with the plain-language reason shown to the
 * user before each request. Only three are needed:
 *  - Display over other apps (SYSTEM_ALERT_WINDOW) for the floating menu and drawing page
 *  - Notifications (Android 13+) so the "floating menu is on" notice is visible
 *  - Internet (install-time, no prompt) to reach the Gemini API
 */
object PermissionManager {

    const val OVERLAY_TITLE = "Display over other apps"
    const val OVERLAY_REASON =
        "AI Sketch shows a small draggable button, its control panel and the white drawing page on " +
            "top of other apps. Android requires you to allow this in Settings. The app only draws " +
            "its own windows; it does not read your screen or what other apps show."

    const val NOTIFICATION_TITLE = "Notifications"
    const val NOTIFICATION_REASON =
        "While the floating menu is on, Android shows a notification so you can see it is running " +
            "and can hide or stop it. Nothing else is sent to you."

    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun overlaySettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** True if a runtime request for notifications is both possible and still needed. */
    fun needsNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED

    fun notificationsEnabled(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled()
}
