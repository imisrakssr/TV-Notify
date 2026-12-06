package com.israk.tvnotify.phone

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Base64
import com.israk.tvnotify.App
import com.israk.tvnotify.common.LineReader
import com.israk.tvnotify.common.LineWriter
import com.israk.tvnotify.common.Proto
import com.israk.tvnotify.common.Trace
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Everything the phone sender remembers. */
object PhonePrefs {
    val p: SharedPreferences get() = App.instance.getSharedPreferences("phone", Context.MODE_PRIVATE)

    var tvId: String?
        get() = p.getString("tvId", null)
        set(v) { p.edit().putString("tvId", v).apply() }
    var token: String?
        get() = p.getString("token", null)
        set(v) { p.edit().putString("token", v).apply() }
    var tvName: String?
        get() = p.getString("tvName", null)
        set(v) { p.edit().putString("tvName", v).apply() }
    var host: String?
        get() = p.getString("host", null)
        set(v) { p.edit().putString("host", v).apply() }
    var port: Int
        get() = p.getInt("port", Proto.DEFAULT_PORT)
        set(v) { p.edit().putInt("port", v).apply() }

    // settings the TV sends (filter at the source)
    var blocked: Set<String>
        get() = p.getStringSet("blocked", emptySet())!!.toSet()
        set(v) { p.edit().putStringSet("blocked", HashSet(v)).apply() }
    var content: Int
        get() = p.getInt("content", Proto.CONTENT_FULL)
        set(v) { p.edit().putInt("content", v).apply() }
    var hideOtp: Boolean
        get() = p.getBoolean("hideOtp", true)
        set(v) { p.edit().putBoolean("hideOtp", v).apply() }
    var skipSilent: Boolean
        get() = p.getBoolean("skipSilent", true)
        set(v) { p.edit().putBoolean("skipSilent", v).apply() }

    /** 0 = sending, Long.MAX_VALUE = paused until resumed, else paused until that time. */
    var pausedUntil: Long
        get() = p.getLong("pausedUntil", 0L)
        set(v) { p.edit().putLong("pausedUntil", v).apply() }
    val isPaused: Boolean get() = pausedUntil > System.currentTimeMillis()

    /** Disconnect timer: time to stop at (0 = off). */
    var stopAt: Long
        get() = p.getLong("stopAt", 0L)
        set(v) { p.edit().putLong("stopAt", v).apply() }
    /** Disconnected by the timer or by hand; stays off until "Reconnect". */
    var stopped: Boolean
        get() = p.getBoolean("stopped", false)
        set(v) { p.edit().putBoolean("stopped", v).apply() }

    var showStatus: Boolean
        get() = p.getBoolean("showStatus", true)
        set(v) { p.edit().putBoolean("showStatus", v).apply() }

    fun clearPairing() {
        p.edit().remove("token").remove("tvId").remove("tvName").remove("host").apply()
    }
}

/**
 * The phone's connection to the paired TV. One background thread keeps a TCP connection alive
 * (reconnects with back-off, re-finds the TV with NSD when its IP changed, pings every 20 s).
 * Lives in the notification listener's process, so no foreground service is needed.
 */
object PhoneLink {
    enum class State { NOT_PAIRED, SEARCHING, CONNECTING, CONNECTED, STOPPED }

    @Volatile var state = State.NOT_PAIRED
        private set
    /** Extra line for the UI ("TV not found on this Wi-Fi", denial reason…). */
    @Volatile var detail: String? = null
        private set
    @Volatile var connectedSince = 0L
        private set
    @Volatile var sent = 0

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = java.lang.Object()
    private var worker: Thread? = null
    /** Waiting messages with the time they were queued; kept across reconnects, dropped when older than 60 s. */
    private val out = LinkedBlockingQueue<Pair<Long, JSONObject>>(64)
    @Volatile private var sock: Socket? = null
    /** Last time anything arrived from the TV (it answers every ping). */
    @Volatile private var lastRx = 0L
    @Volatile private var netCallbackSet = false

    private val watchers = CopyOnWriteArrayList<() -> Unit>()
    fun watch(w: () -> Unit) { watchers += w }
    fun unwatch(w: () -> Unit) { watchers -= w }
    fun changed() = App.ui {
        watchers.forEach { it() }
        StatusNotif.update()
    }

    private fun set(s: State, d: String? = detail) {
        val diff = s != state || d != detail
        state = s
        detail = d
        if (diff) changed()
    }

