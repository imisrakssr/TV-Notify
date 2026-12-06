package com.israk.tvnotify

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.israk.tvnotify.phone.PhoneActivity
import com.israk.tvnotify.tv.TvActivity

/** Opens the TV receiver UI on Android TV and the phone sender UI everywhere else. */
class LauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = if (App.isTv(this)) TvActivity::class.java else PhoneActivity::class.java
        startActivity(Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        finish()
        overridePendingTransition(0, 0)
    }
}
