package com.israk.tvnotify.phone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/** Phone makers' own background killers (MIUI/HyperOS, ColorOS, Funtouch, EMUI, HiOS…) and where to switch them off. */
object Oem {
    private val brand = (Build.MANUFACTURER ?: "").lowercase()

    val name: String = (Build.MANUFACTURER ?: "Android").replaceFirstChar { it.uppercase() }

    private val autostart: List<ComponentName> = when {
        brand in setOf("xiaomi", "redmi", "poco") -> listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
        )
        brand in setOf("oppo", "realme", "oneplus") -> listOf(
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
        )
        brand in setOf("vivo", "iqoo") -> listOf(
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
        )
        brand in setOf("huawei", "honor") -> listOf(
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
        )
        brand in setOf("infinix", "tecno", "itel") -> listOf(
            ComponentName("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"),
        )
        else -> emptyList()
    }

    val hasAutostart get() = autostart.isNotEmpty()

    val steps: String
        get() {
            val common = "• App info → Battery → No restrictions (or \"Unrestricted\" / \"Allow background activity\").\n" +
                "• In Recents, lock TV Notify (long-press or pull down its card → Lock) so clearing apps doesn't close it."
            val extra = when {
                brand in setOf("xiaomi", "redmi", "poco") -> "\n• Autostart: On.\n• Security app → Battery → App battery saver → TV Notify → No restrictions."
                brand in setOf("oppo", "realme", "oneplus") -> "\n• Auto launch / Allow auto startup: On.\n• Battery → Allow background activity: On."
                brand in setOf("vivo", "iqoo") -> "\n• Background power consumption: Allow.\n• Auto-start: On."
                brand in setOf("huawei", "honor") -> "\n• App launch → TV Notify → Manage manually, all three switches On."
                brand == "samsung" -> "\n• Battery → Background usage limits → Never sleeping apps → add TV Notify."
                brand in setOf("infinix", "tecno", "itel") -> "\n• Phone Master → Auto-start: On, and remove TV Notify from power saving."
                else -> ""
            }
            return "$name phones can stop apps that work in the background. For TV Notify:\n\n$common$extra"
        }

    fun openAutostart(ctx: Context): Boolean {
        for (c in autostart) {
            val i = Intent().setComponent(c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { ctx.startActivity(i) }.isSuccess) return true
        }
        return false
    }

    fun openAppInfo(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