    fun start() {
        synchronized(this) {
            if (worker?.isAlive != true) worker = thread(name = "tv-link", isDaemon = true) { loop() }
        }
        if (!netCallbackSet) {
            netCallbackSet = true
            runCatching {
                App.instance.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) { Trace.log("phone network available"); kick() }
                        override fun onLost(network: Network) { Trace.log("phone network lost") }
                    })
            }
        }
        kick()
    }

    /** Wake the worker now (network back, settings changed). */
    fun kick() = synchronized(lock) { lock.notifyAll() }

    /** Drop the current connection and connect again right away (after pairing, "Reconnect"). */
    fun reconnect() {
        runCatching { sock?.close() }
        kick()
    }

    /**
     * Queues a message for the TV. If the link is down (the phone's OS may have cut it while the app was in the
     * background) this also wakes the worker so it reconnects right away and delivers it.
     */
    fun send(o: JSONObject) {
        if (PhonePrefs.token == null || PhonePrefs.stopped) return
        val item = System.currentTimeMillis() to o
        while (!out.offer(item)) out.poll()
        if (state != State.CONNECTED) {
            Trace.log("queued ${o.optString("t")} while $state, reconnecting now")
            kick()
        }
    }

    /** For state that only matters now (the unread count): sent only while connected, never queued. */
    fun sendIfConnected(o: JSONObject) {
        if (state != State.CONNECTED) return
        val item = System.currentTimeMillis() to o
        while (!out.offer(item)) out.poll()
    }

    /** Liveness check from outside (UI, notification arrives): reconnects if the TV went quiet. */
    val isAlive: Boolean get() = state == State.CONNECTED && System.currentTimeMillis() - lastRx < 40_000

    // ------------------------------------------------------------------ worker

    private fun loop() {
        var failures = 0
        while (true) {
            try {
                val stopAt = PhonePrefs.stopAt
                if (stopAt in 1..System.currentTimeMillis()) {
                    PhonePrefs.stopAt = 0L
                    PhonePrefs.stopped = true
                }
                when {
                    PhonePrefs.token == null -> { set(State.NOT_PAIRED); pause(60_000) }
                    PhonePrefs.stopped -> { set(State.STOPPED, "Disconnected. Tap Reconnect to start again."); pause(60_000) }
                    else -> {
                        if (session()) failures = 0 else failures++
                        if (PhonePrefs.token != null && !PhonePrefs.stopped && out.isEmpty()) {
                            val wait = BACKOFF[minOf(failures, BACKOFF.lastIndex)]
                            pause(wait)
                        } else if (!out.isEmpty()) pause(1_000)
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Trace.log("worker: " + Trace.why(e))
                pause(5_000)
            }
        }
    }

    private fun pause(ms: Long) = synchronized(lock) { lock.wait(ms) }

    /** One connection, until it drops. True when it was connected. */
    private fun session(): Boolean {
        val name = PhonePrefs.tvName ?: "your TV"
        set(State.CONNECTING, null)
        Trace.log("connecting to ${PhonePrefs.host}:${PhonePrefs.port}")
        var s = PhonePrefs.host?.let { connect(it, PhonePrefs.port) }
        if (s == null) {
            Trace.log("saved address failed, searching the Wi-Fi")
            set(State.SEARCHING, null)
            val found = PhonePrefs.tvId?.let { Discovery.findById(App.instance, it, 7_000) }
            if (found != null) {
                Trace.log("found TV at ${found.host}:${found.port}")
                PhonePrefs.host = found.host
                PhonePrefs.port = found.port
                s = connect(found.host, found.port)
            }
        }
        if (s == null) {
            Trace.log("TV not found")
            set(State.SEARCHING, "$name isn't reachable. Is it on, with TV Notify running, on this Wi-Fi?")
            return false
        }
        val sk: Socket = s
        sock = sk
        try {
            sk.soTimeout = 15_000
            val r = LineReader(sk.getInputStream())
            val w = LineWriter(sk.getOutputStream())
            w.send(Proto.obj("hello", "token" to PhonePrefs.token, "device" to deviceName(), "v" to Proto.VERSION))
            val first = r.readJson() ?: return false
            when (first.optString("t")) {
                "welcome" -> first.optString("name").takeIf { it.isNotBlank() }?.let { PhonePrefs.tvName = it }
                "denied" -> {
                    Trace.log("TV denied: ${first.optString("reason")}")
                    if (first.optBoolean("unpaired")) PhonePrefs.clearPairing()
                    set(State.NOT_PAIRED, first.optString("reason", "The TV refused the connection"))
                    return false
                }
                else -> return false
            }
            val stale = System.currentTimeMillis() - 60_000
            out.removeIf { it.first < stale }
            Trace.log("connected (${out.size} waiting)")
            lastRx = System.currentTimeMillis()
            connectedSince = System.currentTimeMillis()
            set(State.CONNECTED, null)
            NotifyListener.instance?.requestCount()
            w.send(Proto.obj("apps").put("list", Apps.launcherApps(App.instance)))

            sk.soTimeout = 45_000
            val reader = thread(name = "tv-link-read", isDaemon = true) {
                try {
                    while (true) {
                        val m = r.readJson() ?: break
                        lastRx = System.currentTimeMillis()
                        when (m.optString("t")) {
                            "cfg" -> {
                                PhonePrefs.blocked = Proto.strings(m.optJSONArray("blocked")).toSet()
                                PhonePrefs.content = m.optInt("content", Proto.CONTENT_FULL)
                                PhonePrefs.hideOtp = m.optBoolean("otp", true)
                                PhonePrefs.skipSilent = m.optBoolean("skipSilent", true)
                                NotifyListener.instance?.requestCount()
                            }
                            "needIcon" -> {
                                val pkg = m.optString("pkg")
                                Apps.iconPng(App.instance, pkg)?.let { send(Proto.obj("icon", "pkg" to pkg, "png" to it)) }
                            }
                        }
                    }
                    Trace.log("reader: TV closed the connection")
                } catch (e: Exception) {
                    Trace.log("reader: " + Trace.why(e))
                } finally { runCatching { sk.close() } }
            }
            var lastPing = 0L
            while (!sk.isClosed && reader.isAlive) {
                val now = System.currentTimeMillis()
                val stopAt = PhonePrefs.stopAt
                if (PhonePrefs.token == null || PhonePrefs.stopped || stopAt in 1..now) {
                    Trace.log("stopping (unpaired / stopped / timer)")
                    runCatching { w.send(Proto.obj("bye")) }
                    break
                }
                // nothing from the TV for 40 s (it answers every ping): the link is dead (TV off, IP changed…)
                if (now - lastRx > 40_000) { Trace.log("no reply from the TV for 40 s, reconnecting"); break }
                if (now - lastPing >= PING_MS) { w.send(Proto.obj("ping")); lastPing = now }
                val m = out.poll(PING_MS, TimeUnit.MILLISECONDS) ?: continue
                try { w.send(m.second) } catch (e: IOException) {
                    out.offer(m) // not delivered: keep it for the next connection
                    throw e
                }
            }
            return true
        } catch (e: IOException) {
            Trace.log("link: " + Trace.why(e))
            return state == State.CONNECTED
        } finally {
            runCatching { sk.close() }
            sock = null
            if (state == State.CONNECTED) set(State.SEARCHING, null)
        }
    }

    private fun connect(host: String, port: Int): Socket? = runCatching {
        Socket().apply {
            tcpNoDelay = true
            keepAlive = true
            connect(InetSocketAddress(host, port), 4_000)
        }
    }.getOrNull()

    fun deviceName(): String {
        val m = Build.MODEL ?: "Phone"
        val b = Build.MANUFACTURER ?: ""
        return if (m.startsWith(b, ignoreCase = true)) m else "${b.replaceFirstChar { it.uppercase() }} $m".trim()
    }

    /**
     * Pairs with a TV using the PIN shown on it (from the QR code or typed by hand).
     * Callback on the main thread with null on success, or the error to show.
     */
    fun pair(host: String, port: Int, pin: String, cb: (String?) -> Unit) {
        thread(name = "tv-pair", isDaemon = true) {
            val err = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 5_000)
                    s.soTimeout = 8_000
                    val r = LineReader(s.getInputStream())
                    val w = LineWriter(s.getOutputStream())
                    w.send(Proto.obj("hello", "pin" to pin.trim(), "device" to deviceName(), "v" to Proto.VERSION))
                    val m = r.readJson() ?: throw IOException("The TV didn't answer")
                    when (m.optString("t")) {
                        "welcome" -> {
                            PhonePrefs.token = m.optString("token")
                            PhonePrefs.tvId = m.optString("id")
                            PhonePrefs.tvName = m.optString("name").ifBlank { "TV" }
                            PhonePrefs.host = host
                            PhonePrefs.port = port
                            PhonePrefs.stopped = false
                            runCatching { w.send(Proto.obj("bye")) }
                            null
                        }
                        "denied" -> m.optString("reason", "The TV refused the PIN")
                        else -> "Unexpected answer from the TV"
                    }
                }
            } catch (e: java.net.SocketTimeoutException) {
                "Timed out. Is the TV on this Wi-Fi?"
            } catch (e: IOException) {
                "Couldn't reach $host:$port. Check that the phone and TV are on the same Wi-Fi. (${e.message})"
            }
            if (err == null) { changed(); reconnect() }
            App.ui { cb(err) }
        }
    }

    /** Forget the TV (it has to be paired again). */
    fun forget() {
        PhonePrefs.clearPairing()
        reconnect()
        changed()
    }

    private val BACKOFF = longArrayOf(2_000, 4_000, 8_000, 15_000, 30_000)
    private const val PING_MS = 15_000L
}

