package top.yukonga.mishka.service

import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.viewmodel.AppProxyMode

/**
 * 按应用触发的 root 通路：不需要无障碍，靠常驻 root shell 直接看名单应用的进程。
 *
 * 为什么不再用无障碍：无障碍服务要用户去系统设置里手工开启，且窗口事件只在前台变化时给一次，
 * 判断「应用是否还在跑」仍要靠流量近似。拿到 root 之后这些都不需要——一次 `su -c` 起一个常驻
 * shell，每 [TICK_SECONDS] 秒扫一遍 /proc，只挑名单内 UID 且 `oom_score_adj < IN_USE_OOM_ADJ`
 * 的进程，把结果按行回吐，本服务据此起停代理。
 *
 * 判定阈值取 700（PREVIOUS_APP_ADJ）而不是 900（CACHED）：按 Home 退到桌面后进程还活着，
 * 但 adj 会被调到 700，此时按用户的理解「已经不在用了」，代理应当收掉；仍在播音乐 / 跑前台服务的
 * 应用 adj 在 250 以内，不会被误关。
 *
 * 所有权：只停自己拉起来的会话。用户手动开的代理不会被这里悄悄关掉，手动关掉的也不会被重新拉起。
 */
class RootTriggerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val storage by lazy { PlatformStorage(this) }
    private val controller by lazy { ProxyServiceController(this) }

    private var watcherJob: Job? = null
    private var stopJob: Job? = null

    @Volatile
    private var shell: Process? = null

    private var startedByTrigger = false
    private var needsVpnNotified = false

    private var cachedPackages: Set<String> = emptySet()
    private var cachedUids: Map<String, Int> = emptyMap()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        if (!startAsForeground()) {
            stopSelf()
            return
        }
        startWatcher()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            storage.putString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false")
            setBootReceiverEnabled(false)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopJob?.cancel()
        watcherJob?.cancel()
        scope.cancel()
        runCatching { shell?.destroy() }
        startedByTrigger = false
        super.onDestroy()
    }

    private fun startAsForeground(): Boolean = try {
        val notification = NotificationHelper.buildAppTriggerNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NotificationHelper.NOTIFICATION_ID_APP_TRIGGER, notification)
        }
        true
    } catch (e: Exception) {
        Log.e(TAG, "startForeground failed", e)
        false
    }

    /** 前台通知兼作状态指示灯：root 没授权时明确写出来，而不是让通知直接消失。 */
    private fun notifyRootWaiting(waiting: Boolean = true) {
        runCatching {
            getSystemService(android.app.NotificationManager::class.java).notify(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                NotificationHelper.buildAppTriggerNotification(this, waitingRoot = waiting),
            )
        }
    }

    /** 单条常驻 shell：名单变了就整条重开，避免在 shell 里维护可变集合。 */
    private fun startWatcher() {
        watcherJob?.cancel()
        watcherJob = scope.launch(Dispatchers.IO) {
            // 拿不到 root 不能自己把功能关掉：升级后 su 授权可能被重置，若这时静默退出，
            // 用户只会看到「通知不见了、开关还开着」。所以在这里一直等授权，并把状态写进通知。
            var attempts = 0
            while (isActive && !RootProbe.isAvailable()) {
                attempts++
                Log.w(TAG, "waiting for root grant, attempt=$attempts")
                if (attempts == 1 || attempts % 4 == 0) notifyRootWaiting()
                if (storage.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") != "true") {
                    stopSelf()
                    return@launch
                }
                delay(PROBE_RETRY_MS)
            }
            val su = RootProbe.suPath()
            if (!isActive) return@launch
            if (su == null) {
                Log.w(TAG, "su binary not found")
                notifyRootWaiting()
                stopSelf()
                return@launch
            }
            setBootReceiverEnabled(true)
            notifyRootWaiting(waiting = false)
            while (isActive) {
                if (storage.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") != "true") {
                    setBootReceiverEnabled(false)
                    stopSelf()
                    return@launch
                }
                val uids = watchedUids()
                if (uids.isEmpty()) {
                    handleTick(emptySet())
                    delay(TICK_MS)
                    continue
                }
                val ids = uids.values.toSet()
                val process = runCatching {
                    ProcessBuilder(su, "-c", watchScript(ids)).redirectErrorStream(true).start()
                }.getOrNull()
                if (process == null) {
                    Log.w(TAG, "failed to start root shell")
                    delay(RESTART_DELAY_MS)
                    continue
                }
                shell = process
                try {
                    readTicks(process, ids)
                } finally {
                    runCatching { process.destroy() }
                    shell = null
                }
                delay(RESTART_DELAY_MS)
            }
        }
    }

    /**
     * 阻塞读 shell 的输出：每行一个「仍在使用中的 uid」，[TICK_MARKER] 表示一轮扫完。
     * 读到流结束（shell 被杀 / 名单被改）就返回，由外层重开。
     */
    private fun readTicks(process: Process, ids: Set<Int>) {
        val reader = process.inputStream.bufferedReader()
        val alive = HashSet<Int>()
        while (true) {
            val line = reader.readLine() ?: return
            if (line == TICK_MARKER) {
                handleTick(alive.toSet())
                alive.clear()
                if (watchedUids().values.toSet() != ids) return
            } else {
                line.trim().toIntOrNull()?.let { alive += it }
            }
        }
    }

    private fun handleTick(aliveUids: Set<Int>) {
        val watched = watchedUids()
        val active = watched.isNotEmpty() && watched.values.any { it in aliveUids }
        val state = ProxyServiceBridge.state.value.state

        // Stopped/Error 只可能来自用户手动断开或内核异常：此时不再自动拉起，
        // 等名单内应用下次启动再触发，避免「手动关了又被打开」
        if ((state == ProxyState.Stopped || state == ProxyState.Error) && startedByTrigger) {
            startedByTrigger = false
        }

        if (active) {
            stopJob?.cancel()
            stopJob = null
            if (state == ProxyState.Running || state == ProxyState.Starting) return
            if (!controller.hasVpnPermission()) {
                if (!needsVpnNotified) {
                    needsVpnNotified = true
                    NotificationHelper.notifyAppTriggerNeedsVpn(this)
                }
                return
            }
            if (controller.start()) startedByTrigger = true
            return
        }

        if (!startedByTrigger || state != ProxyState.Running || stopJob != null) return
        stopJob = scope.launch {
            delay(STOP_GRACE_MS)
            if (ProxyServiceBridge.state.value.state == ProxyState.Running && startedByTrigger) {
                controller.stop()
                startedByTrigger = false
            }
            stopJob = null
        }
    }

    /** 名单包名 → uid。只在名单变化时重新解析，避免每 3 秒跑一遍 PackageManager。 */
    private fun watchedUids(): Map<String, Int> {
        if (storage.getString(StorageKeys.APP_PROXY_MODE, AppProxyMode.AllowAll.name) != AppProxyMode.AllowSelected.name) {
            cachedPackages = emptySet()
            cachedUids = emptyMap()
            return emptyMap()
        }
        val packages = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
        if (packages != cachedPackages) {
            cachedPackages = packages
            cachedUids = packages.mapNotNull { pkg ->
                runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull()?.let { pkg to it }
            }.toMap()
        }
        return cachedUids
    }

    /**
     * 扫描脚本：整轮不产生子进程，全靠 shell 内建命令。
     *
     * 早期版本对每个进程分别跑 `stat` / `cat`，Android 上一次 fork 就要几毫秒，一轮四五百个进程
     * 就是好几秒——这正是「打开应用要等十几二十秒」的原因。现在改成：glob 展开 /proc 下每个 pid 的
     * oom_score_adj（展开不开进程），用内建 `read` 读内容，只有 adj 达标的少数进程才去读 status 取 uid。
     * 一轮约十到几十毫秒，于是轮询间隔可以压到 1 秒。
     */
    private fun watchScript(uids: Set<Int>): String {
        val ids = uids.joinToString(" ")
        return "while :; do " +
            "for f in /proc/[0-9]*/oom_score_adj; do " +
            "read -r a < \"\$f\" 2>/dev/null || continue; " +
            "[ -n \"\$a\" ] || continue; " +
            "[ \"\$a\" -lt $IN_USE_OOM_ADJ ] 2>/dev/null || continue; " +
            "p=\${f#/proc/}; p=\${p%%/*}; " +
            "u=; " +
            "while read -r k v1 v2 v3 v4; do " +
            "if [ \"\$k\" = \"Uid:\" ]; then u=\$v1; break; fi; " +
            "done < /proc/\$p/status; " +
            "[ -n \"\$u\" ] || continue; " +
            "case \" $ids \" in *\" \$u \"*) echo \"\$u\";; esac; " +
            "done; echo $TICK_MARKER; sleep $TICK_SECONDS; done"
    }

    private fun setBootReceiverEnabled(enabled: Boolean) {
        runCatching {
            packageManager.setComponentEnabledSetting(
                ComponentName(this, AppTriggerRootBootReceiver::class.java),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    companion object {
        const val ACTION_STOP = "top.yukonga.mishka.action.STOP_APP_TRIGGER"

        private const val TAG = "RootTriggerService"

        /** 一轮扫描的间隔；脚本已无 fork，1 秒足够便宜，换来接近即时的起停 */
        private const val TICK_SECONDS = 1
        private const val TICK_MS = TICK_SECONDS * 1000L

        /** shell 意外退出后重开的间隔，避免 su 反复失败时空转 */
        private const val RESTART_DELAY_MS = 5_000L

        /** 等 root 授权的重试间隔；首次授权会弹 Magisk/KernelSU 对话框，用户点掉即可继续 */
        private const val PROBE_RETRY_MS = 15_000L

        /** 名单应用确实不在了之后，再等这么久才关代理：只要盖住「应用之间互相跳转」的空档即可 */
        private const val STOP_GRACE_MS = 2_000L

        /** adj 低于此值算「还在使用」；700 是 PREVIOUS_APP_ADJ，900 起是 cached */
        private const val IN_USE_OOM_ADJ = 700
        private const val TICK_MARKER = "T"
    }
}