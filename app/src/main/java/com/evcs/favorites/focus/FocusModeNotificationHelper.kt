package com.evcs.favorites.focus

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import com.evcs.favorites.MainActivity
import com.evcs.favorites.R
import java.util.Locale

/**
 * Builds and updates persistent Foreground Service Notifications for Focus Mode,
 * specifically providing action controls ("Đổi trạm", "Tắt") and enriched telemetry
 * when system alert overlay permission is denied or revoked.
 */
object FocusModeNotificationHelper {

    const val CHANNEL_ID = "evplus_focus_mode_channel"
    const val CHANNEL_NAME = "EV-Plus Focus Mode Telemetry"
    const val ALERT_CHANNEL_ID = "evcs_focus_alert_channel"
    const val ALERT_CHANNEL_NAME = "Cảnh báo trạm sạc Focus Mode"
    const val NOTIFICATION_ID = 2026

    /**
     * Initializes the notification channels required for Android O (API 26) and above.
     */
    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ongoingChannel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Hiển thị trạng thái cổng sạc theo thời gian thực khi đang dẫn đường"
                setShowBadge(false)
            }
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                ALERT_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Cảnh báo hết trụ DC và gợi ý đổi trạm khi không có cửa sổ nổi"
                setShowBadge(false)
            }
            notificationManager?.createNotificationChannel(ongoingChannel)
            notificationManager?.createNotificationChannel(alertChannel)
        }
    }

    /**
     * Builds Android 14+ ActivityOptions bundle allowing notification PendingIntent
     * to launch the reroute trampoline Activity from the background.
     */
    internal fun createBalAllowedOptionsBundle(): Bundle? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
        } else {
            null
        }
    }

    /**
     * Constructs a persistent Foreground Notification reflecting current [FocusModeState].
     *
     * @param context Application/Service context
     * @param state Live Focus Mode telemetry state
     * @param isFallbackMode True if running as fallback when overlay permission is unavailable
     * @return Built [Notification] instance
     */
    fun buildNotification(
        context: Context,
        state: FocusModeState,
        isFallbackMode: Boolean = false
    ): Notification {
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = FocusModeForegroundService.createStopIntent(context)
        val stopPendingIntent = PendingIntent.getService(
            context,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cleanName = com.evcs.favorites.util.StationNameSanitizer.sanitize(state.targetStation.name).ifBlank { state.targetStation.name }
        val title = "⚡ Focus Mode: $cleanName"
        val distStr = state.distanceRemainingKm?.let { String.format(Locale.US, "%.1f km", it) } ?: "..."
        val contentText = if (state.detailedDcTiersText != null) {
            "${state.statusBadgeOverviewText} • ${state.detailedDcTiersText} • Cách $distStr"
        } else {
            "${state.statusBadgeText} • Cách $distStr"
        }

        val useHighImportanceAlert = isFallbackMode && state.isDcFull
        val channelId = if (useHighImportanceAlert) ALERT_CHANNEL_ID else CHANNEL_ID
        val priority = if (useHighImportanceAlert) {
            NotificationCompat.PRIORITY_HIGH
        } else {
            NotificationCompat.PRIORITY_LOW
        }

        val builder = NotificationCompat.Builder(context, channelId)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_car_notification)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(!isFallbackMode)
            .setPriority(priority)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Tắt",
                stopPendingIntent
            )

        // When slots are full and an alternative station recommendation exists,
        // attach 1-tap "Đổi trạm" action button via BAL-safe trampoline Activity
        if (state.isDcFull && state.alternativeStation != null) {
            val alt = state.alternativeStation
            val serviceRerouteIntent = FocusModeForegroundService.createRerouteIntent(context, alt.station)
            val trampolineIntent = Intent(context, FocusModeRerouteTrampolineActivity::class.java).apply {
                action = FocusModeForegroundService.ACTION_REROUTE
                putExtra(
                    FocusModeForegroundService.EXTRA_NEW_STATION_JSON,
                    serviceRerouteIntent.getStringExtra(FocusModeForegroundService.EXTRA_NEW_STATION_JSON)
                )
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val balOptions = createBalAllowedOptionsBundle()
            val reroutePendingIntent = if (balOptions != null) {
                PendingIntent.getActivity(
                    context,
                    2,
                    trampolineIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    balOptions
                )
            } else {
                PendingIntent.getActivity(
                    context,
                    2,
                    trampolineIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val actionLabel = "Đổi trạm: ${alt.station.name}"
            builder.addAction(
                android.R.drawable.ic_menu_directions,
                actionLabel,
                reroutePendingIntent
            )

            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText("$contentText\n${alt.displayRerouteLabel}")
            )
        } else {
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText(contentText)
            )
        }

        return builder.build()
    }
}