/** App names and icons of this phone (for the TV's filter screen and the toast icons). */
object Apps {
    private val labels = HashMap<String, String>()

    fun label(ctx: Context, pkg: String): String = synchronized(labels) {
        labels.getOrPut(pkg) {
            runCatching {
                val pm = ctx.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() })
        }
    }

    fun launcherApps(ctx: Context): org.json.JSONArray {
        val pm = ctx.packageManager
        val list = runCatching {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        }.getOrDefault(emptyList())
        val seen = HashSet<String>()
        val a = org.json.JSONArray()
        for (ri in list) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == ctx.packageName || !seen.add(pkg)) continue
            val l = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            synchronized(labels) { labels[pkg] = l }
            a.put(JSONObject().put("p", pkg).put("l", l))
        }
        return a
    }

    fun iconPng(ctx: Context, pkg: String): String? = runCatching {
        val d = ctx.packageManager.getApplicationIcon(pkg)
        val bmp = d.toBitmap(96)
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    fun Drawable.toBitmap(size: Int): Bitmap {
        if (this is BitmapDrawable && bitmap != null) return Bitmap.createScaledBitmap(bitmap, size, size, true)
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val old = copyBounds()
        setBounds(0, 0, size, size)
        draw(c)
        bounds = old
        return b
    }
}

