package dev.oryxisandroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Keeps the process running while a connection is open, and says so. */
class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var latest = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First, whatever the intent: the system kills an app whose service
        // was started for the foreground and did not go there.
        startForeground(NOTIFICATION, notification(1))
        val first = latest == 0
        latest = startId
        if (intent?.action == DISCONNECT) model.disconnectAll()
        if (first) {
            scope.launch {
                model.live.collect { count ->
                    if (count > 0) {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(count))
                    } else {
                        // Refused when a newer start is on its way.
                        stopSelfResult(latest)
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() = scope.cancel()

    private fun notification(count: Int): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.sessions_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnect = PendingIntent.getService(
            this, 0, Intent(this, SessionService::class.java).setAction(DISCONNECT), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(resources.getQuantityString(R.plurals.sessions_open, count, count))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.disconnect_all), disconnect).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val DISCONNECT = "disconnect"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SessionService::class.java))
        }
    }
}
