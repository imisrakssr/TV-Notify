package com.israk.tvnotify.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import com.israk.tvnotify.App
import com.israk.tvnotify.R
import com.israk.tvnotify.common.Notif
import com.israk.tvnotify.common.Privacy
import com.israk.tvnotify.common.Proto
import com.israk.tvnotify.phone.Apps.toBitmap
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

/**
 * Reads the phone's notifications and forwards the useful ones to the TV.
 * Android keeps this service bound, so it also keeps [PhoneLink] alive without a foreground service.
 */
class NotifyListener : NotificationListenerService() {

    companion object {
        @Volatile var bound = false
            private set

        fun isEnabled(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = ComponentName(ctx, NotifyListener::class.java).flattenToString()
            return flat.split(':').any { it.equals(me, ignoreCase = true) }
        }

        private val SKIP_CATEGORIES = setOf(
            Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SERVICE, Notification.CATEGORY_STATUS,
        )
        private val DIALERS = setOf(
            "com.google.android.dialer", "com.android.dialer", "com.android.incallui", "com.samsung.android.incallui",
            "com.android.server.telecom", "com.oneplus.dialer", "com.miui.voip", "com.android.phone",
        )
    }

    /** key → what was sent, so updates that change nothing aren't sent again and removals reach the TV. */
    private val sentSig = LinkedHashMap<String, String>()

    override fun onListenerConnected() {
        bound = true
        PhoneLink.start()
        PhoneLink.changed()
    }

    override fun onListenerDisconnected() {
        bound = false
        PhoneLink.changed()
        runCatching { requestRebind(ComponentName(this, NotifyListener::class.java)) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        runCatching { forward(sbn) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sentSig.remove(sbn.key) != null) PhoneLink.send(Proto.obj("remove", "key" to sbn.key))
    }

    private fun forward(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        if (pkg == packageName) return
        if (PhoneLink.state != PhoneLink.State.CONNECTED || PhonePrefs.isPaused) return
        if (pkg in PhonePrefs.blocked) return

        val n = sbn.notification
        val ex = n.extras
        val isCall = n.category == Notification.CATEGORY_CALL || (pkg in DIALERS && sbn.isOngoing && n.fullScreenIntent != null)
        if (isCall) {
            // CallStyle (Android 12+): 1 incoming, 2 ongoing, 3 screening
            val incoming = when (ex.getInt("android.callType", -1)) {
                1, 3 -> true
                2 -> false
                else -> n.fullScreenIntent != null
            }
            if (!incoming) {
                // answered or ongoing: take the ringing card off the TV
                if (sentSig.remove(sbn.key) != null) PhoneLink.send(Proto.obj("remove", "key" to sbn.key))
                return
            }
        } else {
            if (sbn.isOngoing || !sbn.isClearable) return
            if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
            if (n.category in SKIP_CATEGORIES) return
            if (ex.containsKey(Notification.EXTRA_MEDIA_SESSION)) return
            if (ex.getString(Notification.EXTRA_TEMPLATE)?.contains("MediaStyle") == true) return
            val rank = Ranking()
            if (currentRanking?.getRanking(sbn.key, rank) == true && rank.importance <= NotificationManager.IMPORTANCE_MIN) return
        }

        var title = (ex.getCharSequence(Notification.EXTRA_TITLE) ?: ex.getCharSequence(Notification.EXTRA_TITLE_BIG))?.toString().orEmpty()
        val conv = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        var text = lastMessage(ex)
            ?: (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()
            ?: ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.lastOrNull()?.toString()
            ?: ""
        if (!conv.isNullOrBlank() && conv != title) title = if (title.isBlank()) conv else "$title · $conv"
        if (isCall && text.isBlank()) text = "Incoming call"
        title = title.trim().take(140)
        text = text.trim().take(1200)
        if (title.isBlank() && text.isBlank()) return

        val sig = "$title\u0000$text"
        if (sentSig[sbn.key] == sig) return
        sentSig.remove(sbn.key)
        sentSig[sbn.key] = sig
        while (sentSig.size > 200) sentSig.remove(sentSig.keys.first())

        val content = PhonePrefs.content
        val raw = Notif(
            key = sbn.key,
            pkg = pkg,
            app = Apps.label(this, pkg),
            title = title,
            text = text,
            call = isCall,
            time = sbn.postTime,
            avatar = if (content == Proto.CONTENT_APP) null else avatar(n),
        )
        PhoneLink.send(Privacy.apply(raw, content, PhonePrefs.hideOtp).toJson())
        PhoneLink.sent++
    }

    /** Newest message of a MessagingStyle notification (WhatsApp, Messenger, SMS…). */
    private fun lastMessage(ex: Bundle): String? {
        @Suppress("DEPRECATION")
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val last = msgs.lastOrNull() as? Bundle ?: return null
        return last.getCharSequence("text")?.toString()?.takeIf { it.isNotBlank() }
    }

    /** Sender or caller picture (the notification's large icon), as a small JPEG. */
    private fun avatar(n: Notification): String? = runCatching {
        val d = n.getLargeIcon()?.loadDrawable(this) ?: return null
        val bmp = d.toBitmap(96)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos)
        Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()
}

/** The optional ongoing "Connected to TV" notification on the phone, with Pause / Resume. */
object StatusNotif {
    private const val ID = 11
    private const val CHANNEL = "status"

    fun update() {
        val ctx = App.instance
        if (App.isTv(ctx)) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!PhonePrefs.showStatus || PhonePrefs.token == null || !NotifyListener.bound) { nm.cancel(ID); return }
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Connection status", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
        val tv = PhonePrefs.tvName ?: "TV"
        val paused = PhonePrefs.isPaused
        val text = when (PhoneLink.state) {
            PhoneLink.State.CONNECTED -> if (paused) "Paused" + pausedLabel() else "Sending notifications to $tv"
            PhoneLink.State.STOPPED -> "Disconnected"
            PhoneLink.State.NOT_PAIRED -> "Not paired"
            else -> "Looking for $tv…"
        }
        val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, PhoneActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (PhoneLink.state == PhoneLink.State.CONNECTED) "Connected to $tv" else "TV Notify")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
        if (PhoneLink.state == PhoneLink.State.STOPPED) b.addAction(action(ctx, "reconnect", "Reconnect"))
        else if (paused) b.addAction(action(ctx, "resume", "Resume"))
        else b.addAction(action(ctx, "pause", "Pause"))
        nm.notify(ID, b.build())
        // come back when a timed pause ends, so the text is right
        App.main.removeCallbacks(refresh)
        val until = PhonePrefs.pausedUntil
        if (paused && until != Long.MAX_VALUE) App.main.postDelayed(refresh, until - System.currentTimeMillis() + 500)
    }

    private val refresh = Runnable { PhoneLink.changed() }

    fun pausedLabel(): String {
        val u = PhonePrefs.pausedUntil
        return if (u == Long.MAX_VALUE) "" else " until " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(u))
    }

    private fun action(ctx: Context, what: String, label: String): Notification.Action {
        val pi = PendingIntent.getBroadcast(ctx, what.hashCode(), Intent(ctx, ActionReceiver::class.java).setAction(what),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, label, pi).build()
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "pause" -> PhonePrefs.pausedUntil = Long.MAX_VALUE
            "resume" -> PhonePrefs.pausedUntil = 0L
            "reconnect" -> { PhonePrefs.stopped = false; PhonePrefs.stopAt = 0L; PhoneLink.start() }
        }
        PhoneLink.changed()
    }
}
