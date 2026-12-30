package dev.oryxisandroid

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import uniffi.oryxis_mobile.BackupService

/** Keeps the process running while a connection is open or a sign-in waits
 *  for the browser, and says so. */
class SessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var latest = 0
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // First, whatever the intent: the system kills an app whose service
        // was started for the foreground and did not go there.
        startForeground(NOTIFICATION, notification(Shown(LiveStatus(1), null, model.settings.liveMode.value, true)))
        latest = startId
        when (intent?.action) {
            DISCONNECT -> model.disconnectAll()
            CANCEL -> model.cancelTransfers()
            FORGET -> model.forgetLost()
        }
        // Anew each time: a start that came while the last connection ended
        // had refused the stop, and nothing would try it again.
        watching?.cancel()
        watching = scope.launch {
            combine(model.live, model.signingIn, model.settings.liveMode, screenLocked(), ::Shown)
                // Only the newest, and not more often than the system draws it.
                .conflate().collect { now ->
                    if (now.live.connections > 0 || now.signIn != null || now.live.lost != null) {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(now))
                        delay(UPDATE_MILLIS)
                    } else {
                        since = 0
                        // Refused when a newer start is on its way.
                        stopSelfResult(latest)
                    }
                }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() = scope.cancel()

    private class Shown(val live: LiveStatus, val signIn: BackupService?, val mode: LiveMode, val locked: Boolean)

    /** When the first of the connections was opened. */
    private var since = 0L

    /** Whether the phone itself is locked, when anyone may look at it. */
    private fun screenLocked(): Flow<Boolean> = callbackFlow {
        val keyguard = getSystemService(KeyguardManager::class.java)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(intent.action == Intent.ACTION_SCREEN_OFF || keyguard.isKeyguardLocked)
            }
        }
        trySend(keyguard.isKeyguardLocked)
        registerReceiver(
            receiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
        )
        awaitClose { unregisterReceiver(receiver) }
    }.distinctUntilChanged()

    private fun notification(now: Shown): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.sessions_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val count = now.live.connections
        val copying = now.live.copying
        val named = now.mode == LiveMode.Full && !now.locked
        val hosts = if (named) now.live.hosts else emptyList()
        val connections = resources.getQuantityString(R.plurals.sessions_open, count, count)
        if (count == 0) since = 0 else if (since == 0L) since = System.currentTimeMillis()
        val lost = now.live.lost

        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(getColor(R.color.notification))
            .setCategory(if (now.live.copying != null) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_SERVICE)
        if (count == 0 && now.signIn != null) {
            builder.setContentTitle(getString(R.string.waiting_for_browser, nameOf(now.signIn)))
                .addAction(action(R.string.cancel, R.drawable.ic_close, DISCONNECT))
        } else if (lost != null) {
            // The whole of it reconnects, not only the button.
            val again = PendingIntent.getActivity(
                this, 1,
                Intent(this, MainActivity::class.java).setAction(MainActivity.RECONNECT)
                    .putExtra(MainActivity.HOST, lost.hostId)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val name = if (named) lost.name else ""
            builder.setContentTitle(
                if (name.isEmpty()) getString(R.string.disconnected) else getString(R.string.disconnected_from, name),
            )
                .setContentText(getString(R.string.tap_to_reconnect))
                .setContentIntent(again)
                .addAction(action(R.string.reconnect, R.drawable.ic_refresh, again))
                .addAction(action(R.string.dismiss, R.drawable.ic_close, FORGET))
            if (Build.VERSION.SDK_INT >= 36) builder.setShortCriticalText(getString(R.string.disconnected))
        } else if (copying != null) {
            val percent = copying.percent
            builder.setContentTitle(
                when {
                    copying.count > 1 -> resources.getQuantityString(R.plurals.copying_files, copying.count, copying.count)
                    named && copying.name.isNotEmpty() -> copying.name
                    else -> getString(if (copying.upload) R.string.live_uploading else R.string.live_downloading)
                },
            )
                .setContentText(hosts.singleOrNull() ?: connections)
                .addAction(action(R.string.cancel_transfers, R.drawable.ic_close, CANCEL))
            if (Build.VERSION.SDK_INT >= 36) {
                builder.setStyle(
                    Notification.ProgressStyle().setProgress(percent ?: 0).setProgressIndeterminate(percent == null),
                )
                if (percent != null) builder.setShortCriticalText(getString(R.string.percent, percent))
            } else {
                builder.setProgress(100, percent ?: 0, percent == null)
            }
        } else {
            builder.setContentTitle(hosts.singleOrNull() ?: connections)
                .setContentText(if (hosts.size == 1) connections else hosts.joinToString().ifEmpty { null })
                // How long, which is also what stands beside the camera.
                .setWhen(since).setShowWhen(true).setUsesChronometer(true)
                .addAction(action(R.string.disconnect_all, R.drawable.ic_close, DISCONNECT))
        }
        if (now.mode != LiveMode.Off) {
            // Older systems do not know it, and show what they always did.
            builder.addExtras(Bundle().apply { putBoolean(REQUEST_PROMOTED, true) })
            // The first Android 16 only takes coloured ones, and those after
            // it only plain ones: so ask the one that is there.
            if (Build.VERSION.SDK_INT >= 36 && !builder.build().hasPromotableCharacteristics()) {
                builder.setColorized(true)
            }
        }
        return builder.build()
    }

    private fun action(@StringRes name: Int, @DrawableRes icon: Int, what: String) = action(
        name, icon,
        PendingIntent.getService(
            this, 0, Intent(this, SessionService::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE,
        ),
    )

    private fun action(@StringRes name: Int, @DrawableRes icon: Int, what: PendingIntent): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), getString(name), what).build()

    companion object {
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val DISCONNECT = "disconnect"
        private const val CANCEL = "cancel"
        private const val FORGET = "forget"

        /** The system drops what comes faster. */
        private const val UPDATE_MILLIS = 1000L

        /** Asks for a place around the camera and in the status bar
         *  (Android 16's live updates). The constant for it is only in the
         *  support library. */
        const val REQUEST_PROMOTED = "android.requestPromotedOngoing"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, SessionService::class.java))
        }
    }
}
