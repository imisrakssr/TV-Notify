package com.israk.tvnotify.common

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Connection diary: the last events in memory (shown in the app as "Connection log")
 * and in logcat under the tag "TVNotify" (collected by tools/tvnotify-log.bat).
 */
object Trace {
    private const val MAX = 150
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(msg: String) {
        Log.i("TVNotify", msg)
        synchronized(lines) {
            lines.addLast(fmt.format(Date()) + "  " + msg)
            while (lines.size > MAX) lines.removeFirst()
        }
    }

    /** Newest first. */
    fun dump(): String = synchronized(lines) { lines.reversed().joinToString("\n") }.ifEmpty { "(nothing yet)" }

    fun why(e: Throwable?): String = if (e == null) "closed" else "${e.javaClass.simpleName}: ${e.message}"
}