/** Finds TV Notify receivers on the local network with NSD (mDNS / DNS-SD). */
class Discovery(ctx: Context, private val onFound: (Tv) -> Unit) {
    data class Tv(val name: String, val host: String, val port: Int, val id: String)

    private val app = ctx.applicationContext
    private val nsd = app.getSystemService(NsdManager::class.java)
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null
    private var mlock: WifiManager.MulticastLock? = null
    @Volatile private var probing = false

    fun start() {
        if (listener != null) return
        probing = true
        thread(name = "tv-probe", isDaemon = true) { probe() }
        mlock = runCatching {
            app.getSystemService(WifiManager::class.java).createMulticastLock("tvnotify").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceType.contains("_tvnotify")) synchronized(queue) { queue.addLast(info) }.also { next() }
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        listener = l
        runCatching { nsd.discoverServices(Proto.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
    }

    fun stop() {
        probing = false
        listener?.let { l -> runCatching { nsd.stopServiceDiscovery(l) } }
        listener = null
        runCatching { mlock?.release() }
        mlock = null
    }

    /** UDP broadcast probe: the TV answers with its id, name and port. Works even when mDNS is slow or blocked. */
    private fun probe() {
        val sock = runCatching { DatagramSocket().apply { broadcast = true; soTimeout = 700 } }.getOrNull() ?: return
        try {
            val targets = broadcastAddresses()
            val msg = Proto.PROBE.toByteArray()
            val buf = ByteArray(512)
            var round = 0
            while (probing && round < 8) {
                if (round % 2 == 0) for (t in targets) runCatching { sock.send(DatagramPacket(msg, msg.size, t, Proto.BEACON_PORT)) }
                round++
                while (probing) {
                    val pk = DatagramPacket(buf, buf.size)
                    try { sock.receive(pk) } catch (e: SocketTimeoutException) { break }
                    val o = runCatching { JSONObject(String(pk.data, 0, pk.length, Charsets.UTF_8)) }.getOrNull() ?: continue
                    if (o.optString("t") != "tv") continue
                    val host = pk.address?.hostAddress ?: continue
                    onFound(Tv(o.optString("name", "TV"), host, o.optInt("port", Proto.DEFAULT_PORT), o.optString("id")))
                }
            }
        } catch (_: Exception) {
        } finally { sock.close() }
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val list = ArrayList<InetAddress>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { list += it }
            }
        }
        runCatching { list += InetAddress.getByName("255.255.255.255") }
        return list.distinct()
    }

    /** NSD resolves one service at a time on older Android, so resolve them in a queue. */
    private fun next() {
        val info = synchronized(queue) {
            if (resolving || queue.isEmpty()) return
            resolving = true
            queue.removeFirst()
        }
        @Suppress("DEPRECATION")
        val ok = runCatching {
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {
                    synchronized(queue) { resolving = false }
                    next()
                }

                override fun onServiceResolved(si: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = si.host?.hostAddress
                    val id = si.attributes?.get("id")?.let { String(it) }.orEmpty()
                    if (host != null) onFound(Tv(si.serviceName.removePrefix("TV Notify · "), host, si.port, id))
                    synchronized(queue) { resolving = false }
                    next()
                }
            })
        }.isSuccess
        if (!ok) synchronized(queue) { resolving = false }
    }

    companion object {
        /** Blocking: finds the TV with this id, or null after [timeoutMs]. */
        fun findById(ctx: Context, id: String, timeoutMs: Long): Tv? {
            var result: Tv? = null
            val latch = CountDownLatch(1)
            val d = Discovery(ctx) { tv -> if (tv.id == id && result == null) { result = tv; latch.countDown() } }
            App.ui { d.start() }
            runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            App.ui { d.stop() }
            return result
        }
    }
}
