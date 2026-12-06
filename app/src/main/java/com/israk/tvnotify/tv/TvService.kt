package com.israk.tvnotify.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import com.israk.tvnotify.App
import com.israk.tvnotify.LauncherActivity
import com.israk.tvnotify.R
import com.israk.tvnotify.common.LineReader
import com.israk.tvnotify.common.LineWriter
import com.israk.tvnotify.common.Notif
import com.israk.tvnotify.common.Privacy
import com.israk.tvnotify.common.Proto
import com.israk.tvnotify.common.Trace
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The TV receiver: a foreground service with a tiny TCP server, advertised on the Wi-Fi with NSD (mDNS),
 * that accepts one paired phone at a time and shows its notifications through [Overlay].
 */
class TvService : Service() {

    companion object {
        @Volatile var instance: TvService? = null
            private set

        private val watchers = CopyOnWriteArrayList<() -> Unit>()
        fun watch(w: () -> Unit) { watchers += w }
        fun unwatch(w: () -> Unit) { watchers -= w }
        private fun changed() = App.ui { watchers.forEach { it() } }

        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, TvService::class.java)) }
        }

        private const val NOTIF_ID = 7
        private const val HISTORY = 40
    }

    lateinit var overlay: Overlay
        private set

    /** Pairing PIN shown on the TV; changes after every successful pairing. */
    @Volatile var pin: String = newPin()
        private set
    @Volatile var port = 0
        private set
    @Volatile var phoneName: String? = null
        private set
    @Volatile var phoneAddress: String? = null
        private set
    @Volatile var connectedSince = 0L
        private set

    /** Newest first. Main thread only. */
    val history = ArrayDeque<Notif>()

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var running = true
    @Volatile private var server: ServerSocket? = null
    @Volatile private var current: Client? = null
    private var nsd: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var multicast: WifiManager.MulticastLock? = null
    @Volatile private var beacon: DatagramSocket? = null

    private inner class Client(val sock: Socket, val w: LineWriter) {
        fun send(o: JSONObject) = io.execute {
            runCatching { w.send(o) }.onFailure { runCatching { sock.close() } }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        goForeground()
        overlay = Overlay(this)
        nsd = getSystemService(NsdManager::class.java)
        startServer()
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = ipMayHaveChanged(force = true)
            // DHCP can hand the TV a new IP on the same Wi-Fi
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = ipMayHaveChanged(force = false)
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); netCallback = cb }
        // without this some TV Wi-Fi chips drop the broadcasts / mDNS queries phones use to find the TV
        multicast = runCatching {
            getSystemService(WifiManager::class.java).createMulticastLock("tvnotify").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        startBeacon()
    }

    private var lastIp: String? = null
    private var forceAdvertise = false

    private fun ipMayHaveChanged(force: Boolean) {
        App.main.post { if (force) forceAdvertise = true }
        App.main.removeCallbacks(reAdvertise)
        App.main.postDelayed(reAdvertise, 1500)
    }

    /** Answers phones' UDP broadcast probes, so they find the TV even when its IP changed and mDNS is slow. */
    private fun startBeacon() = thread(name = "tv-beacon", isDaemon = true) {
        val sock = runCatching {
            DatagramSocket(null as java.net.SocketAddress?).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(Proto.BEACON_PORT)) }
        }.getOrNull() ?: return@thread
        beacon = sock
        val buf = ByteArray(256)
        while (running) {
            try {
                val pk = DatagramPacket(buf, buf.size)
                sock.receive(pk)
                if (String(pk.data, 0, pk.length, Charsets.UTF_8).trim() != Proto.PROBE || port <= 0) continue
                val reply = Proto.obj("tv", "id" to TvPrefs.tvId, "name" to tvName(), "port" to port).toString().toByteArray()
                sock.send(DatagramPacket(reply, reply.size, pk.address, pk.port))
            } catch (e: Exception) {
                if (sock.isClosed) break
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        instance = null
        App.main.removeCallbacks(reAdvertise)
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb) } }
        unregisterNsd()
        runCatching { beacon?.close() }
        runCatching { multicast?.release() }
        runCatching { server?.close() }
        runCatching { current?.sock?.close() }
        overlay.release()
        io.shutdownNow()
        changed()
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("service", "Receiver running", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, LauncherActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "service")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("TV Notify is ready")
            .setContentText("Showing your phone's notifications on this TV")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(NOTIF_ID, n)
    }

    // ------------------------------------------------------------------ network

    private fun startServer() = thread(name = "tv-server", isDaemon = true) {
        val ss: ServerSocket = runCatching {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(Proto.DEFAULT_PORT)) }
        }.recoverCatching { ServerSocket(0) }.getOrNull() ?: return@thread
        server = ss
        port = ss.localPort
        App.ui { lastIp = localIp(); registerNsd(); changed() }
        while (running) {
            val s = try { ss.accept() } catch (e: IOException) { if (ss.isClosed) break else continue }
            thread(name = "tv-client", isDaemon = true) { handle(s) }
        }
    }

    private fun handle(s: Socket) {
        var me: Client? = null
        try {
            s.tcpNoDelay = true
            s.soTimeout = 15_000
            val r = LineReader(s.getInputStream())
            val w = LineWriter(s.getOutputStream())
            Trace.log("connection from ${s.inetAddress?.hostAddress}")
            val hello = r.readJson() ?: return
            if (hello.optString("t") != "hello") return
            val device = hello.optString("device").ifBlank { "Phone" }.take(40)
            val token = hello.optString("token")
            val pinTry = hello.optString("pin")
            val ok = synchronized(this) {
                when {
                    token.isNotEmpty() && token == TvPrefs.token -> true
                    pinTry.isNotEmpty() && pinTry == pin -> {
                        TvPrefs.token = TvPrefs.randomHex(16)
                        pin = newPin()
                        true
                    }
                    else -> false
                }
            }
            if (!ok) {
                Trace.log("refused ${device}: ${if (token.isNotEmpty()) "old token" else "wrong PIN"}")
                val reason = if (token.isNotEmpty()) "This TV is now paired with another phone. Pair again." else "Wrong PIN. Check the PIN on the TV."
                w.send(Proto.obj("denied", "reason" to reason, "unpaired" to token.isNotEmpty()))
                return
            }
            val c = Client(s, w)
            me = c
            Trace.log("phone ${device} connected" + if (current != null) " (replacing the old connection)" else "")
            current?.let { old -> if (old !== c) runCatching { old.sock.close() } }
            current = c
            TvPrefs.phoneName = device
            phoneName = device
            phoneAddress = s.inetAddress?.hostAddress
            connectedSince = System.currentTimeMillis()
            changed()
            w.send(Proto.obj("welcome", "token" to TvPrefs.token, "id" to TvPrefs.tvId, "name" to tvName()))
            w.send(configJson())
            s.soTimeout = 45_000 // the phone pings every 15 s
            while (running) {
                val m = r.readJson() ?: break
                when (m.optString("t")) {
                    "ping" -> c.send(Proto.obj("pong"))
                    "notif" -> { val n = Notif.from(m); App.ui { onNotif(n) } }
                    "remove" -> { val k = m.optString("key"); App.ui { overlay.remove(k) } }
                    "icon" -> {
                        val pkg = m.optString("pkg")
                        if (Icons.save(this, pkg, m.optString("png"))) App.ui { overlay.iconArrived(pkg) }
                    }
                    "apps" -> TvPrefs.mergeApps(m.optJSONArray("list"))
                    "count" -> { val n = m.optInt("n"); App.ui { overlay.setCount(n) } }
                    "bye" -> break
                }
            }
            if (me != null) Trace.log("phone closed the connection")
        } catch (e: Exception) {
            if (me != null) Trace.log("phone link: " + Trace.why(e) + (if (e is java.net.SocketTimeoutException) " (no ping for 45 s)" else ""))
        } finally {
            runCatching { s.close() }
            if (me != null && current === me) {
                current = null
                App.ui { overlay.setCount(0) }
                phoneName = null
                phoneAddress = null
                changed()
            }
        }
    }

    private fun configJson() = Proto.obj(
        "cfg",
        "blocked" to TvPrefs.blocked.toList(),
        "content" to TvPrefs.content,
        "otp" to TvPrefs.hideOtp,
        "skipSilent" to TvPrefs.skipSilent,
    )

    /** Settings changed on the TV: tell the phone, so filtered apps and hidden text never leave it. */
    fun pushConfig() {
        current?.send(configJson())
    }

    private fun newPin(): String = "%06d".format(SecureRandom().nextInt(1_000_000))

    fun newPairingPin() {
        pin = newPin()
        changed()
    }

    /** Forget the paired phone: it has to scan the QR code again. */
    fun forgetPhone() {
        TvPrefs.token = null
        TvPrefs.phoneName = null
        current?.let { c -> io.execute { runCatching { c.sock.close() } } }
        newPairingPin()
    }

    val isConnected get() = current != null

    fun clearHistory() {
        history.clear()
        changed()
    }

    // ------------------------------------------------------------------ NSD (mDNS)

    private val reAdvertise = Runnable {
        if (!running) return@Runnable
        val ip = localIp()
        if (ip != lastIp || forceAdvertise) {
            // the phone's connection was to the old address: drop it so it reconnects to the new one right away
            if (ip != lastIp) Trace.log("TV IP is now $ip (was $lastIp)")
            if (ip != lastIp) current?.let { c -> io.execute { runCatching { c.sock.close() } } }
            lastIp = ip
            forceAdvertise = false
            registerNsd()
        }
        changed()
    }

    private fun registerNsd() {
        if (port <= 0) return
        unregisterNsd()
        val info = NsdServiceInfo().apply {
            serviceName = "TV Notify · " + tvName()
            serviceType = Proto.SERVICE_TYPE
            port = this@TvService.port
            setAttribute("id", TvPrefs.tvId)
            setAttribute("v", Proto.VERSION.toString())
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        runCatching { nsd?.registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdListener = l }
    }

    private fun unregisterNsd() {
        val l = nsdListener ?: return
        nsdListener = null
        runCatching { nsd?.unregisterService(l) }
    }

    fun tvName(): String =
        runCatching { Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    /** This TV's IPv4 address on the local network (Wi-Fi or Ethernet). */
    fun localIp(): String? {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val lp = cm.getLinkProperties(cm.activeNetwork)
            lp?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }.getOrNull()?.let { return it }
        return runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull()
    }

    // ------------------------------------------------------------------ notifications

    private fun onNotif(raw: Notif) {
        TvPrefs.rememberApp(raw.pkg, raw.app)
        if (raw.pkg in TvPrefs.blocked) return
        val n = Privacy.apply(raw, TvPrefs.content, TvPrefs.hideOtp)
        history.removeAll { it.key == n.key }
        history.addFirst(n)
        while (history.size > HISTORY) history.removeLast()
        changed()
        if (TvPrefs.dndActive()) return
        overlay.show(n, allowFocus = !TvActivity.isOpen)
        if (!Icons.has(this, n.pkg)) current?.send(Proto.obj("needIcon", "pkg" to n.pkg))
    }

    /** A sample toast so the user sees position, size and theme right away. */
    fun showTest(call: Boolean = false) {
        val n = if (call) Notif("test-call", packageName, "Phone", "Alex Rahman", "Mobile · Incoming voice call", true, System.currentTimeMillis())
        else Notif("test", packageName, "TV Notify", "Hello from TV Notify 👋",
            "This is how your phone's notifications will look on the TV. Your code is 482913.", false, System.currentTimeMillis())
        overlay.show(Privacy.apply(n, TvPrefs.content, TvPrefs.hideOtp), allowFocus = !TvActivity.isOpen)
    }
}
