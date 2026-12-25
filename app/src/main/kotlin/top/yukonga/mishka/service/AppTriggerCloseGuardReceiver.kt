package top.yukonga.mishka.service

import android.app.AlarmManager
import android.app.PendingIntent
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
 *
 * 心跳还新鲜说明进程活着，本轮不抢；但不能就此放弃兜底：进程完全可能在这次跳过后
 * 才被系统回收。这种情况下没有第二次闹钟，隧道就会一直挂着。所以跳过时再挂一道，
 * 等到下一轮心跳仍过期才动手；关闭一旦落地，状态观察者会取消同一个 PendingIntent。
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
                // 心跳还新鲜说明服务活着，让它自己按倒计时关，别抢；同时续上下一道兜底
                if (System.currentTimeMillis() - lastTick < STALE_TICK_MS) {
                    reschedule(context)
                    return@Thread
                }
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

    /** 续挂下一轮兜底；与服务端 [RootTriggerService] 用同一个请求码，取消时能一并撤掉。 */
    private fun reschedule(context: Context) {
        runCatching {
            val manager = context.getSystemService(AlarmManager::class.java) ?: return
            manager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + CLOSE_GUARD_DELAY_MS,
                guardPendingIntent(context),
            )
        }.onFailure { Log.w(TAG, "reschedule close guard failed: ${it.javaClass.simpleName}") }
    }

    private fun guardPendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        CLOSE_GUARD_REQUEST,
        Intent(context, AppTriggerCloseGuardReceiver::class.java)
            .setAction(ACTION_CLOSE_GUARD),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val ACTION_CLOSE_GUARD = "top.yukonga.mishka.action.APP_TRIGGER_CLOSE_GUARD"

        private const val TAG = "AppTriggerCloseGuard"
        private const val STALE_TICK_MS = 20_000L

        /** 与 RootTriggerService 挂/取消兜底闹钟用的是同一个 PendingIntent 请求码 */
        internal const val CLOSE_GUARD_REQUEST = 51235
        private const val CLOSE_GUARD_DELAY_MS = 15_000L
        private const val STOP_COMMAND =
            "am start-foreground-service -a top.yukonga.mishka.STOP -n top.yukonga.mishka/.service.MishkaTunService"
    }
}
