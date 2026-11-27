package modal.field

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps the app alive while devices are held connected or recording, with the screen off too.
 * The CPU is kept awake (partial wake lock) while recording and saving: the phone's own sensors
 * on this phone have no buffer, so a sleeping CPU would lose their samples.
 */
class FieldService : Service() {
    companion object {
        private const val CHANNEL = "field"
        private const val ID = 1
        @Volatile private var instance: FieldService? = null
        @Volatile private var awake = false
        @Volatile private var lastText = "Connecting"

        fun start(ctx: Context) {
            if (instance != null) return
            try { ctx.startForegroundService(Intent(ctx, FieldService::class.java)) } catch (_: Exception) {}
        }

        fun stop(ctx: Context) {
            awake = false
            try { ctx.stopService(Intent(ctx, FieldService::class.java)) } catch (_: Exception) {}
        }

        val running get() = instance != null

        /** Hold the CPU awake (recording, saving) or let it sleep (only holding links). */
        fun setAwake(on: Boolean) {
            awake = on
            instance?.applyAwake()
        }

        fun update(ctx: Context, text: String) {
            lastText = text
            if (instance == null) return
            try { ctx.getSystemService(NotificationManager::class.java).notify(ID, build(ctx, text)) } catch (_: Exception) {}
        }

        private fun build(ctx: Context, text: String): Notification {
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val title = when (Hub.phase) {
                Hub.Phase.STARTING, Hub.Phase.RECORDING -> "Modal Field is recording"
                Hub.Phase.SAVING -> "Modal Field is saving"
                Hub.Phase.IDLE -> "Modal Field: devices connected"
            }
            return Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_field)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .build()
        }
    }

    private var wake: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Recording", NotificationManager.IMPORTANCE_LOW))
        val n = build(this, lastText)
        try {
            startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (_: Exception) {
            try { startForeground(ID, n) } catch (_: Exception) {}
        }
        instance = this
        applyAwake()
    }

    private fun applyAwake() {
        try {
            if (awake) {
                if (wake == null) wake = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ModalField:recording")
                    .apply { setReferenceCounted(false); acquire(12 * 60 * 60 * 1000L) }
            } else {
                wake?.release()
                wake = null
            }
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        instance = null
        try { wake?.release() } catch (_: Exception) {}
        wake = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
