package com.israk.tvnotify.tv

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.israk.tvnotify.App
import com.israk.tvnotify.BuildConfig
import com.israk.tvnotify.common.Form
import com.israk.tvnotify.common.Proto
import com.israk.tvnotify.common.Row
import com.israk.tvnotify.common.Trace
import com.israk.tvnotify.common.Ui
import com.israk.tvnotify.common.UpdateDialog
import com.israk.tvnotify.common.Updater

/** TV home: connection status + pairing QR on the left, all receiver settings on the right (D-pad friendly). */
class TvActivity : Activity() {

    companion object {
        /** While this screen is open, test / preview toasts never take the remote's focus. */
        @Volatile var isOpen = false
            private set
    }

    private lateinit var form: Form
    private lateinit var statusDot: TextView
    private lateinit var statusText: TextView
    private lateinit var statusSub: TextView
    private lateinit var qr: ImageView
    private lateinit var pinText: TextView
    private lateinit var addrText: TextView
    private lateinit var overlayRow: Row
    private lateinit var batteryRow: Row
    private lateinit var phoneRow: Row
    private lateinit var appsRow: Row
    private lateinit var historyRow: Row
    private lateinit var updateRow: Row
    private var qrFor = ""
    private val watcher: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TvService.start(this)
        setContentView(build())
        Updater.checkIfStale { refresh() }
    }

    override fun onResume() {
        super.onResume()
        isOpen = true
        TvService.watch(watcher)
        form.refresh()
        refresh()
    }

    override fun onPause() {
        isOpen = false
        TvService.unwatch(watcher)
        super.onPause()
    }

    // ------------------------------------------------------------------ layout

    private fun build(): View {
        val c = this
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Ui.BG)
            setPadding(Ui.dp(c, 48), Ui.dp(c, 30), Ui.dp(c, 48), 0)
        }

        // ---- left: brand, status, pairing
        val left = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        left.addView(Ui.text(c, "TV Notify", 28f, Ui.TEXT, true))
        left.addView(Ui.text(c, "Phone notifications on your TV", 13f, Ui.SUB), Ui.lp().apply { topMargin = Ui.dp(c, 4) })

        val status = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.round(Ui.CARD, Ui.dp(c, 14).toFloat())
            setPadding(Ui.dp(c, 16), Ui.dp(c, 12), Ui.dp(c, 16), Ui.dp(c, 12))
        }
        statusDot = Ui.text(c, "●", 18f, Ui.SUB)
        status.addView(statusDot)
        val sc = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        statusText = Ui.text(c, "Starting…", 15f, Ui.TEXT, true)
        statusSub = Ui.text(c, "", 12f, Ui.SUB)
        sc.addView(statusText)
        sc.addView(statusSub, Ui.lp().apply { topMargin = Ui.dp(c, 3) })
        status.addView(sc, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Ui.dp(c, 12) })
        left.addView(status, Ui.lp().apply { topMargin = Ui.dp(c, 18) })

        val pair = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = Ui.round(Ui.CARD, Ui.dp(c, 14).toFloat())
            setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 14))
        }
        pair.addView(Ui.text(c, "Pair your phone", 15f, Ui.TEXT, true))
        qr = ImageView(c).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = Ui.round(Color.WHITE, Ui.dp(c, 8).toFloat())
            val p = Ui.dp(c, 6)
            setPadding(p, p, p, p)
        }
        pair.addView(qr, LinearLayout.LayoutParams(Ui.dp(c, 150), Ui.dp(c, 150)).apply { topMargin = Ui.dp(c, 10) })
        pinText = Ui.text(c, "", 20f, Ui.ACCENT, true).apply { letterSpacing = 0.1f }
        pair.addView(pinText, Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(c, 10) })
        pair.addView(Ui.text(c, "On your phone: TV Notify → Scan TV QR code", 12f, Ui.SUB).apply { gravity = Gravity.CENTER },
            Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(c, 6) })
        addrText = Ui.text(c, "", 12f, Ui.SUB)
        pair.addView(addrText, Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(c, 3) })
        left.addView(pair, Ui.lp().apply { topMargin = Ui.dp(c, 12) })

        val leftScroll = ScrollView(c).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            addView(left)
        }
        root.addView(leftScroll, LinearLayout.LayoutParams(Ui.dp(c, 300), LinearLayout.LayoutParams.MATCH_PARENT))

        // ---- right: settings
        form = Form(c)
        buildSettings()
        val rightScroll = ScrollView(c).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, Ui.dp(c, 40))
            addView(form.root)
        }
        root.addView(rightScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = Ui.dp(c, 36) })
        return root
    }

    private fun svc() = TvService.instance

    private fun appearanceChanged() {
        svc()?.overlay?.clearNow()
        svc()?.showTest()
    }

    private fun buildSettings() {
        val f = form
        overlayRow = f.action("Overlay permission") { overlayHelp() }

        f.header("Notifications")
        f.toggle("Do Not Disturb", "Collect notifications quietly, show no toasts", { TvPrefs.dnd }) { TvPrefs.dnd = it }
        f.choice("Do Not Disturb schedule", TvPrefs.DND_SCHEDULES, { TvPrefs.dndSchedule }) { TvPrefs.dndSchedule = it }
        f.toggle("Notification sound", null, { TvPrefs.sound }) { TvPrefs.sound = it }
        f.choice("Message content", TvPrefs.CONTENT, { TvPrefs.content }, "Privacy: what the TV shows of each notification") {
            TvPrefs.content = it; svc()?.pushConfig()
        }
        f.toggle("Skip silent notifications", "What you silenced on the phone doesn't show on the TV", { TvPrefs.skipSilent }) {
            TvPrefs.skipSilent = it; svc()?.pushConfig()
        }
        f.toggle("Hide OTP & verification codes", "Codes show as ••••••", { TvPrefs.hideOtp }) {
            TvPrefs.hideOtp = it; svc()?.pushConfig()
        }
        appsRow = f.action("Allowed apps") { startActivity(Intent(this, TvListActivity::class.java).putExtra("mode", "apps")) }
        historyRow = f.action("Recent notifications") { startActivity(Intent(this, TvListActivity::class.java).putExtra("mode", "history")) }
        f.action("Show a test notification", "Previews position, size and theme") { svc()?.showTest() }
        f.action("Show a test incoming call") { svc()?.showTest(call = true) }

        f.header("Appearance")
        f.choice("Position", TvPrefs.POSITIONS, { TvPrefs.position }) { TvPrefs.position = it; appearanceChanged() }
        f.choice("Display time", TvPrefs.DURATIONS.map { "$it seconds" }, { TvPrefs.durationIdx }) { TvPrefs.durationIdx = it }
        f.choice("Card size", TvPrefs.SIZES, { TvPrefs.size }) { TvPrefs.size = it; appearanceChanged() }
        f.choice("Background opacity", TvPrefs.OPACITY.map { "$it%" }, { TvPrefs.opacityIdx }) { TvPrefs.opacityIdx = it; appearanceChanged() }
        f.toggle("Unread counter", "Bell with the number of notifications still on your phone", { TvPrefs.counter }) {
            TvPrefs.counter = it; svc()?.overlay?.updateBadge()
        }
        f.choice("Theme", listOf("Dark", "Light"), { if (TvPrefs.light) 1 else 0 }) { TvPrefs.light = it == 1; appearanceChanged() }
        f.choice(
            "Remote control", listOf("Passive", "Interactive"), { if (TvPrefs.interactive) 1 else 0 },
            "Passive never touches your video. Interactive: while a toast shows, OK opens it and Back dismisses it " +
                "(other keys just close it).",
        ) { TvPrefs.interactive = it == 1 }

        f.header("Connection")
        phoneRow = f.action("Paired phone") { forgetDialog() }
        f.action("New pairing PIN", "Makes a new PIN and QR code") { svc()?.newPairingPin() }

        f.header("System")
        batteryRow = f.action("Battery optimization") { batteryHelp() }
        f.toggle("Start when the TV turns on", null, { TvPrefs.bootStart }) { TvPrefs.bootStart = it }
        f.action("Connection log", "What happened to the phone connection") {
            Ui.dialog(this).setTitle("Connection log").setMessage(Trace.dump()).setPositiveButton("Close", null).show()
        }

        f.header("About")
        updateRow = f.action("Check for updates") { UpdateDialog.check(this) }
        f.action("About TV Notify", "Version ${BuildConfig.VERSION_NAME}") {
            Ui.dialog(this).setTitle("TV Notify v${BuildConfig.VERSION_NAME}")
                .setMessage("Your phone's notifications and calls on the TV, over your own Wi-Fi.\nNo cloud, no Bluetooth.\n\nMade ❤️ by Israk Sisir")
                .setPositiveButton("OK", null).show()
        }
        f.root.post { (0 until f.root.childCount).map { f.root.getChildAt(it) }.firstOrNull { it is Row && it.visibility == View.VISIBLE }?.requestFocus() }
    }

    // ------------------------------------------------------------------ state

    private fun refresh() {
        val s = svc()
        val connected = s?.isConnected == true
        when {
            s == null -> setStatus(Ui.SUB, "Starting…", "")
            connected -> setStatus(Ui.GOOD, "Connected · ${s.phoneName}",
                "${s.phoneAddress ?: ""} · since " + DateUtils.formatDateTime(this, s.connectedSince, DateUtils.FORMAT_SHOW_TIME))
            TvPrefs.token != null -> setStatus(Ui.WARN, "Waiting for ${TvPrefs.phoneName ?: "your phone"}",
                "It reconnects by itself when the phone is on this Wi-Fi")
            else -> setStatus(Ui.SUB, "Not paired yet", "Scan the QR code with TV Notify on your phone")
        }

        val ip = s?.localIp()
        if (s == null || s.port <= 0 || ip == null) {
            pinText.text = if (s != null && ip == null) "No network" else ""
            addrText.text = if (s != null && ip == null) "Connect the TV to Wi-Fi" else ""
            qr.setImageDrawable(null)
            qrFor = ""
        } else {
            val uri = Proto.pairUri(ip, s.port, s.pin, s.tvName())
            if (uri != qrFor) {
                qrFor = uri
                qr.setImageDrawable(qrDrawable(uri))
            }
            pinText.text = "PIN " + s.pin.substring(0, 3) + " " + s.pin.substring(3)
            addrText.text = "$ip : ${s.port}"
        }

        val canDraw = Settings.canDrawOverlays(this)
        overlayRow.visibility = if (canDraw) View.GONE else View.VISIBLE
        if (!canDraw) {
            overlayRow.title.text = "⚠  Overlay permission needed"
            overlayRow.title.setTextColor(Ui.WARN)
            overlayRow.setSub("Toasts can't appear until this is allowed. Press OK for help (ADB command).")
        }
        val pm = getSystemService(PowerManager::class.java)
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        batteryRow.setValue(if (exempt) "Unrestricted" else "Restricted", if (exempt) Ui.GOOD else Ui.WARN)
        batteryRow.setSub(if (exempt) "Android won't stop the receiver" else "Press OK so Android doesn't stop the receiver")
        phoneRow.setValue(TvPrefs.phoneName ?: "None", if (connected) Ui.GOOD else Ui.SUB)
        phoneRow.setSub(if (TvPrefs.token != null) "Press OK to forget this phone" else "Scan the QR code to pair a phone")
        val blocked = TvPrefs.blocked.size
        appsRow.setSub(if (blocked == 0) "All apps allowed" else "$blocked app${if (blocked == 1) "" else "s"} blocked")
        historyRow.setSub(s?.history?.firstOrNull()?.let { "Last: ${it.app} · ${it.title}" } ?: "Nothing yet")
        val upd = Updater.available
        updateRow.setValue(if (upd != null) "v${upd.version} available" else null)
        updateRow.setSub("Installed v${BuildConfig.VERSION_NAME}")
    }

    private fun setStatus(color: Int, title: String, sub: String) {
        statusDot.setTextColor(color)
        statusText.text = title
        statusSub.text = sub
        statusSub.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun qrDrawable(text: String): BitmapDrawable? = runCatching {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 1))
        val w = m.width
        val h = m.height
        val px = IntArray(w * h) { i -> if (m.get(i % w, i / w)) Color.BLACK else Color.WHITE }
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.RGB_565)
        BitmapDrawable(resources, bmp).apply { isFilterBitmap = false }
    }.getOrNull()

    // ------------------------------------------------------------------ help dialogs

    private fun adbLines(vararg cmds: String): String {
        val ip = svc()?.localIp() ?: "<TV IP>"
        return "On a PC on the same Wi-Fi, open the platform-tools folder and run:\n\n" +
            "adb connect $ip\n" + cmds.joinToString("\n") +
            "\n\nOr just run grant-tv-notify.bat from that folder."
    }

    private fun overlayHelp() {
        val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        val b = Ui.dialog(this).setTitle("Allow TV Notify to show toasts")
            .setMessage("Android TV usually hides this setting, so it is granted from a PC with ADB.\n\n" +
                adbLines("adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow"))
            .setNegativeButton("Close", null)
        if (i.resolveActivity(packageManager) != null)
            b.setPositiveButton("Try TV settings") { _, _ -> runCatching { startActivity(i) } }
        b.show()
    }

    private fun batteryHelp() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        if (i.resolveActivity(packageManager) != null && runCatching { startActivity(i) }.isSuccess) return
        Ui.dialog(this).setTitle("Keep the receiver running")
            .setMessage(adbLines("adb shell dumpsys deviceidle whitelist +$packageName"))
            .setPositiveButton("OK", null).show()
    }

    private fun forgetDialog() {
        if (TvPrefs.token == null) return
        Ui.dialog(this).setTitle("Forget ${TvPrefs.phoneName ?: "the phone"}?")
            .setMessage("The phone stops sending notifications here until it scans the QR code again.")
            .setPositiveButton("Forget") { _, _ -> svc()?.forgetPhone(); refresh() }
            .setNegativeButton("Cancel", null).show()
    }
}

/** Starts the receiver (TV) or the connection (phone) after boot and after an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (App.isTv(context)) {
            if (TvPrefs.bootStart) TvService.start(context)
        } else if (com.israk.tvnotify.phone.PhonePrefs.token != null) {
            com.israk.tvnotify.phone.PhoneLink.start()
            com.israk.tvnotify.phone.PhoneService.sync(context)
        }
    }
}
