package com.israk.tvnotify

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: App
            private set

        val main = Handler(Looper.getMainLooper())

        /** Shared app preferences (device mode etc.). TV and phone keep their own files too. */
        val prefs: SharedPreferences get() = instance.getSharedPreferences("app", Context.MODE_PRIVATE)

        /** 0 = auto, 1 = always phone (sender), 2 = always TV (receiver). */
        var modeOverride: Int
            get() = prefs.getInt("mode", 0)
            set(v) { prefs.edit().putInt("mode", v).apply() }

        /** Auto-mode: Android TV (UI_MODE_TYPE_TELEVISION / leanback) → TV receiver, everything else → phone sender. */
        fun isTv(ctx: Context = instance): Boolean {
            when (modeOverride) { 1 -> return false; 2 -> return true }
            val ui = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            if (ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
            val pm = ctx.packageManager
            return pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
                pm.hasSystemFeature("android.software.leanback_only")
        }

        fun ui(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
        }
    }
}
