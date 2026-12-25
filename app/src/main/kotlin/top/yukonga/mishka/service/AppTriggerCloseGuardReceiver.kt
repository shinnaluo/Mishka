package top.yukonga.mishka.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys
import java.util.concurrent.TimeUnit

/**
 * 自动关闭的最后一道保险。
 *
 * 正常路径是 [RootTriggerService] 自己判定并关掉隧道，但监听服务在代理连上后会主动退出前台，
 * 随时可能被系统回收；进程一旦没了，就没有任何代码去执行关闭，表现为「开启稳定、关闭时灵时不灵」。
 *
 * 所以在决定关闭时挂一个闹钟：到点先确认三件事——关闭还没落地、会话仍在、
 * 心跳时间戳已经过期（说明监听进程确实不在了）——只要都成立，就直接用 root
 * 把 STOP 指令送进 TunService，把隧道关掉。
 */
class AppTriggerCloseGuardReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CLOSE_GUARD) return
        val pending = goAsync()
        val storage = PlatformStorage(context)
        Thread {
            try {
                if (storage.getString(StorageKeys.APP_TRIGGER_CLOSE_WANTED, "0") != "1") return@Thread
                if (storage.getString(StorageKeys.APP_TRIGGER_SESSION_UP, "0") != "1") return@Thread
                val lastTick = storage.getString(StorageKeys.APP_TRIGGER_LAST_TICK_AT, "0")
                    .toLongOrNull() ?: 0L
                // 心跳还新鲜说明服务活着，让它自己按倒计时关，别抢
                if (System.currentTimeMillis() - lastTick < STALE_TICK_MS) return@Thread
                val su = RootProbe.suPath() ?: return@Thread
                Log.i(TAG, "session still up while watcher went silent, issuing stop")
                val process = ProcessBuilder(su, "-c", STOP_COMMAND)
                    .redirectErrorStream(true)
                    .start()
                if (!process.waitFor(6, TimeUnit.SECONDS)) process.destroy()
            } catch (e: Exception) {
                Log.w(TAG, "close guard failed: ${e.javaClass.simpleName}")
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }

    companion object {
        const val ACTION_CLOSE_GUARD = "top.yukonga.mishka.action.APP_TRIGGER_CLOSE_GUARD"

        private const val TAG = "AppTriggerCloseGuard"
        private const val STALE_TICK_MS = 20_000L
        private const val STOP_COMMAND =
            "am start-foreground-service -a top.yukonga.mishka.STOP -n top.yukonga.mishka/.service.MishkaTunService"
    }
}
