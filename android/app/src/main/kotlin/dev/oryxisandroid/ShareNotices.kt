package dev.oryxisandroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import java.util.Date
import uniffi.oryxis_mobile.Share

/**
 * A notification for each share this phone knows of, until it ends. It says
 * the port and the time, and no name: it stays when the vault is locked.
 * Nothing runs for it, so it goes by the clock, not by the server.
 */
class ShareNotices(private val context: Context, private val settings: Settings) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** [shares] is all there is on [hostId] now. */
    fun show(hostId: String, shares: List<Share>) {
        val now = shares.associateBy { "$hostId/${it.id}" }
        manager.activeNotifications.filter { it.id == NOTIFICATION && it.tag.startsWith("$hostId/") && it.tag !in now }
            .forEach { manager.cancel(it.tag, it.id) }
        if (now.isEmpty()) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.shares_channel), NotificationManager.IMPORTANCE_LOW),
        )
        now.forEach { (tag, share) -> manager.notify(tag, NOTIFICATION, notification(hostId, share)) }
    }

    private fun notification(hostId: String, share: Share): Notification {
        val left = share.secondsLeft.toLong() * 1000
        val end = System.currentTimeMillis() + left
        val until = DateFormat.getTimeFormat(context).format(Date(end))
        val link = share.link
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_globe)
            .setContentTitle(context.getString(R.string.share_notice, share.target.substringAfterLast(':')))
            .setContentText(context.getString(if (link == null) R.string.share_opening else R.string.share_until, until))
            .setContentIntent(toApp(hostId, null))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(LiveColor.Busy.argb)
            .setLargeIcon(LiveIcons(context).picture(R.drawable.ic_globe, LiveColor.Busy, null))
            .setCategory(Notification.CATEGORY_STATUS)
            .setWhen(end).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
            .setTimeoutAfter(left)
        if (link != null) {
            val copy = Intent(context, ShareReceiver::class.java).setIdentifier(share.id).putExtra(LINK, link)
            builder.addAction(
                action(R.string.share_copy, R.drawable.ic_copy, PendingIntent.getBroadcast(context, 0, copy, FLAGS)),
            )
        }
        // The app, not a service: it takes a login, and that the vault.
        builder.addAction(action(R.string.share_stop, R.drawable.ic_close, toApp(hostId, share.id)))
        if (settings.liveMode.value != LiveMode.Off) {
            builder.addExtras(Bundle().apply { putBoolean(SessionService.REQUEST_PROMOTED, true) })
            // The first Android 16 only takes coloured ones.
            if (Build.VERSION.SDK_INT >= 36 && !builder.build().hasPromotableCharacteristics()) builder.setColorized(true)
        }
        return builder.build()
    }

    private fun action(name: Int, icon: Int, what: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(context, icon), context.getString(name), what)
            .apply { if (Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }.build()

    /** To the shares of [hostId]; with [stop], ending that one. */
    private fun toApp(hostId: String, stop: String?): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java).setAction(MainActivity.SHARES).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.OURS, settings.ours)
            .putExtra(MainActivity.HOST, hostId).putExtra(STOP, stop).setIdentifier("$hostId/$stop"),
        FLAGS,
    )

    companion object {
        const val STOP = "stop"
        const val LINK = "link"
        private const val CHANNEL = "shares"
        private const val NOTIFICATION = 2
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }
}

/** Copies the link of a share from its notification. */
class ShareReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra(ShareNotices.LINK)?.let(context.model::copy)
    }
}
