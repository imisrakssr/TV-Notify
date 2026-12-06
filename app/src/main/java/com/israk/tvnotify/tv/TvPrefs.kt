package com.israk.tvnotify.tv

import android.content.Context
import android.content.SharedPreferences
import com.israk.tvnotify.App
import com.israk.tvnotify.common.Proto
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Calendar
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Everything the TV receiver remembers. */
object TvPrefs {
    val p: SharedPreferences get() = App.instance.getSharedPreferences("tv", Context.MODE_PRIVATE)

    private class IntPref(val key: String, val def: Int) : ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = TvPrefs.p.getInt(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) { TvPrefs.p.edit().putInt(key, value).apply() }
    }

    private class BoolPref(val key: String, val def: Boolean) : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = TvPrefs.p.getBoolean(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) { TvPrefs.p.edit().putBoolean(key, value).apply() }
    }

    val POSITIONS = listOf("Top right", "Top left", "Bottom right", "Bottom left")
    val DURATIONS = intArrayOf(3, 5, 8, 12, 20)
    val SIZES = listOf("Small", "Medium", "Large")
    val OPACITY = intArrayOf(100, 90, 80, 70, 60)
    val CONTENT = listOf("Full message", "Title only", "App name only")
    val DND_SCHEDULES = listOf("Off", "22:00 – 07:00", "23:00 – 07:00", "00:00 – 08:00")
    private val DND_HOURS = arrayOf(intArrayOf(0, 0), intArrayOf(22, 7), intArrayOf(23, 7), intArrayOf(0, 8))

    var position by IntPref("position", 0)
    var durationIdx by IntPref("duration", 1)
    var size by IntPref("size", 1)
    var opacityIdx by IntPref("opacity", 1)
    var light by BoolPref("light", false)
    var content by IntPref("content", Proto.CONTENT_FULL)
    var hideOtp by BoolPref("hideOtp", true)
    var dnd by BoolPref("dnd", false)
    var dndSchedule by IntPref("dndSchedule", 0)
    var sound by BoolPref("sound", true)
    var interactive by BoolPref("interactive", false)
    var bootStart by BoolPref("bootStart", true)
    /** Don't show what was silenced on the phone. */
    var skipSilent by BoolPref("skipSilent", true)
    /** Bell + number of notifications still in the phone's notification panel. */
    var counter by BoolPref("counter", true)

    val durationMs: Long get() = DURATIONS[durationIdx.coerceIn(0, DURATIONS.lastIndex)] * 1000L
    val opacity: Int get() = OPACITY[opacityIdx.coerceIn(0, OPACITY.lastIndex)]

    /** Manual DND, or inside the chosen night window. */
    fun dndActive(): Boolean {
        if (dnd) return true
        val s = dndSchedule
        if (s <= 0 || s >= DND_HOURS.size) return false
        val (from, to) = DND_HOURS[s].let { it[0] to it[1] }
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (from < to) h in from until to else h >= from || h < to
    }

    /** Stable id of this TV, so the phone finds it again after the IP changes. */
    val tvId: String
        get() = p.getString("tvId", null) ?: randomHex(4).also { p.edit().putString("tvId", it).apply() }

    var token: String?
        get() = p.getString("token", null)
        set(v) { p.edit().putString("token", v).apply() }

    var phoneName: String?
        get() = p.getString("phoneName", null)
        set(v) { p.edit().putString("phoneName", v).apply() }

    fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return b.joinToString("") { "%02x".format(it) }
    }

    // ---- app filter ----

    var blocked: Set<String>
        get() = p.getStringSet("blocked", emptySet())!!.toSet()
        set(v) { p.edit().putStringSet("blocked", HashSet(v)).apply() }

    /** package → app name, for the "Allowed apps" screen. */
    fun apps(): Map<String, String> {
        val o = runCatching { JSONObject(p.getString("apps", "{}")!!) }.getOrElse { JSONObject() }
        val m = HashMap<String, String>()
        for (k in o.keys()) m[k] = o.optString(k)
        return m
    }

    @Synchronized
    fun rememberApp(pkg: String, label: String) {
        if (pkg.isBlank() || label.isBlank()) return
        val o = runCatching { JSONObject(p.getString("apps", "{}")!!) }.getOrElse { JSONObject() }
        if (o.optString(pkg) == label) return
        o.put(pkg, label)
        p.edit().putString("apps", o.toString()).apply()
    }

    /** The phone's app list ({p, l} objects) merged into the known apps. */
    @Synchronized
    fun mergeApps(list: JSONArray?) {
        if (list == null) return
        val o = runCatching { JSONObject(p.getString("apps", "{}")!!) }.getOrElse { JSONObject() }
        for (i in 0 until list.length()) {
            val a = list.optJSONObject(i) ?: continue
            val pkg = a.optString("p")
            val label = a.optString("l")
            if (pkg.isNotBlank() && label.isNotBlank()) o.put(pkg, label)
        }
        p.edit().putString("apps", o.toString()).apply()
    }
}
