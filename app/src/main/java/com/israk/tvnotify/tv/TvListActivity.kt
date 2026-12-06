package com.israk.tvnotify.tv

import android.app.Activity
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.LinearLayout
import android.widget.ScrollView
import com.israk.tvnotify.common.Form
import com.israk.tvnotify.common.Row
import com.israk.tvnotify.common.Ui

/** "Allowed apps" (mode=apps) and "Recent notifications" (mode=history) screens on the TV. */
class TvListActivity : Activity() {
    private lateinit var form: Form

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = this
        form = Form(c)
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            setPadding(Ui.dp(c, 64), Ui.dp(c, 30), Ui.dp(c, 64), 0)
        }
        val apps = intent.getStringExtra("mode") == "apps"
        root.addView(Ui.text(c, if (apps) "Allowed apps" else "Recent notifications", 26f, Ui.TEXT, true))
        root.addView(ScrollView(c).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, Ui.dp(c, 8), 0, Ui.dp(c, 40))
            addView(form.root)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        if (apps) buildApps() else buildHistory()
        form.root.post { (0 until form.root.childCount).map { form.root.getChildAt(it) }.firstOrNull { it is Row }?.requestFocus() }
    }

    private fun buildApps() {
        val f = form
        f.note("Turn an app off to stop its notifications. Your phone also stops sending them, so they never leave the phone.")
        val all = TvPrefs.apps().entries.sortedBy { it.value.lowercase() }
        if (all.isEmpty()) {
            f.note("No apps yet. They appear once your phone connects (it shares its app list) or sends its first notification.", Ui.WARN)
            return
        }
        val blocked = TvPrefs.blocked.toMutableSet()
        for ((pkg, label) in all) {
            f.choice(label, listOf("Blocked", "Allowed"), { if (pkg in blocked) 0 else 1 }, pkg) { v ->
                if (v == 1) blocked -= pkg else blocked += pkg
                TvPrefs.blocked = blocked
                TvService.instance?.pushConfig()
            }
        }
    }

    private fun buildHistory() {
        val f = form
        val list = TvService.instance?.history?.toList().orEmpty()
        if (list.isEmpty()) {
            f.note("Nothing yet. The last 40 notifications from your phone show up here, also the ones that arrived during Do Not Disturb.")
            return
        }
        f.action("Clear all", "Remove these ${list.size} notifications") {
            TvService.instance?.clearHistory()
            recreate()
        }
        for (n in list) {
            val time = DateUtils.getRelativeTimeSpanString(n.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            val title = n.title.ifBlank { n.app }
            f.action("${n.app} · $title", n.text.ifBlank { null }?.take(120)) {
                Ui.dialog(this).setTitle(title)
                    .setMessage((if (n.call) "Incoming call\n\n" else "") + n.text.ifBlank { "(no text)" } + "\n\n${n.app} · $time")
                    .setPositiveButton("Close", null).show()
            }.setValue(time.toString(), Ui.SUB)
        }
    }
}
