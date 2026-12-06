package com.israk.tvnotify.common

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Wire protocol: one JSON object per line over a plain TCP socket on the local Wi-Fi.
 *
 * phone → TV : hello{pin|token, device, v} · notif{…} · remove{key} · icon{pkg, png} · apps{list} · ping · bye
 * TV → phone : welcome{token, id, name} · denied{reason} · cfg{blocked, content, otp, dnd} · needIcon{pkg} · pong
 */
object Proto {
    const val SERVICE_TYPE = "_tvnotify._tcp"
    const val DEFAULT_PORT = 47800
    /** UDP: phones broadcast PROBE here, the TV answers with {id, name, port} (backup for NSD). */
    const val BEACON_PORT = 47801
    const val PROBE = "TVNOTIFY?"
    const val VERSION = 1
    const val MAX_LINE = 1 shl 20

    /** What the TV shows of a notification. */
    const val CONTENT_FULL = 0
    const val CONTENT_TITLE = 1
    const val CONTENT_APP = 2

    fun obj(type: String, vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
        put("t", type)
        for ((k, v) in pairs) when (v) {
            null -> Unit
            is Collection<*> -> put(k, JSONArray(v))
            else -> put(k, v)
        }
    }

    fun strings(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() } }
    }

    /** Text to put in a QR code for pairing. */
    fun pairUri(host: String, port: Int, pin: String, name: String): String =
        "tvnotify://pair?h=$host&p=$port&k=$pin&n=" + java.net.URLEncoder.encode(name, "UTF-8")
}

/** A phone notification as it travels to the TV. */
data class Notif(
    val key: String,
    val pkg: String,
    val app: String,
    val title: String,
    val text: String,
    val call: Boolean,
    val time: Long,
    /** sender / caller picture, base64 JPEG, small */
    val avatar: String? = null,
) {
    fun toJson(): JSONObject = Proto.obj(
        "notif", "key" to key, "pkg" to pkg, "app" to app, "title" to title, "text" to text,
        "call" to call, "time" to time, "avatar" to avatar,
    )

    companion object {
        fun from(o: JSONObject) = Notif(
            key = o.optString("key"),
            pkg = o.optString("pkg"),
            app = o.optString("app"),
            title = o.optString("title"),
            text = o.optString("text"),
            call = o.optBoolean("call"),
            time = o.optLong("time", System.currentTimeMillis()),
            avatar = o.optString("avatar").takeIf { it.isNotEmpty() },
        )
    }
}

/** Reads '\n'-terminated UTF-8 lines, refusing absurdly long ones. */
class LineReader(private val input: InputStream, private val max: Int = Proto.MAX_LINE) {
    private val buf = ByteArray(8192)
    private var len = 0
    private var pos = 0
    private val line = ByteArrayOutputStream(256)

    /** Next line, or null at end of stream. */
    fun readLine(): String? {
        line.reset()
        while (true) {
            if (pos >= len) {
                len = input.read(buf)
                pos = 0
                if (len <= 0) return null
            }
            val b = buf[pos++]
            if (b == NL) return String(line.toByteArray(), Charsets.UTF_8)
            line.write(b.toInt())
            if (line.size() > max) throw IOException("Message too long")
        }
    }

    fun readJson(): JSONObject? {
        while (true) {
            val l = readLine() ?: return null
            if (l.isBlank()) continue
            return runCatching { JSONObject(l) }.getOrNull() ?: continue
        }
    }

    private companion object { const val NL = '\n'.code.toByte() }
}

class LineWriter(private val out: OutputStream) {
    @Synchronized
    fun send(o: JSONObject) {
        out.write((o.toString() + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }
}
