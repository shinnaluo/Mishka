package top.yukonga.mishka.service

import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.viewmodel.AppProxyMode
import java.util.Locale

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
    private var stateJob: Job? = null

    @Volatile
    private var shell: Process? = null

    private var startedByTrigger = false
    private var needsVpnNotified = false

    /** 当前是否处于前台服务状态。代理跑起来后会主动降级，把状态通知收掉。 */
    private var isForeground = false

    /** 通知里附带的上一次启动耗时，形如「检测 0.4s + 起核 2.1s」。 */
    private var lastDetail: String? = null

    /** 名单应用第一次被判为在跑的时刻，用来算检测延迟。 */
    private var detectedAt = 0L

    /** 发出启动指令的时刻，用来算起核耗时。 */
    private var startIssuedAt = 0L

    /** 上一次发启动指令的时刻，防止一拍没落定就连发好几次。 */
    private var lastStartAttemptAt = 0L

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
        startStateObserver()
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
        stateJob?.cancel()
        scope.cancel()
        runCatching { shell?.destroy() }
        startedByTrigger = false
        super.onDestroy()
    }

    /**
     * 跟代理状态走：跑起来就把状态通知收掉（VPN 自己的通知已经说明了在连），
     * 断开时再把状态通知放回来，这样通知栏只剩一条，也顺便记录一次启动耗时。
     */
    private fun startStateObserver() {
        stateJob = scope.launch {
            ProxyServiceBridge.state.collect { status ->
                when (status.state) {
                    ProxyState.Running -> {
                        recordStartCost()
                        demoteToBackground()
                    }

                    ProxyState.Stopped, ProxyState.Error -> promoteToForeground()

                    else -> Unit
                }
            }
        }
    }

    private fun recordStartCost() {
        if (startIssuedAt <= 0L) return
        val now = SystemClock.elapsedRealtime()
        val core = now - startIssuedAt
        val detect = if (detectedAt in 1 until startIssuedAt) startIssuedAt - detectedAt else 0L
        lastDetail = getString(
            R.string.notification_app_trigger_last_start,
            formatSeconds(detect),
            formatSeconds(core),
        )
        Log.i(TAG, "trigger start: detect=${detect}ms core=${core}ms")
        detectedAt = 0L
        startIssuedAt = 0L
    }

    private fun formatSeconds(ms: Long): String =
        String.format(Locale.US, "%.1fs", ms / 1000.0)

    /** 收掉状态通知，但服务继续跑；进程还被 VPN 前台服务撑着，不会被回收。 */
    private fun demoteToBackground() {
        if (!isForeground) return
        isForeground = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun promoteToForeground() {
        if (isForeground) {
            refreshNotification()
            return
        }
        if (startAsForeground()) {
            refreshNotification()
            return
        }
        // 系统不一定允许从后台重新升前台：退化成普通通知，至少状态是看得见的
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                NotificationHelper.buildAppTriggerNotification(this, detail = lastDetail),
            )
        }
    }

    private fun refreshNotification() {
        if (!isForeground) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                NotificationHelper.buildAppTriggerNotification(this, detail = lastDetail),
            )
        }
    }

    private fun startAsForeground(): Boolean = try {
        val notification = NotificationHelper.buildAppTriggerNotification(this, detail = lastDetail)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NotificationHelper.NOTIFICATION_ID_APP_TRIGGER, notification)
        }
        isForeground = true
        true
    } catch (e: Exception) {
        Log.e(TAG, "startForeground failed", e)
        false
    }

    /** 前台通知兼作状态指示灯：root 没授权时明确写出来，而不是让通知直接消失。 */
    private fun notifyRootWaiting(waiting: Boolean = true) {
        if (!isForeground) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                NotificationHelper.buildAppTriggerNotification(this, waitingRoot = waiting, detail = lastDetail),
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
        // 一拍出错绝不能把整条监听循环带走：异常逸出会让定时触发彻底失效，
        // 表现就是「开关开着但再也不会自动连」。
        runCatching { dispatchTick(aliveUids) }
            .onFailure { Log.w(TAG, "tick failed: ${it.javaClass.simpleName}", it) }
    }

    private fun dispatchTick(aliveUids: Set<Int>) {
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
            if (state == ProxyState.Running || state == ProxyState.Starting) {
                detectedAt = 0L
                return
            }
            if (!controller.hasVpnPermission()) {
                if (!needsVpnNotified) {
                    needsVpnNotified = true
                    NotificationHelper.notifyAppTriggerNeedsVpn(this)
                }
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (detectedAt == 0L) detectedAt = now
            // 上一拍刚发过、内核还在起：别连发，否则会撞上正在进行的启动协程
            if (now - lastStartAttemptAt < START_COOLDOWN_MS) return
            lastStartAttemptAt = now
            startIssuedAt = now
            val started = runCatching { controller.start() }.getOrDefault(false)
            if (started) {
                startedByTrigger = true
            } else {
                Log.w(TAG, "controller.start() returned false")
                startIssuedAt = 0L
                detectedAt = 0L
            }
            return
        }

        detectedAt = 0L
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

        /** 一轮扫描的间隔；脚本已无 fork，半秒一次也几乎不耗电，换来接近即时的起停 */
        private const val TICK_SECONDS = "0.5"
        private const val TICK_MS = 500L

        /** shell 意外退出后重开的间隔，避免 su 反复失败时空转；太大会导致这段时间完全失去感知 */
        private const val RESTART_DELAY_MS = 1_000L

        /** 发出一次启动后，这段时间内不再重复下发，等状态落到 Starting */
        private const val START_COOLDOWN_MS = 3_000L

        /** 等 root 授权的重试间隔；首次授权会弹 Magisk/KernelSU 对话框，用户点掉即可继续 */
        private const val PROBE_RETRY_MS = 15_000L

        /** 名单应用确实不在了之后，再等这么久才关代理：只要盖住「应用之间互相跳转」的空档即可 */
        private const val STOP_GRACE_MS = 1_200L

        /** adj 低于此值算「还在使用」；700 是 PREVIOUS_APP_ADJ，900 起是 cached */
        private const val IN_USE_OOM_ADJ = 700
        private const val TICK_MARKER = "T"
    }
}