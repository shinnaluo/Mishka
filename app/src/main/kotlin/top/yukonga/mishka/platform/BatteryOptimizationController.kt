package top.yukonga.mishka.platform

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings

/**
 * 电池优化 / 后台常驻引导。
 *
 * 仅做「查询当前是否已被系统放行」与「跳转系统电池优化设置页」两件事，不在代开自启动、
 * 不做任何后台唤醒；是否放行由用户在系统侧决定。
 */
class BatteryOptimizationController(private val context: Context) {

    /** 本应用是否已被加入电池优化白名单（即系统不主动限制后台运行）。 */
    fun isIgnoring(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return runCatching {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(false)
    }

    /** 打开系统电池优化列表，由用户自行把本应用加入白名单。 */
    fun openSettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
