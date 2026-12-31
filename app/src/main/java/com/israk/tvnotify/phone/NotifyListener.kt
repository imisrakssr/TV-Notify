package com.israk.tvnotify.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.israk.tvnotify.App
import com.israk.tvnotify.R
import com.israk.tvnotify.common.Notif
import com.israk.tvnotify.common.Privacy
import com.israk.tvnotify.common.Proto
import com.israk.tvnotify.common.Trace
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
        @Volatile var instance: NotifyListener? = null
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
        Trace.log("notification listener connected")
        bound = true
        instance = this
        requestCount()
        PhoneLink.start()
        PhoneLink.changed()
    }

    override fun onListenerDisconnected() {
        Trace.log("notification listener disconnected by Android")
        bound = false
        instance = null
        PhoneLink.changed()
        runCatching { requestRebind(ComponentName(this, NotifyListener::class.java)) }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        runCatching { forward(sbn) }
        requestCount()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sentSig.remove(sbn.key) != null) PhoneLink.send(Proto.obj("remove", "key" to sbn.key))
        requestCount()
    }

    private val countNow = Runnable {
        val n = runCatching { activeNotifications?.count { !isCall(it) && eligible(it) } ?: 0 }.getOrDefault(0)
        PhoneLink.sendIfConnected(Proto.obj("count", "n" to n))
    }

    /** Sends the number of notifications still in the panel (the TV's bell counter), a moment after changes settle. */
    fun requestCount() {
        App.main.removeCallbacks(countNow)
        App.main.postDelayed(countNow, 400)
    }

    private fun isCall(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        return n.category == Notification.CATEGORY_CALL || (sbn.packageName in DIALERS && sbn.isOngoing && n.fullScreenIntent != null)
    }

    /** Is this a normal notification worth showing on the TV (and counting)? */
    private fun eligible(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName
        if (pkg == packageName || pkg in PhonePrefs.blocked) return false
        val n = sbn.notification
        val ex = n.extras
        if (sbn.isOngoing || !sbn.isClearable) return false
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false
        if (n.category in SKIP_CATEGORIES) return false
        if (ex.containsKey(Notification.EXTRA_MEDIA_SESSION)) return false
        if (ex.getString(Notification.EXTRA_TEMPLATE)?.contains("MediaStyle") == true) return false
        val rank = Ranking()
        if (currentRanking?.getRanking(sbn.key, rank) == true) {
            if (rank.importance <= NotificationManager.IMPORTANCE_MIN) return false
            // "Silent" on the phone = low importance
            if (PhonePrefs.skipSilent && rank.importance <= NotificationManager.IMPORTANCE_LOW) return false
        }
        return ex.getCharSequence(Notification.EXTRA_TITLE) != null || ex.getCharSequence(Notification.EXTRA_TEXT) != null
    }

    private fun forward(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        if (pkg == packageName) return
        if (PhonePrefs.token == null || PhonePrefs.stopped || PhonePrefs.isPaused) return
        if (pkg in PhonePrefs.blocked) return

        val n = sbn.notification
        val ex = n.extras
        val call = isCall(sbn)
        if (call) {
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
        } else if (!eligible(sbn)) {
            // e.g. silenced on the phone: take it off the TV too if it was shown before
            if (sentSig.remove(sbn.key) != null) PhoneLink.send(Proto.obj("remove", "key" to sbn.key))
            return
        }

        val shortTitle = filled(ex, Notification.EXTRA_TITLE)
        val bigTitle = filled(ex, Notification.EXTRA_TITLE_BIG)
        // the expanded title can hold the whole sentence ("Rahim reacted to your photo") when the short one is only the name
        var title = (if (shortTitle != null && bigTitle != null && bigTitle.startsWith(shortTitle)) bigTitle else shortTitle ?: bigTitle).orEmpty()
        val conv = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        // apps may leave any of these empty, so an empty one never hides the next
        var text = lastMessage(ex)
            ?: filled(ex, Notification.EXTRA_BIG_TEXT)
            ?: filled(ex, Notification.EXTRA_TEXT)
            ?: ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.lastOrNull { !it.isNullOrBlank() }?.toString()
            ?: ""
        if (!call && (text.isBlank() || text.trim() == title.trim())) {
            val known = setOf(title.trim(), Apps.label(this, pkg))
            text = n.tickerText?.toString()?.trim()?.takeIf { it.isNotEmpty() && it !in known }
                ?: drawnText(n, known)
                ?: ""
        }
        if (!conv.isNullOrBlank() && conv != title) title = if (title.isBlank()) conv else "$title · $conv"
        if (call && text.isBlank()) text = "Incoming call"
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
            call = call,
            time = sbn.postTime,
            avatar = if (content == Proto.CONTENT_APP) null else avatar(n),
        )
        // lengths only, never the content: shows where an app puts its text
        fun len(key: String) = ex.getCharSequence(key)?.length ?: -1
        Trace.log("forward ${if (call) "call" else "notification"} from $pkg (link ${PhoneLink.state}; sent ${title.length}/${text.length}; " +
            "title ${len(Notification.EXTRA_TITLE)} bigTitle ${len(Notification.EXTRA_TITLE_BIG)} text ${len(Notification.EXTRA_TEXT)} " +
            "bigText ${len(Notification.EXTRA_BIG_TEXT)} ticker ${n.tickerText?.length ?: -1})")
        PhoneLink.send(Privacy.apply(raw, content, PhonePrefs.hideOtp).toJson())
        PhoneLink.sent++
    }

    private fun filled(ex: Bundle, key: String): String? = ex.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }

    /** Last resort for apps that draw their own notification layout: the longest text visible in it. */
    @Suppress("DEPRECATION")
    private fun drawnText(n: Notification, known: Set<String>): String? {
        for (rv in listOfNotNull(n.contentView, n.bigContentView)) {
            val found = ArrayList<String>()
            runCatching { collectText(rv.apply(this, FrameLayout(this)), found) }
            found.map { it.trim() }.filter { it.length > 5 && it !in known }.maxByOrNull { it.length }?.let { return it }
        }
        return null
    }

    private fun collectText(v: View, into: MutableList<String>) {
        if (v.visibility != View.VISIBLE) return
        if (v is TextView) into.add(v.text?.toString().orEmpty())
        if (v is ViewGroup) for (i in 0 until v.childCount) collectText(v.getChildAt(i), into)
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

/**
 * The phone's ongoing "Connected to TV" notification (with Pause / Resume). Android needs it for the foreground
 * service that keeps the connection alive while the app is in the background; "Show connected notification" Off
 * moves it to a silent, collapsed channel instead.
 */
object StatusNotif {
    const val ID = 11
    private const val CHANNEL = "status"
    private const val CHANNEL_QUIET = "status_quiet"

    fun build(ctx: Context): Notification {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Connection status", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(CHANNEL_QUIET, "Connection (hidden)", NotificationManager.IMPORTANCE_MIN).apply {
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
        val b = Notification.Builder(ctx, if (PhonePrefs.showStatus) CHANNEL else CHANNEL_QUIET)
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
        return b.build()
    }

    fun update() {
        val ctx = App.instance
        if (App.isTv(ctx)) return
        PhoneService.sync(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (!PhoneService.running) { nm.cancel(ID); return }
        if (Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) runCatching { nm.notify(ID, build(ctx)) }
        // come back when a timed pause ends, so the text is right
        App.main.removeCallbacks(refresh)
        val until = PhonePrefs.pausedUntil
        if (PhonePrefs.isPaused && until != Long.MAX_VALUE) App.main.postDelayed(refresh, until - System.currentTimeMillis() + 500)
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

/**
 * Keeps the app in the foreground while it is paired, so Android (and phone makers' battery savers) don't freeze
 * the connection to the TV when the app is minimised or the screen is off.
 */
class PhoneService : Service() {
    companion object {
        @Volatile var running = false
            private set

        fun sync(ctx: Context) {
            val want = !App.isTv(ctx) && PhonePrefs.token != null && !PhonePrefs.stopped
            if (want && !running) runCatching { ctx.startForegroundService(Intent(ctx, PhoneService::class.java)) }
            else if (!want && running) runCatching { ctx.stopService(Intent(ctx, PhoneService::class.java)) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                startForeground(StatusNotif.ID, StatusNotif.build(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(StatusNotif.ID, StatusNotif.build(this))
        }.isSuccess
        if (!ok) { Trace.log("foreground service refused by Android"); stopSelf(); return }
        Trace.log("foreground service started")
        running = true
        PhoneLink.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        Trace.log("foreground service stopped")
        running = false
        PhoneLink.changed()
        super.onDestroy()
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
