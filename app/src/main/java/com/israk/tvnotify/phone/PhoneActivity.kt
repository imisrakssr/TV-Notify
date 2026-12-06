package com.israk.tvnotify.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.israk.tvnotify.App
import com.israk.tvnotify.BuildConfig
import com.israk.tvnotify.LauncherActivity
import com.israk.tvnotify.common.Form
import com.israk.tvnotify.common.Notif
import com.israk.tvnotify.common.Proto
import com.israk.tvnotify.common.Row
import com.israk.tvnotify.common.Trace
import com.israk.tvnotify.common.Ui
import com.israk.tvnotify.common.UpdateDialog
import com.israk.tvnotify.common.Updater

/** Phone sender dashboard: connection status, pairing, pause / timers and setup. */
class PhoneActivity : Activity() {
    private lateinit var form: Form
    private lateinit var statusDot: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var setupHeader: TextView
    private lateinit var accessRow: Row
    private lateinit var batteryRow: Row
    private lateinit var permRow: Row
    private lateinit var pairedRow: Row
    private lateinit var pauseRow: Row
    private lateinit var reconnectRow: Row
    private lateinit var timerRow: Row
    private lateinit var updateRow: Row
    private val watcher: () -> Unit = { refresh() }
    private val ticker = object : Runnable {
        override fun run() { refresh(); App.main.postDelayed(this, 30_000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(build())
        PhoneLink.start()
        Updater.checkIfStale { refresh() }
    }

    override fun onResume() {
        super.onResume()
        PhoneLink.watch(watcher)
        PhoneLink.changed()
        form.refresh()
        App.main.post(ticker)
    }

    override fun onPause() {
        PhoneLink.unwatch(watcher)
        App.main.removeCallbacks(ticker)
        super.onPause()
    }

    // ------------------------------------------------------------------ layout

    private fun build(): View {
        val c = this
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(c, 18), Ui.dp(c, 24), Ui.dp(c, 18), Ui.dp(c, 32))
        }
        col.addView(Ui.text(c, "TV Notify", 28f, Ui.TEXT, true))
        col.addView(Ui.text(c, "Send this phone's notifications to your TV", 14f, Ui.SUB), Ui.lp().apply { topMargin = Ui.dp(c, 4) })

        // status card
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Ui.round(Ui.CARD, Ui.dp(c, 18).toFloat())
            setPadding(Ui.dp(c, 18), Ui.dp(c, 18), Ui.dp(c, 18), Ui.dp(c, 18))
        }
        statusDot = Ui.text(c, "●", 22f, Ui.SUB)
        card.addView(statusDot)
        val sc = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        statusTitle = Ui.text(c, "", 18f, Ui.TEXT, true)
        statusSub = Ui.text(c, "", 13f, Ui.SUB).apply { setLineSpacing(0f, 1.2f) }
        sc.addView(statusTitle)
        sc.addView(statusSub, Ui.lp().apply { topMargin = Ui.dp(c, 5) })
        card.addView(sc, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Ui.dp(c, 14) })
        col.addView(card, Ui.lp().apply { topMargin = Ui.dp(c, 20) })

        form = Form(c)
        buildForm()
        col.addView(form.root)

        val top = col.paddingTop
        val bottom = col.paddingBottom
        // Android 15 draws apps edge-to-edge: keep the content clear of the status and navigation bars
        col.setOnApplyWindowInsetsListener { v, insets ->
            val (sTop, sBottom) = if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                i.top to i.bottom
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop to insets.systemWindowInsetBottom
            }
            v.setPadding(v.paddingLeft, top + sTop, v.paddingRight, bottom + sBottom)
            insets
        }
        return ScrollView(c).apply {
            setBackgroundColor(Ui.BG)
            isFillViewport = true
            addView(col)
        }
    }

    private fun buildForm() {
        val f = form
        setupHeader = f.header("Setup")
        accessRow = f.action("Notification access") { accessHelp() }
        batteryRow = f.action("Battery optimization") { askBattery() }
        permRow = f.action("Allow the status notification") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        f.header("TV")
        f.action("Scan TV QR code", "Open TV Notify on the TV and scan the code it shows") { scan() }
        f.action("Pair manually", "Pick a TV found on this Wi-Fi or type its IP, then the PIN") { manualPair() }
        pairedRow = f.action("Paired TV") { forgetDialog() }
        reconnectRow = f.action("Reconnect") {
            PhonePrefs.stopped = false
            PhonePrefs.stopAt = 0L
            PhoneLink.reconnect()
            PhoneLink.changed()
        }

        f.header("Sending")
        pauseRow = f.action("Pause sending") {
            PhonePrefs.pausedUntil = if (PhonePrefs.isPaused) 0L else Long.MAX_VALUE
            PhoneLink.changed()
        }
        f.action("Pause for…", "Resumes by itself") { pauseFor() }
        timerRow = f.action("Disconnect timer", null) { disconnectTimer() }
        f.toggle("Show connected notification", "With Pause / Resume. Off: kept silent and collapsed (Android needs it to stay connected in the background)",
            { PhonePrefs.showStatus }) { on ->
            PhonePrefs.showStatus = on
            if (on && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            PhoneLink.changed()
        }
        f.action("Send a test notification") { sendTest() }
        f.action("Keep running in the background", "${Oem.name} settings so the phone stays connected when minimised") { backgroundHelp() }
        f.action("Connection log", "What happened to the connection, for troubleshooting") { showLog() }

        f.header("App")
        f.choice("Device mode", listOf("Auto", "Phone (sender)", "TV (receiver)"), { App.modeOverride },
            "Auto: TVs receive, phones send") { v ->
            App.modeOverride = v
            if (App.isTv(this)) {
                startActivity(Intent(this, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
        }
        updateRow = f.action("Check for updates") { UpdateDialog.check(this) }
        f.action("About TV Notify", "Version ${BuildConfig.VERSION_NAME}") {
            Ui.dialog(this).setTitle("TV Notify v${BuildConfig.VERSION_NAME}")
                .setMessage("Your phone's notifications and calls on the TV, over your own Wi-Fi.\nNo cloud, no Bluetooth.\n\nMade ❤️ by Israk Sisir")
                .setPositiveButton("OK", null).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        PhoneLink.changed()
    }

    // ------------------------------------------------------------------ state

    private fun refresh() {
        val access = NotifyListener.isEnabled(this)
        val tv = PhonePrefs.tvName ?: "TV"
        val paused = PhonePrefs.isPaused
        when {
            !access -> status(Ui.WARN, "Notification access needed", "Allow it below so TV Notify can read notifications.")
            else -> when (PhoneLink.state) {
                PhoneLink.State.NOT_PAIRED -> status(Ui.SUB, "Not paired",
                    PhoneLink.detail ?: "Open TV Notify on your TV and scan its QR code.")
                PhoneLink.State.SEARCHING -> status(Ui.WARN, "Looking for $tv…", PhoneLink.detail ?: "Searching this Wi-Fi")
                PhoneLink.State.CONNECTING -> status(Ui.WARN, "Connecting to $tv…", PhonePrefs.host ?: "")
                PhoneLink.State.STOPPED -> status(Ui.SUB, "Disconnected", "Tap Reconnect to send to $tv again.")
                PhoneLink.State.CONNECTED -> {
                    val since = DateUtils.getRelativeTimeSpanString(PhoneLink.connectedSince, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    val lines = buildList {
                        add("${PhonePrefs.host}:${PhonePrefs.port} · connected $since")
                        add("${PhoneLink.sent} sent this session")
                        if (PhonePrefs.stopAt > 0) add("Disconnects " + DateUtils.getRelativeTimeSpanString(PhonePrefs.stopAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS))
                    }
                    if (paused) status(Ui.WARN, "Paused" + StatusNotif.pausedLabel(), "Connected to $tv\n" + lines.joinToString("\n"))
                    else status(Ui.GOOD, "Connected to $tv", lines.joinToString("\n"))
                }
            }
        }

        val pm = getSystemService(PowerManager::class.java)
        val exempt = pm.isIgnoringBatteryOptimizations(packageName)
        val needPerm = PhonePrefs.showStatus && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        accessRow.visibility = if (access) View.GONE else View.VISIBLE
        accessRow.setValue("Off", Ui.WARN)
        accessRow.setSub("Needed to read notifications. Greyed out? See the tip when you tap.")
        batteryRow.visibility = if (exempt) View.GONE else View.VISIBLE
        batteryRow.setValue("Restricted", Ui.WARN)
        batteryRow.setSub("Allow TV Notify to run in the background so it stays connected")
        permRow.visibility = if (needPerm) View.VISIBLE else View.GONE
        setupHeader.visibility = if (access && exempt && !needPerm) View.GONE else View.VISIBLE

        val paired = PhonePrefs.token != null
        pairedRow.setValue(if (paired) tv else "None", if (paired) Ui.ACCENT else Ui.SUB)
        pairedRow.setSub(if (paired) "Tap to forget this TV" else "Scan the QR code on the TV to pair")
        reconnectRow.visibility = if (paired && PhoneLink.state != PhoneLink.State.CONNECTED) View.VISIBLE else View.GONE
        reconnectRow.setSub(if (PhoneLink.state == PhoneLink.State.STOPPED) "Start sending again" else "Try now instead of waiting")

        pauseRow.title.text = if (paused) "Resume sending" else "Pause sending"
        pauseRow.setValue(if (paused) "Paused" + StatusNotif.pausedLabel() else "Sending", if (paused) Ui.WARN else Ui.GOOD)
        timerRow.setValue(if (PhonePrefs.stopAt > 0)
            DateUtils.formatDateTime(this, PhonePrefs.stopAt, DateUtils.FORMAT_SHOW_TIME) else "Off")
        timerRow.setSub("Stop sending and disconnect after a while")
        val upd = Updater.available
        updateRow.setValue(if (upd != null) "v${upd.version} available" else null)
        updateRow.setSub("Installed v${BuildConfig.VERSION_NAME}")
    }

    private fun status(color: Int, title: String, sub: String) {
        statusDot.setTextColor(color)
        statusTitle.text = title
        statusSub.text = sub
        statusSub.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ actions

    private fun accessHelp() {
        Ui.dialog(this).setTitle("Notification access")
            .setMessage("Turn on \"TV Notify\" on the next screen.\n\n" +
                "If it's greyed out (\"Restricted setting\", Android 13+): open App info → ⋮ (top right) → " +
                "Allow restricted settings, then come back and try again.")
            .setPositiveButton("Open notification access") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            }
            .setNeutralButton("App info") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
            .show()
    }

    private fun askBattery() {
        val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        if (runCatching { startActivity(i) }.isFailure)
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }

    private fun scan() {
        val opts = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, opts).startScan()
            .addOnSuccessListener { b -> pairFromUri(b.rawValue.orEmpty()) }
            .addOnFailureListener { e ->
                Ui.dialog(this).setTitle("Couldn't open the scanner")
                    .setMessage("The QR scanner needs Google Play services. (${e.message})\n\nYou can pair manually with the PIN shown on the TV.")
                    .setPositiveButton("Pair manually") { _, _ -> manualPair() }
                    .setNegativeButton("Cancel", null).show()
            }
    }

    private fun pairFromUri(raw: String) {
        val u = runCatching { Uri.parse(raw) }.getOrNull()
        val host = u?.getQueryParameter("h")
        val port = u?.getQueryParameter("p")?.toIntOrNull()
        val pin = u?.getQueryParameter("k")
        if (u?.scheme != "tvnotify" || host.isNullOrBlank() || port == null || pin.isNullOrBlank()) {
            Toast.makeText(this, "That isn't a TV Notify code", Toast.LENGTH_LONG).show()
            return
        }
        doPair(host, port, pin)
    }

    private fun doPair(host: String, port: Int, pin: String) {
        val wait = Ui.dialog(this).setTitle("Pairing").setMessage("Connecting to $host…").setCancelable(false).show()
        PhoneLink.pair(host, port, pin) { err ->
            if (isFinishing) return@pair
            wait.dismiss()
            if (err == null) {
                Toast.makeText(this, "Paired with ${PhonePrefs.tvName}", Toast.LENGTH_SHORT).show()
                if (!NotifyListener.isEnabled(this)) accessHelp()
            } else Ui.dialog(this).setTitle("Pairing failed").setMessage(err).setPositiveButton("OK", null).show()
            refresh()
        }
    }

    private fun manualPair() {
        val c = this
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(c, 22), Ui.dp(c, 8), Ui.dp(c, 22), 0)
        }
        val found = Ui.text(c, "Looking for TVs on this Wi-Fi…", 13f, Ui.SUB)
        box.addView(found)
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        box.addView(list, Ui.lp().apply { topMargin = Ui.dp(c, 6) })
        val ip = EditText(c).apply {
            hint = "TV IP address (e.g. 192.168.0.2)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            PhonePrefs.host?.let { setText(if (PhonePrefs.port == Proto.DEFAULT_PORT) it else "$it:${PhonePrefs.port}") }
        }
        box.addView(ip, Ui.lp().apply { topMargin = Ui.dp(c, 10) })
        val pin = EditText(c).apply {
            hint = "PIN shown on the TV"
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        box.addView(pin)

        val seen = HashSet<String>()
        val discovery = Discovery(c) { tv ->
            App.ui {
                if (!seen.add(tv.host + ":" + tv.port)) return@ui
                found.text = "TVs found (tap one):"
                list.addView(Ui.text(c, "📺  ${tv.name}   ${tv.host}", 15f, Ui.ACCENT, true).apply {
                    setPadding(0, Ui.dp(c, 10), 0, Ui.dp(c, 10))
                    setOnClickListener {
                        ip.setText(if (tv.port == Proto.DEFAULT_PORT) tv.host else "${tv.host}:${tv.port}")
                        pin.requestFocus()
                    }
                })
            }
        }
        discovery.start()
        val dlg: AlertDialog = Ui.dialog(c).setTitle("Pair manually").setView(box)
            .setPositiveButton("Pair", null)
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { discovery.stop() }
            .show()
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val raw = ip.text.toString().trim()
            val host = raw.substringBefore(':')
            val port = raw.substringAfter(':', "").toIntOrNull() ?: Proto.DEFAULT_PORT
            val p = pin.text.toString().filter { it.isDigit() }
            if (host.isBlank() || p.length != 6) {
                Toast.makeText(c, "Enter the TV's IP and the 6-digit PIN", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dlg.dismiss()
            doPair(host, port, p)
        }
    }

    private fun forgetDialog() {
        if (PhonePrefs.token == null) { scan(); return }
        Ui.dialog(this).setTitle("Forget ${PhonePrefs.tvName}?")
            .setMessage("Notifications stop going to this TV until you pair again.")
            .setPositiveButton("Forget") { _, _ -> PhoneLink.forget() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun pauseFor() {
        val labels = arrayOf("15 minutes", "30 minutes", "1 hour", "2 hours", "Until I resume")
        val mins = longArrayOf(15, 30, 60, 120, -1)
        Ui.dialog(this).setTitle("Pause sending for")
            .setItems(labels) { _, i ->
                PhonePrefs.pausedUntil = if (mins[i] < 0) Long.MAX_VALUE else System.currentTimeMillis() + mins[i] * 60_000
                PhoneLink.changed()
            }.show()
    }

    private fun disconnectTimer() {
        val labels = arrayOf("Off", "30 minutes", "1 hour", "2 hours", "4 hours")
        val mins = longArrayOf(0, 30, 60, 120, 240)
        Ui.dialog(this).setTitle("Disconnect after")
            .setItems(labels) { _, i ->
                PhonePrefs.stopAt = if (mins[i] == 0L) 0L else System.currentTimeMillis() + mins[i] * 60_000
                PhonePrefs.stopped = false
                PhoneLink.kick()
                PhoneLink.changed()
            }.show()
    }

    private fun backgroundHelp() {
        val b = Ui.dialog(this).setTitle("Keep running in the background")
            .setMessage(Oem.steps)
            .setNegativeButton("App info") { _, _ -> Oem.openAppInfo(this) }
            .setNeutralButton("Close", null)
        if (Oem.hasAutostart) b.setPositiveButton("Autostart") { _, _ -> if (!Oem.openAutostart(this)) Oem.openAppInfo(this) }
        b.show()
    }

    private fun showLog() {
        val text = "TV Notify v${BuildConfig.VERSION_NAME} · ${PhoneLink.deviceName()} · Android ${Build.VERSION.RELEASE}\n" +
            "State: ${PhoneLink.state} · listener ${if (NotifyListener.bound) "on" else "off"} · service ${if (PhoneService.running) "on" else "off"}\n\n" +
            Trace.dump()
        Ui.dialog(this).setTitle("Connection log").setMessage(text)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("TV Notify log", text))
                Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null).show()
    }

    private fun sendTest() {
        if (PhoneLink.state != PhoneLink.State.CONNECTED) {
            Toast.makeText(this, "Not connected to a TV yet", Toast.LENGTH_SHORT).show()
            return
        }
        PhoneLink.send(Notif("phone-test-" + System.currentTimeMillis(), packageName, "TV Notify",
            "Test from ${PhoneLink.deviceName()}", "If you can read this on the TV, everything works.", false,
            System.currentTimeMillis()).toJson())
        Toast.makeText(this, "Sent", Toast.LENGTH_SHORT).show()
    }
}
