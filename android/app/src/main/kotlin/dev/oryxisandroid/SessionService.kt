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
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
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
            STOP -> intent.getStringExtra(MainActivity.HOST)?.let(model::interrupt)
            LEAVE -> intent.getStringExtra(MainActivity.HOST)?.let(model::disconnectHost)
        }
        // Anew each time: a start that came while the last connection ended
        // had refused the stop, and nothing would try it again.
        watching?.cancel()
        watching = scope.launch {
            combine(model.live, model.signingIn, model.settings.liveMode, screenLocked(), ::Shown)
                // Only the newest, and not more often than the system draws it.
                .conflate().collect { now ->
                    if (now.live.connections > 0 || now.live.copying != null || now.signIn != null || now.live.lost != null || now.live.copied != null) {
                        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(now))
                        delay(UPDATE_MILLIS)
                    } else {
                        // Refused when a newer start is on its way.
                        stopSelfResult(latest)
                    }
                }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() = scope.cancel()

    private class Shown(val live: LiveStatus, val signIn: BackupService?, val mode: LiveMode, val locked: Boolean)

    private val pace = Pace()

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
        val count = now.live.connections
        val copying = now.live.copying
        val named = now.mode == LiveMode.Full && !now.locked
        val hosts = if (named) now.live.hosts else emptyList()
        val connections = resources.getQuantityString(R.plurals.sessions_open, count, count)
        val lost = now.live.lost
        val copied = now.live.copied
        val doing = if (named) now.live.doing else now.live.doing?.nameless()
        // Beside a file or a shell: that there is more.
        val more = if (count > 1) connections else null
        pace.see(copying, SystemClock.elapsedRealtime())

        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(toApp(null, null))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setColor(getColor(R.color.notification))
            .setCategory(if (copying != null) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_SERVICE)
        if (count == 0 && now.signIn != null) {
            builder.setContentTitle(getString(R.string.waiting_for_browser, nameOf(now.signIn)))
                .addAction(action(R.string.cancel, R.drawable.ic_close, DISCONNECT))
        } else if (lost != null) {
            // The whole of it reconnects, not only the button.
            val again = toApp(MainActivity.SHELL, lost.hostId)
            val name = if (named) lost.name else ""
            builder.setContentTitle(named(name, R.string.disconnected, R.string.disconnected_from))
                .setContentText(getString(R.string.tap_to_reconnect))
                .setContentIntent(again)
                .addAction(action(R.string.reconnect, R.drawable.ic_refresh, again))
                .addAction(action(R.string.dismiss, R.drawable.ic_close, FORGET))
            beside(builder, getString(R.string.disconnected))
        } else if (copying != null) {
            val icon = if (copying.upload) R.drawable.ic_upload else R.drawable.ic_download
            builder.setSmallIcon(icon)
                .setContentTitle(titleOf(copying.count, if (named) copying.name else "", copying.upload))
                .setContentText(details(copying))
                .setSubText(hosts.singleOrNull() ?: more)
                .addAction(action(R.string.cancel, R.drawable.ic_close, CANCEL))
            progress(builder, copying.percent, icon)
            copying.percent?.let { beside(builder, getString(R.string.percent, it)) }
        } else if (copied != null) {
            builder.setSmallIcon(if (copied.failed == 0) R.drawable.ic_check else R.drawable.ic_warning)
                .setContentTitle(
                    if (copied.failed == 0) resources.getQuantityString(R.plurals.live_copied, copied.count, copied.count)
                    else resources.getQuantityString(R.plurals.live_not_copied, copied.failed, copied.failed),
                )
                .setContentText(if (named) copied.name else null)
                .addAction(action(R.string.dismiss, R.drawable.ic_close, FORGET))
            beside(builder, getString(if (copied.failed == 0) R.string.live_done else R.string.live_failed))
        } else if (doing != null) {
            builder.setContentIntent(toApp(MainActivity.SHELL, doing.hostId)).setSubText(more)
            show(builder, doing, count)
        } else {
            builder.setContentTitle(hosts.singleOrNull() ?: connections)
                .setContentText(if (hosts.size > 1) hosts.joinToString() else getString(R.string.live_connected))
                .addAction(action(if (count > 1) R.string.disconnect_all else R.string.disconnect, R.drawable.ic_close, DISCONNECT))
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

    private fun show(builder: Notification.Builder, doing: Doing, count: Int) {
        val hostId = doing.hostId
        when (doing) {
            is Doing.Asking -> {
                builder.setSmallIcon(R.drawable.ic_keyboard)
                    .setContentTitle(named(doing.name, R.string.live_asks, R.string.live_asks_on))
                    .setContentText(getString(R.string.live_asks_help))
                    .addAction(action(R.string.live_answer, R.drawable.ic_keyboard, toApp(MainActivity.SHELL, hostId)))
                beside(builder, getString(R.string.live_input))
            }
            is Doing.Running -> {
                builder.setContentTitle(named(doing.name, R.string.live_running, R.string.live_running_on))
                    .setContentText(getString(R.string.live_running_help))
                    // For how long, which also stands beside the camera
                    // when the program does not print how far it is.
                    .setWhen(doing.since).setShowWhen(true).setUsesChronometer(true)
                    .addAction(action(R.string.live_stop, R.drawable.ic_close, STOP, hostId))
                doing.percent?.let {
                    progress(builder, it, R.drawable.ic_terminal)
                    beside(builder, getString(R.string.percent, it))
                }
            }
            is Doing.Finished -> {
                builder.setSmallIcon(R.drawable.ic_check)
                    .setContentTitle(named(doing.name, R.string.live_finished, R.string.live_finished_on))
                    .setContentText(getString(R.string.live_took, DateUtils.formatElapsedTime(doing.seconds)))
                    .addAction(action(R.string.live_open, R.drawable.ic_terminal, toApp(MainActivity.SHELL, hostId)))
                beside(builder, getString(R.string.live_done))
            }
            is Doing.Waiting -> {
                val told = doing.numbers
                val lines = listOfNotNull(
                    told?.cpu?.let { getString(R.string.live_cpu, it) },
                    told?.memory?.let { getString(R.string.live_memory, it) },
                    told?.disk?.let { getString(R.string.live_disk, it) },
                )
                builder.setContentTitle(doing.name.ifEmpty { resources.getQuantityString(R.plurals.sessions_open, count, count) })
                    .setContentText(lines.joinToString(" · ").ifEmpty { getString(R.string.live_connected) })
                told?.cpu?.let {
                    builder.setSmallIcon(R.drawable.ic_monitor)
                    beside(builder, getString(R.string.live_cpu, it))
                }
            }
        }
        // Files go over SSH: there are none beside a Mosh or Telnet shell.
        if (doing !is Doing.Asking && doing.files) {
            builder.addAction(action(R.string.files, R.drawable.ic_folder, toApp(MainActivity.FILES, hostId)))
        }
        if (doing is Doing.Waiting) {
            builder.addAction(action(R.string.disconnect, R.drawable.ic_close, LEAVE, hostId))
        }
    }

    private fun named(name: String, @StringRes without: Int, @StringRes with: Int): String =
        if (name.isEmpty()) getString(without) else getString(with, name)

    private fun titleOf(count: Int, name: String, upload: Boolean): String = when {
        count > 1 -> resources.getQuantityString(R.plurals.copying_files, count, count)
        name.isNotEmpty() -> name
        else -> getString(if (upload) R.string.live_uploading else R.string.live_downloading)
    }

    /** "64 MB of 100 MB · 12 MB/s · 0:03 left" */
    private fun details(copying: Copying): String {
        if (copying.total <= 0) return getString(R.string.live_counting)
        val size = { bytes: Long -> Formatter.formatShortFileSize(this, bytes) }
        return listOfNotNull(
            getString(R.string.live_of, size(copying.bytes), size(copying.total)),
            pace.speed.takeIf { it > 0 }?.let { getString(R.string.live_speed, size(it)) },
            pace.secondsLeft(copying)?.let { getString(R.string.live_left, DateUtils.formatElapsedTime(it)) },
        ).joinToString(" · ")
    }

    private fun progress(builder: Notification.Builder, percent: Int?, @DrawableRes icon: Int) {
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setStyle(
                Notification.ProgressStyle().setProgress(percent ?: 0).setProgressIndeterminate(percent == null)
                    .setProgressTrackerIcon(Icon.createWithResource(this, icon)),
            )
        } else {
            builder.setProgress(100, percent ?: 0, percent == null)
        }
    }

    /** What stands beside the camera: a word, the system has room for no more. */
    private fun beside(builder: Notification.Builder, text: String) {
        if (Build.VERSION.SDK_INT >= 36) builder.setShortCriticalText(text)
    }

    /** Opens the app, at a host's shell or files when [what] says so. The
     *  address only tells the intents apart; without it they would be one. */
    private fun toApp(what: String?, hostId: String?): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).setAction(what).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).apply {
            if (hostId != null) putExtra(MainActivity.HOST, hostId).setIdentifier(hostId)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(@StringRes name: Int, @DrawableRes icon: Int, what: String, hostId: String? = null) = action(
        name, icon,
        PendingIntent.getService(
            this, 0,
            Intent(this, SessionService::class.java).setAction(what).putExtra(MainActivity.HOST, hostId).setIdentifier(hostId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ),
        // Whoever holds the locked phone does not get to end what runs.
        whenUnlocked = true,
    )

    private fun action(
        @StringRes name: Int, @DrawableRes icon: Int, what: PendingIntent, whenUnlocked: Boolean = false,
    ): Notification.Action = Notification.Action.Builder(Icon.createWithResource(this, icon), getString(name), what)
        .apply { if (whenUnlocked && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }
        .build()

    companion object {
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val DISCONNECT = "disconnect"
        private const val CANCEL = "cancel"
        private const val FORGET = "forget"
        private const val STOP = "stop"
        private const val LEAVE = "leave"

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
