package triple.recorder.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/** The watch app's notifications: the ongoing one of the service, and the request to open the app. */
object Notify {
    const val SERVICE_ID = 1
    private const val OPEN_ID = 2
    private const val SERVICE_CHANNEL = "service"
    private const val OPEN_CHANNEL = "phone"
    /** The phone asks every 2 s while its screen is on: one request to open the app a minute is enough. */
    private const val OPEN_EVERY_MS = 60_000L
    @Volatile private var openShownMs = 0L

    private fun nm(ctx: Context): NotificationManager = ctx.getSystemService(NotificationManager::class.java)

    fun channels(ctx: Context) {
        try {
            nm(ctx).createNotificationChannel(NotificationChannel(SERVICE_CHANNEL, "Recorder", NotificationManager.IMPORTANCE_LOW))
            nm(ctx).createNotificationChannel(NotificationChannel(OPEN_CHANNEL, "Requests from the phone", NotificationManager.IMPORTANCE_HIGH))
        } catch (_: Exception) {}
    }

    /** Opens the screen. No new-task flag: the activity is singleTask, and Wear OS recents want none. */
    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(ctx, 0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** The ongoing notification of [RecorderService]. */
    fun service(ctx: Context, recording: Boolean): Notification {
        val b = Notification.Builder(ctx, SERVICE_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_field)
            .setContentTitle(if (recording) "Quadruple Recorder: recording" else "Quadruple Recorder: ready for the phone")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(ctx))
        //show it at once (Android 12 and later may otherwise hold it back for 10 s)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    fun updateService(ctx: Context, recording: Boolean) {
        try { nm(ctx).notify(SERVICE_ID, service(ctx, recording)) } catch (_: Exception) {}
    }

    /** The phone wants the watch but the app is closed: ask the user to open it (at most once a minute). */
    fun askToOpen(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        if (openShownMs != 0L && now - openShownMs < OPEN_EVERY_MS) return
        openShownMs = now
        try {
            val n = Notification.Builder(ctx, OPEN_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_field)
                .setContentTitle("Quadruple Recorder")
                .setContentText("The phone app is asking for the watch. Tap to open Quadruple Recorder.")
                .setStyle(Notification.BigTextStyle().bigText("The phone app is asking for the watch. Tap to open Quadruple Recorder."))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setContentIntent(openApp(ctx))
                .build()
            nm(ctx).notify(OPEN_ID, n)
        } catch (_: Exception) {}
    }

    /** The app is open: the request is answered. */
    fun cancelOpen(ctx: Context) {
        openShownMs = 0L
        try { nm(ctx).cancel(OPEN_ID) } catch (_: Exception) {}
    }
}
