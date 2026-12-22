package top.yukonga.mishka.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys

/** root 通路的开机恢复：只在功能开启时被 [RootTriggerService] 动态启用。 */
class AppTriggerRootBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val storage = PlatformStorage(context)
                if (storage.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") != "true") return
                runCatching {
                    context.startForegroundService(Intent(context, RootTriggerService::class.java))
                }
            }
        }
    }
}