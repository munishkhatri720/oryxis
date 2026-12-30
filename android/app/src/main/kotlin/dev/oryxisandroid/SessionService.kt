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
import uniffi.oryxis_mobile.FileKind
import uniffi.oryxis_mobile.HostBrand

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
    private val icons by lazy { LiveIcons(this) }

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
        // A name can be an address. The title and the like go through here.
        val streamer = model.streamer()
        fun covered(text: String) = streamer?.hide(text) ?: text
        val hosts = if (named) now.live.hosts.map(::covered) else emptyList()
        val connections = resources.getQuantityString(R.plurals.sessions_open, count, count)
        val lost = now.live.lost
        val copied = now.live.copied
        val doing = if (named) now.live.doing?.let { it.called(covered(it.name)) } else now.live.doing?.nameless()?.let {
            if (it is Doing.Watching && now.mode != LiveMode.Full) it.copy(latest = null) else it
        }
        // Beside a file or a shell: that there is more.
        val more = if (count > 1) connections else null
        pace.see(copying, SystemClock.elapsedRealtime())

        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(toApp(null, null))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(if (copying != null) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_SERVICE)
        // The logo of a server tells about it too.
        fun brand(id: String?) = if (named) model.ui.value.library.hosts.find { it.id == id }?.brand else null
        if (count == 0 && now.signIn != null) {
            builder.wear(R.drawable.ic_cloud, LiveColor.Busy, null)
                .setContentTitle(getString(R.string.waiting_for_browser, nameOf(now.signIn)))
                .addAction(action(R.string.cancel, R.drawable.ic_close, DISCONNECT))
        } else if (lost != null) {
            // The whole of it reconnects, not only the button.
            val again = toApp(lost.what, lost.hostId)
            val name = if (named) covered(lost.name) else ""
            builder.wear(R.drawable.ic_warning, LiveColor.Trouble, brand(lost.hostId))
                .setContentTitle(named(name, R.string.disconnected, R.string.disconnected_from))
                .setContentText(getString(R.string.tap_to_reconnect))
                .setContentIntent(again)
                .addAction(action(R.string.reconnect, R.drawable.ic_refresh, again))
                .addAction(action(R.string.dismiss, R.drawable.ic_close, FORGET))
            beside(builder, getString(R.string.disconnected))
        } else if (copying != null) {
            val icon = if (copying.upload) R.drawable.ic_upload else R.drawable.ic_download
            val color = if (copying.upload) LiveColor.Upload else LiveColor.Download
            builder.wear(icon, color, null)
                .setContentTitle(titleOf(copying.count, if (named) covered(copying.name) else "", copying.upload))
                .setContentText(details(copying))
                .setSubText(hosts.singleOrNull() ?: more)
                .addAction(action(R.string.cancel, R.drawable.ic_close, CANCEL))
            progress(builder, copying.percent, icon, color)
            copying.percent?.let { beside(builder, getString(R.string.percent, it)) }
        } else if (copied != null) {
            val well = copied.failed == 0
            builder.wear(if (well) R.drawable.ic_check else R.drawable.ic_warning, if (well) LiveColor.Done else LiveColor.Trouble, null)
                .setContentTitle(
                    if (copied.failed == 0) resources.getQuantityString(R.plurals.live_copied, copied.count, copied.count)
                    else resources.getQuantityString(R.plurals.live_not_copied, copied.failed, copied.failed),
                )
                .setContentText(if (named) covered(copied.name) else null)
                .addAction(action(R.string.dismiss, R.drawable.ic_close, FORGET))
            beside(builder, getString(if (copied.failed == 0) R.string.live_done else R.string.live_failed))
        } else if (doing != null) {
            val place = when (doing) {
                is Doing.Watching -> MainActivity.MONITOR
                is Doing.Browsing -> MainActivity.FILES
                else -> MainActivity.SHELL
            }
            builder.setContentIntent(toApp(place, doing.hostId)).setSubText(more)
            show(builder, doing, count, brand(doing.hostId), ::covered)
        } else {
            builder.wear(R.drawable.ic_terminal, LiveColor.Calm, null)
                .setContentTitle(hosts.singleOrNull() ?: connections)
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
        // Before Android 12 the system asks nobody to unlock the phone first.
        if (Build.VERSION.SDK_INT < 31 && now.locked) {
            builder.setActions(*builder.build().actions.orEmpty().filterNot { it.extras.getBoolean(UNLOCKED) }.toTypedArray())
        }
        return builder.build()
    }

    private fun show(builder: Notification.Builder, doing: Doing, count: Int, brand: HostBrand?, covered: (String) -> String) {
        val hostId = doing.hostId
        when (doing) {
            is Doing.Asking -> {
                builder.wear(R.drawable.ic_keyboard, LiveColor.Ask, brand)
                    .setContentTitle(named(doing.name, R.string.live_asks, R.string.live_asks_on))
                    .setContentText(getString(R.string.live_asks_help))
                    .addAction(action(R.string.live_answer, R.drawable.ic_keyboard, toApp(MainActivity.SHELL, hostId)))
                beside(builder, getString(R.string.live_input))
            }
            is Doing.Running -> {
                builder.wear(R.drawable.ic_terminal, LiveColor.Busy, brand)
                    .setContentTitle(named(doing.name, R.string.live_running, R.string.live_running_on))
                    .setContentText(getString(R.string.live_running_help))
                    // For how long, which also stands beside the camera
                    // when the program does not print how far it is.
                    .setWhen(doing.since).setShowWhen(true).setUsesChronometer(true)
                    .addAction(action(R.string.live_stop, R.drawable.ic_close, STOP, hostId))
                doing.percent?.let {
                    progress(builder, it, R.drawable.ic_terminal, LiveColor.Busy)
                    beside(builder, getString(R.string.percent, it))
                }
            }
            is Doing.Finished -> {
                builder.wear(R.drawable.ic_check, LiveColor.Done, brand)
                    .setContentTitle(named(doing.name, R.string.live_finished, R.string.live_finished_on))
                    .setContentText(getString(R.string.live_took, DateUtils.formatElapsedTime(doing.seconds)))
                    .addAction(action(R.string.live_open, R.drawable.ic_terminal, toApp(MainActivity.SHELL, hostId)))
                beside(builder, getString(R.string.live_done))
            }
            is Doing.Waiting -> {
                val told = doing.numbers
                builder.wear(R.drawable.ic_monitor, colorOf(told), brand)
                    .setContentTitle(doing.name.ifEmpty { resources.getQuantityString(R.plurals.sessions_open, count, count) })
                    .setContentText(parts(told).ifEmpty { getString(R.string.live_connected) })
                told?.cpu?.let { beside(builder, getString(R.string.live_cpu, it)) }
            }
            is Doing.Watching -> watched(builder, doing, brand)
            is Doing.Browsing -> browsed(builder, doing, brand, covered)
        }
        if (doing is Doing.Watching || doing is Doing.Browsing) {
            builder.addAction(action(R.string.live_shell, R.drawable.ic_terminal, toApp(MainActivity.SHELL, hostId)))
        }
        // Files go over SSH: there are none beside a Mosh or Telnet shell.
        if (doing !is Doing.Asking && doing.files) {
            builder.addAction(action(R.string.files, R.drawable.ic_folder, toApp(MainActivity.FILES, hostId)))
        }
        if (doing is Doing.Waiting || doing is Doing.Watching || doing is Doing.Browsing) {
            builder.addAction(action(R.string.disconnect, R.drawable.ic_close, LEAVE, hostId))
        }
    }

    /** The worst of them gives the colour. */
    private fun colorOf(told: Numbers?) =
        LiveColor.ofLoad(listOfNotNull(told?.cpu, told?.memory, told?.disk).maxOrNull() ?: 0)

    private fun parts(told: Numbers?) = listOfNotNull(
        told?.cpu?.let { getString(R.string.live_cpu, it) },
        told?.memory?.let { getString(R.string.live_memory, it) },
        told?.disk?.let { getString(R.string.live_disk, it) },
    ).joinToString(" · ")

    private fun watched(builder: Notification.Builder, doing: Doing.Watching, brand: HostBrand?) {
        val told = doing.numbers
        val size = { bytes: ULong -> Formatter.formatShortFileSize(this, bytes.toLong()) }
        val short = parts(told).ifEmpty { getString(R.string.measuring) }
        val more = listOfNotNull(
            doing.latest?.network?.let { getString(R.string.live_network, size(it.received), size(it.sent)) },
            doing.latest?.load?.let { getString(R.string.live_load, it.one) },
            doing.latest?.uptimeSeconds?.let { getString(R.string.live_up, uptime(it.toLong())) },
        ).joinToString(" · ")
        builder.wear(R.drawable.ic_monitor, colorOf(told), brand)
            .setContentTitle(named(doing.name, R.string.live_watching, R.string.live_watching_on))
            .setContentText(short)
        if (more.isNotEmpty()) builder.setStyle(Notification.BigTextStyle().bigText("$short\n$more"))
        // The processor, unless something else is about to run out.
        when {
            told == null -> return
            (told.memory ?: 0) >= FULL -> beside(builder, getString(R.string.live_memory_short, told.memory))
            (told.disk ?: 0) >= FULL -> beside(builder, getString(R.string.live_disk, told.disk))
            told.cpu != null -> beside(builder, getString(R.string.live_cpu, told.cpu))
        }
    }

    private fun uptime(seconds: Long): String {
        val hours = seconds / 3600
        return if (hours >= 24) getString(R.string.days_hours, hours / 24, hours % 24)
        else getString(R.string.hours_minutes, hours, seconds / 60 % 60)
    }

    private fun browsed(builder: Notification.Builder, doing: Doing.Browsing, brand: HostBrand?, covered: (String) -> String) {
        val directory = doing.directory
        builder.wear(R.drawable.ic_folder_full, LiveColor.Files, brand)
        if (directory.path.isEmpty()) {
            builder.setContentTitle(named(doing.name, R.string.live_browsing, R.string.live_browsing_on))
            return
        }
        val (folders, files) = directory.files.partition { it.kind == FileKind.DIRECTORY }
        val bytes = files.sumOf { it.size.toLong() }
        val path = covered(directory.path)
        builder.setContentTitle(path)
            .setContentText(
                listOfNotNull(
                    doing.name.ifEmpty { null },
                    resources.getQuantityString(R.plurals.live_folders, folders.size, folders.size).takeIf { folders.isNotEmpty() },
                    resources.getQuantityString(R.plurals.live_files, files.size, files.size).takeIf { files.isNotEmpty() },
                    Formatter.formatShortFileSize(this, bytes).takeIf { bytes > 0 },
                    getString(R.string.live_empty).takeIf { directory.files.isEmpty() && !directory.busy },
                ).joinToString(" · "),
            )
        // The folder's own name, as much of it as there is room for.
        val last = path.trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
        beside(builder, if (last.length > BESIDE) last.take(BESIDE - 1) + "…" else last)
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

    /** The sign and the colour of what it tells; [brand] of the server. */
    private fun Notification.Builder.wear(@DrawableRes icon: Int, color: LiveColor, brand: HostBrand?) =
        setSmallIcon(icon).setColor(color.argb).setLargeIcon(icons.picture(icon, color, brand))

    private fun progress(builder: Notification.Builder, percent: Int?, @DrawableRes icon: Int, color: LiveColor) {
        if (Build.VERSION.SDK_INT >= 36) {
            builder.setStyle(
                Notification.ProgressStyle().setProgress(percent ?: 0).setProgressIndeterminate(percent == null)
                    .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100).setColor(color.argb)))
                    .setProgressTrackerIcon(Icon.createWithBitmap(icons.tracker(icon, color))),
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
            putExtra(MainActivity.OURS, model.settings.ours)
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
        .apply {
            extras.putBoolean(UNLOCKED, whenUnlocked)
            if (whenUnlocked && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
        }
        .build()

    companion object {
        private const val CHANNEL = "sessions"
        private const val NOTIFICATION = 1
        private const val DISCONNECT = "disconnect"
        private const val CANCEL = "cancel"
        private const val FORGET = "forget"
        private const val STOP = "stop"

        /** On an action: only for whoever can unlock the phone. */
        private const val UNLOCKED = "unlocked"
        private const val LEAVE = "leave"

        /** In percent: from there on it is worth a warning. */
        private const val FULL = 90

        /** Characters beside the camera. */
        private const val BESIDE = 10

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
