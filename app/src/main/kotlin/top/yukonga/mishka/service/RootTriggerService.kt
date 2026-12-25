package top.yukonga.mishka.service

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.AppTriggerHolder
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import java.util.Locale
import java.util.Random
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * 按应用触发的 root 通路：不需要无障碍，也不做高频轮询。
 *
 * 两条数据来源，事件优先、心跳保命：
 *
 * 1. **事件流**（主）：常驻 logcat 只订阅 am_proc_start 与 am_proc_died 两类事件。
 *    AMS 在进程创建与死亡时各写一条结构化事件，所以「名单应用起来了」和「名单应用死透了」
 *    都是系统主动通知；静默期 CPU 完全不醒，比定时扫进程表省一到两个量级。
 * 2. **心跳**（兜底）：每 HEARTBEAT_MS 扫一次进程表。厂商 ROM 可能裁剪日志缓冲区或丢事件，
 *    靠这一拍保证「事件全丢」时功能仍然成立，最坏情况多等半拍。
 *
 * 判定语义没变：名单内 UID 只要还有 oom_score_adj 低于 IN_USE_OOM_ADJ 的进程就算「在用」，
 * 进程全部消失才关代理。所以后台放歌、跑下载不会被误关，退回桌面也不会立刻断。
 *
 * 所有权：只停自己拉起来的会话。用户手动开的不会被悄悄关掉，手动关掉的也不会被重新拉起。
 *
 * 熄屏分级待机：锁屏后没人能「打开」名单应用，于是停掉最贵的 logcat 事件流，
 * 心跳降频到 15 秒继续推动关闭倒计时；等代理关掉且名单里没有活进程，才彻底停掉心跳，
 * 只留服务壳子接亮屏广播。亮屏恢复满速并立刻补扫一拍。
 */
class RootTriggerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val storage by lazy { PlatformStorage(this) }
    private val controller by lazy { ProxyServiceController(this) }

    private var watcherJob: Job? = null
    private var stopJob: Job? = null
    private var stateJob: Job? = null
    private var confirmJob: Job? = null

    @Volatile
    private var eventShell: Process? = null

    @Volatile
    private var heartbeatShell: Process? = null

    private var startedByTrigger = false

    /**
     * 本次会话里是否真的见过名单应用在前台。
     *
     * 用来区分「用户自己/外部自动化开的代理」和「我们开的代理」：没有这个标记时，
     * 任何一次「名单里没有前台应用」的判定都会立刻关掉用户手动开的会话，
     * 反过来只用 startedByTrigger 判断的话，ShortX、磁贴、外部 intent 起的会话
     * 永远不会被自动关闭——这正是「自动开启有效、自动关闭失效」的根源。
     */
    private var sawWatchedForeground = false
    private var needsVpnNotified = false

    /** 这次 Stopped 是我们自己发起的，别误判成用户手动关闭。 */
    private var stopRequestedByUs = false

    /** 用户手动关过：名单应用还在跑就不要自动拉起，等他重新打开某个名单应用。 */
    private var userStopped = false

    /** 当前是否处于前台服务状态。代理跑起来后会主动降级，把状态通知收掉。 */
    private var isForeground = false

    /** 通知里附带的上一次启动耗时，形如「检测 0.4s + 起核 2.1s」。 */
    private var lastDetail: String? = null

    /** 第一次发现名单应用在跑的时刻，用来算检测延迟。 */
    private var detectedAt = 0L

    /** 发出启动指令的时刻，用来算起核耗时。 */
    private var startIssuedAt = 0L

    /** 上一次发启动指令的时刻，防止一拍没落定就连发好几次。 */
    private var lastStartAttemptAt = 0L

    /** 发出停止指令的时刻，用来算关闭耗时。 */
    private var stopIssuedAt = 0L

    /** 最近一次启动的耗时明细（毫秒）与触发来源，拼进设置页的诊断行。 */
    private var lastDetectMs = -1L
    private var lastCoreMs = -1L
    private var lastStopMs = -1L
    private var lastFromEvent = false

    /** 最近一拍里仍被判「在用」的进程（包名 + 最低 adj），写进设置页诊断行。 */
    private var aliveDetail = ""
    private var lastDiagWriteAt = 0L

    // 决策轨迹的节流与上一条状态，用于「状态一变就记、没变才降频」
    private var lastDiagLogAt = 0L
    private var lastLoggedActive = false
    private var lastLoggedState = ProxyState.Stopped
    private val logTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** 最近一次被切到前台的包（不限于名单内），以及名单应用最后一次在前台的时刻。 */
    @Volatile
    private var lastResumedPkg: String? = null
    private var lastWatchedResumeAt = 0L

    /**
     * 上一拍的前台状态。只用来识别「从后台回到前台」这个上升沿：
     * 手动关闭的封印不能被「一直待在前台的同一个应用」立刻解除，
     * 但用户离开再回来时必须能解除，否则再进前台就再也拉不起来了。
     */
    private var foregroundNow = false

    /** 当前让代理保持开启的触发应用（多开时随机挑一个，候选集变化才重挑）。 */
    private var holderPkg: String? = null
    private val labelCache = HashMap<String, String>()
    private val random = Random()

    /** 启动失败后的补试，别等下一拍心跳（最多 [START_RETRY_MAX] 次）。 */
    private var startRetryJob: Job? = null
    private var startRetryCount = 0
    private var lastStartFailure = ""

    /** 最近一次 decide() 里「名单里还有活进程」的结论，熄屏深度待机用它。 */
    @Volatile
    private var lastProcessAlive = false

    /** 亮屏状态：亮屏时的进程启动可以立刻当作「用户打开了应用」，熄屏时不行（那是推送在唤醒） */
    @Volatile
    private var screenOn = true

    /**
     * 熄屏待机闸门。熄屏后没有人看界面，名单应用也不可能被用户「打开」，
     * 但常驻的 su shell、logcat 事件流和每 3 秒一次的心跳会一直把 CPU 叫醒。
     * 所以熄屏就停掉这两条通路，亮屏再恢复并立刻补扫一拍。
     * 用 Flow 而不是轮询标记：挂起期间协程真的睡着，不产生任何定时唤醒。
     */
    private val idleGate = MutableStateFlow(false)

    /** 熄屏且没事可做时的深度待机：心跳也停，只剩亮屏广播能唤醒。 */
    private val deepIdle = MutableStateFlow(false)

    /** 当前心跳间隔（秒）。熄屏降频，但仍要跑，否则关闭倒计时没人推动。 */
    @Volatile
    private var heartbeatSec = HEARTBEAT_SECONDS

    /** 熄屏视同离开界面：让关闭倒计时开始走，否则锁屏后代理会一直挂着。 */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Log.i(TAG, "screen off, foreground cleared")
                    screenOn = false
                    lastResumedPkg = null
                    enterIdle()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    exitIdle()
                }
            }
        }
    }

    private var cachedPackages: Set<String> = emptySet()

    // === 熄屏待机 ===

    /**
     * 熄屏：只停掉最贵的 logcat 事件流（一直有行就一直在唤醒读线程），
     * 心跳降频到 [IDLE_HEARTBEAT_SECONDS] 继续跑 —— 关闭倒计时由它推动，
     * 停掉心跳就会卡在「熄屏后代理一直开着不关」。
     * 等代理关掉、名单里也确实没有活进程了，再进 [deepIdle] 彻底停。
     */
    private fun enterIdle() {
        if (idleGate.value) return
        idleGate.value = true
        heartbeatSec = IDLE_HEARTBEAT_SECONDS
        Log.i(TAG, "idle: screen off, event stream paused, heartbeat ${heartbeatSec}s")
        runCatching { eventShell?.destroy() }
        // 心跳 shell 里写死了间隔，销毁让它按新间隔重建
        runCatching { heartbeatShell?.destroy() }
        eventShell = null
        heartbeatShell = null
    }

    /** 亮屏：恢复满速事件流与心跳，并立刻补扫一次，不等第一个心跳。 */
    private fun exitIdle() {
        val wasIdle = idleGate.value || deepIdle.value
        idleGate.value = false
        deepIdle.value = false
        heartbeatSec = HEARTBEAT_SECONDS
        if (!wasIdle) return
        Log.i(TAG, "idle: screen on, watcher resumed")
        runCatching { heartbeatShell?.destroy() }
        heartbeatShell = null
        scope.launch(Dispatchers.IO) {
            val packages = watchedPackages()
            if (packages.isEmpty()) return@launch
            val su = RootProbe.suPath() ?: return@launch
            val adj = runCatching { scanOnce(su) }.getOrNull() ?: return@launch
            dispatchTick(adj, scanned = true)
        }
    }

    /**
     * 熄屏 + 代理没在跑 + 名单里没有活进程 = 接下来不可能有任何事发生，
     * 连降频心跳都可以停掉，只等亮屏广播。判定用的 [lastProcessAlive] 来自最近一次 decide()。
     */
    private fun evaluateDeepIdle() {
        if (screenOn || deepIdle.value) return
        val state = ProxyServiceBridge.state.value.state
        val busy = lastProcessAlive || stopJob != null ||
            state == ProxyState.Running || state == ProxyState.Starting || state == ProxyState.Stopping
        if (busy) return
        deepIdle.value = true
        Log.i(TAG, "deep idle: proxy off and no watched process, heartbeat stopped")
        runCatching { heartbeatShell?.destroy() }
        heartbeatShell = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        // 服务被系统回收后会被 START_STICKY 重建，内存里的归属标记跟着丢，
        // 代理就会变成「没人认领」而永远不关。所以归属状态从存储里恢复。
        startedByTrigger = storage.getString(StorageKeys.APP_TRIGGER_OWNED, "false") == "true"
        userStopped = storage.getString(StorageKeys.APP_TRIGGER_USER_STOP, "false") == "true"
        val state = ProxyServiceBridge.state.value.state
        if (startedByTrigger && (state == ProxyState.Stopped || state == ProxyState.Error)) {
            // 代理早就没了，标记是残留，清掉免得以后误关别人手动开的会话
            setOwned(false)
        }
        // 进程被回收重建后这个标记也跟着丢：owned 的会话必然见过名单应用前台才被我们拉起，
        // 按归属恢复它；否则重建时名单应用已退到后台，再也不会有人把标记置真，自动关闭会一直卡在第一关
        sawWatchedForeground = startedByTrigger
        if (!startAsForeground()) {
            stopSelf()
            return
        }
        startStateObserver()
        startWatcher()
        runCatching {
            val pm = getSystemService(POWER_SERVICE) as? android.os.PowerManager
            screenOn = pm?.isInteractive ?: true
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            })
        }.onFailure { Log.w(TAG, "screen receiver register failed: ${it.javaClass.simpleName}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            disableAndStop()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        stopJob?.cancel()
        confirmJob?.cancel()
        startRetryJob?.cancel()
        watcherJob?.cancel()
        stateJob?.cancel()
        scope.cancel()
        runCatching { eventShell?.destroy() }
        runCatching { heartbeatShell?.destroy() }
        AppTriggerHolder.clear()
        startedByTrigger = false
        super.onDestroy()
    }

    // === 状态与通知 ===

    /**
     * 跟代理状态走：跑起来就把状态通知收掉（VPN 自己的通知已经说明了在连），
     * 断开时再把状态通知放回来，这样通知栏只剩一条，也顺便记录一次启动耗时。
     */
    private fun startStateObserver() {
        stateJob = scope.launch {
            var previous: ProxyState? = null
            ProxyServiceBridge.state.collect { status ->
                when (status.state) {
                    ProxyState.Running -> {
                        recordStartCost()
                        storage.putString(StorageKeys.APP_TRIGGER_SESSION_UP, "1")
                        demoteToBackground()
                    }

                    ProxyState.Stopped, ProxyState.Error -> {
                        recordStopCost()
                        sawWatchedForeground = false
                        storage.putString(StorageKeys.APP_TRIGGER_SESSION_UP, "0")
                        storage.putString(StorageKeys.APP_TRIGGER_CLOSE_WANTED, "0")
                        cancelCloseGuard()
                        // 只处理「从运行中掉下来」这件事：服务刚起来时状态本来就是 Stopped，
                        // 把那次当成用户手动关闭的话，第一次自动连接就再也起不来了
                        if (previous == ProxyState.Running || previous == ProxyState.Stopping) {
                            if (stopRequestedByUs) {
                                stopRequestedByUs = false
                            } else {
                                // 不是我们关的，那就是用户自己关的：别再偷偷拉起来
                                setUserStopped(true)
                            }
                        }
                        promoteToForeground()
                    }

                    else -> Unit
                }
                previous = status.state
            }
        }
    }

    private fun recordStartCost() {
        if (startIssuedAt <= 0L) return
        val now = SystemClock.elapsedRealtime()
        lastCoreMs = now - startIssuedAt
        lastDetectMs = if (detectedAt in 1 until startIssuedAt) startIssuedAt - detectedAt else 0L
        lastDetail = getString(
            R.string.notification_app_trigger_last_start,
            formatSeconds(lastDetectMs),
            formatSeconds(lastCoreMs),
        )
        Log.i(TAG, "trigger start: detect=${lastDetectMs}ms core=${lastCoreMs}ms event=$lastFromEvent")
        detectedAt = 0L
        startIssuedAt = 0L
        persistCost()
    }

    /** 关闭耗时：从我下发 stop 的那一刻算到状态落到 Stopped，含 VPN 拆除。 */
    private fun recordStopCost() {
        if (stopIssuedAt <= 0L) return
        lastStopMs = SystemClock.elapsedRealtime() - stopIssuedAt
        Log.i(TAG, "trigger stop: total=${lastStopMs}ms")
        stopIssuedAt = 0L
        persistCost()
    }

    /** 把耗时摘要写到存储，设置页/名单页直接读，不必依赖那条会被收掉的通知。 */
    private fun persistCost() {
        val event = getString(R.string.app_trigger_source_event)
        val heartbeat = getString(R.string.app_trigger_source_heartbeat)
        runCatching {
            storage.putString(
                StorageKeys.APP_TRIGGER_LAST_COST,
                getString(
                    R.string.app_trigger_last_cost,
                    if (lastCoreMs < 0) "-" else formatSeconds(lastDetectMs + lastCoreMs),
                    if (lastCoreMs < 0) "-" else formatSeconds(lastDetectMs),
                    if (lastFromEvent) event else heartbeat,
                    if (lastStopMs < 0) "-" else formatSeconds(lastStopMs),
                ),
            )
        }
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
                NotificationHelper.buildAppTriggerNotification(this),
            )
        }
    }

    /**
     * 下发启动前把本服务升回前台。
     *
     * Android 12 起，后台应用调用 startForegroundService 会被系统直接拒绝
     * （ForegroundServiceStartNotAllowedException）。代理连上后本服务会主动降级成后台，
     * 于是「断开 → 应用切回前台 → 再连」这条路上，启动指令必然失败。先把自身升回前台，
     * 应用就有了前台状态，拉起 VPN 服务才会被放行。
     */
    private fun ensureForeground() {
        if (isForeground) return
        if (!startAsForeground()) {
            Log.w(TAG, "promote to foreground failed before start")
        }
    }

    /** 启动指令失败（多数是系统一瞬间的拒绝）后 1 秒补试，最多 [START_RETRY_MAX] 次。 */
    private fun scheduleStartRetry() {
        if (startRetryCount >= START_RETRY_MAX) return
        startRetryJob?.cancel()
        startRetryJob = scope.launch {
            delay(START_RETRY_DELAY_MS)
            startRetryCount++
            val su = RootProbe.suPath()
            val adj = if (su != null) scanOnce(su) else null
            if (adj != null) {
                dispatchTick(adj, scanned = true, startHint = true)
            } else {
                dispatchTick(emptyMap(), scanned = true, startHint = true)
            }
        }
    }

    /**
     * 刷新「谁让代理保持开启」，供代理通知右下角显示。
     *
     * 多个同时在用就随机挑一个：反正目的是让用户知道自己刚才打开的是哪个应用，
     * 候选集不变就一直沿用同一个，免得每秒在几个名字之间跳。
     */
    private fun updateHolder(active: Boolean, foregroundPkgs: Collection<String>) {
        val candidates = if (active && foregroundPkgs.isNotEmpty()) foregroundPkgs.toList() else emptyList()
        if (!active || candidates.isEmpty()) {
            holderPkg = null
            if (AppTriggerHolder.label != null) AppTriggerHolder.clear()
            return
        }
        val current = holderPkg
        if (current == null || current !in candidates) {
            holderPkg = candidates[random.nextInt(candidates.size)]
        }
        val pkg = holderPkg ?: return
        val label = appLabel(pkg)
        if (AppTriggerHolder.packageName != pkg || AppTriggerHolder.label != label) {
            AppTriggerHolder.set(pkg, label)
        }
    }

    private fun appLabel(pkg: String): String = labelCache.getOrPut(pkg) {
        runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg.substringAfterLast('.'))
    }

    private fun refreshNotification() {
        if (!isForeground) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NotificationHelper.NOTIFICATION_ID_APP_TRIGGER,
                NotificationHelper.buildAppTriggerNotification(this),
            )
        }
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
                NotificationHelper.buildAppTriggerNotification(this, waitingRoot = waiting),
            )
        }
    }

    private fun enabled(): Boolean =
        storage.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") == "true"

    private fun disableAndStop() {
        storage.putString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false")
        setOwned(false)
        setUserStopped(false)
        // 关掉触发功能时代理本身保持运行：必须同时撤掉兜底闹钟并清掉关闭三键，
        // 否则服务停摆后心跳过期，守卫闹钟会按残留的 CLOSE_WANTED/SESSION_UP 把还在跑的隧道 STOP 掉
        cancelCloseGuard()
        storage.putString(StorageKeys.APP_TRIGGER_SESSION_UP, "0")
        storage.putString(StorageKeys.APP_TRIGGER_CLOSE_WANTED, "0")
        storage.putString(StorageKeys.APP_TRIGGER_LAST_TICK_AT, "0")
        sawWatchedForeground = false
        setBootReceiverEnabled(false)
        AppTriggerHolder.clear()
        stopSelf()
    }

    // === 采集：事件流 + 心跳 ===

    private fun startWatcher() {
        watcherJob?.cancel()
        migrateTriggerPackages()
        watcherJob = scope.launch(Dispatchers.IO) {
            // 拿不到 root 不能自己把功能关掉：升级后 su 授权可能被重置，若这时静默退出，
            // 用户只会看到「通知不见了、开关还开着」。所以在这里一直等授权，并把状态写进通知。
            var attempts = 0
            while (isActive && !RootProbe.isAvailable()) {
                attempts++
                Log.w(TAG, "waiting for root grant, attempt=$attempts")
                if (attempts == 1 || attempts % 4 == 0) notifyRootWaiting()
                if (!enabled()) {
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
            launch { runEventStream(su) }
            launch { runHeartbeat(su) }
        }
    }

    /**
     * 主通路：只订阅进程启停事件。进程创建事件在进程刚起来时就写入，比任何轮询都早；
     * 死亡事件只给进程名，所以再补一次存在性确认（同一应用可能有多个进程）。
     */
    private suspend fun runEventStream(su: String) {
        while (currentCoroutineContext().isActive) {
            if (!enabled()) {
                disableAndStop()
                return
            }
            idleGate.first { !it }
            val process = runCatching {
                ProcessBuilder(su, "-c", EVENT_COMMAND).redirectErrorStream(true).start()
            }.getOrNull()
            if (process == null) {
                Log.w(TAG, "failed to start event stream")
                delay(RESTART_DELAY_MS)
                continue
            }
            eventShell = process
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) onEventLine(line)
                }
            } catch (e: Exception) {
                Log.w(TAG, "event stream interrupted: ${e.javaClass.simpleName}")
            } finally {
                runCatching { process.destroy() }
                eventShell = null
            }
            Log.i(TAG, "event stream ended, restarting")
            delay(RESTART_DELAY_MS)
        }
    }

    /** 兜底通路：低频扫一遍进程表。事件全丢时功能仍然成立，只是最多慢半拍。 */
    private suspend fun runHeartbeat(su: String) {
        while (currentCoroutineContext().isActive) {
            if (!enabled()) {
                disableAndStop()
                return
            }
            deepIdle.first { !it }
            val packages = watchedPackages()
            if (packages.isEmpty()) {
                dispatchTick(emptyMap(), scanned = true)
                delay(HEARTBEAT_MS)
                continue
            }
            val interval = heartbeatSec
            val process = runCatching {
                ProcessBuilder(su, "-c", heartbeatScript(interval)).redirectErrorStream(true).start()
            }.getOrNull()
            if (process == null) {
                Log.w(TAG, "failed to start heartbeat shell")
                delay(RESTART_DELAY_MS)
                continue
            }
            heartbeatShell = process
            try {
                readTicks(process, packages, interval)
            } catch (e: Exception) {
                Log.w(TAG, "heartbeat interrupted: ${e.javaClass.simpleName}")
            } finally {
                runCatching { process.destroy() }
                heartbeatShell = null
            }
            delay(RESTART_DELAY_MS)
        }
    }

    private fun onEventLine(line: String) {
        val watched = watchedPackages()
        if (watched.isEmpty()) return

        if (line.contains("am_proc_start")) {
            // 必须用进程名判断，不能看 UID：Google 全家桶共用一个 shared uid，
            // 按 UID 判断的话任何一个谷歌组件起来都会把名单里的应用当成启动了
            val groups = START_EVENT.find(line)?.groupValues ?: return
            val name = groups.getOrNull(4) ?: return
            val type = groups.getOrNull(5)?.trim().orEmpty()
            val pkg = matchWatched(name, watched) ?: return
            Log.i(TAG, "event: watched process started, $name type=$type")
            // 只有「用户真的把应用界面打开了」（activity 型启动）才解除手动关闭的封印。
            // 常驻的 push/同步/前台服务会周期性重启进程，若按任何进程启动都解封，
            // 用户手动关掉代理后会被这些后台重启一次次重新拉起来。
            // 启动类事件不带 adj，分不清「用户打开界面」和「后台服务重启」，所以一律
            // 重新扫一遍再判：activity 型带上 startHint 保证这一次先连上，
            // 其余类型只更新进程存活，绝不计入「用户在用」的前台时间。
            if (type == "activity") {
                setUserStopped(false)
                requestScan(startHint = true)
            } else {
                requestScan(startHint = false)
            }
            return
        }

        // 已经在内存里（cached）的应用被切回前台时不会产生进程创建事件，
        // 只有 Activity 的 resume 事件，所以这一条必须一起订阅。
        if (line.contains("am_resume_activity")) {
            val pkg = parseResumedPackage(line) ?: return
            // 只留作诊断：前台到底是谁，以扫描到的 adj 为准
            lastResumedPkg = pkg
            val watchedHit = pkg in watched
            if (watchedHit) {
                Log.i(TAG, "event: watched activity resumed, $pkg")
                setUserStopped(false)
            }
            // 名单应用切回来要立刻连（startHint）；别的应用切到前台，就重新扫一遍，
            // 让「已经离开名单应用」这件事由 adj 落到判定里，倒计时从这一拍开始走
            requestScan(startHint = watchedHit)
            return
        }

        if (line.contains("am_proc_died")) {
            val name = DIED_EVENT.find(line)?.groupValues?.getOrNull(3) ?: return
            if (matchWatched(name, watched) != null) {
                Log.i(TAG, "event: watched process died, $name")
                scheduleDeathConfirm()
            }
        }
    }

    /**
     * 从 am_resume_activity 的原始行里取被切到前台的包名。
     *
     * 标准字段是 [User,ActivityRecordId,Token,TaskId,Component]，但字段个数能被厂商 ROM 改；
     * 正则对不上时退回到「行里第一个 pkg/Activity 形状的片段」。这条信号一丢，应用切回前台
     * 就不会自动连（进程还在内存，不会再有进程创建事件），所以宁可宽一点也不放过。
     */
    private fun parseResumedPackage(line: String): String? {
        RESUME_EVENT.find(line)?.groupValues?.getOrNull(5)
            ?.substringBefore('/')
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        return COMPONENT_TOKEN.find(line)?.groupValues?.getOrNull(1)
    }

    /** 进程名可能是 pkg 或 pkg:子进程名，统一还原成包名；不在名单里返回 null。 */
    private fun matchWatched(rawName: String, watched: Set<String>): String? {
        val processName = sanitize(rawName)
        if (processName.isEmpty()) return null
        return when {
            processName in watched -> processName
            processName.contains(':') && processName.substringBefore(':') in watched -> processName.substringBefore(':')
            else -> null
        }
    }

    /** cmdline 是按 NUL 分隔的原始字节，读出来可能带不可见字符或命令行参数，只保留可打印的进程名部分。 */
    private fun sanitize(rawName: String): String =
        rawName.takeWhile { it.code in 32..126 }.trim().substringBefore(' ')

    /**
     * 死了一个进程不代表应用没了（多进程很常见），所以再确认一次。
     * 事件常常成串到达（主进程和子进程一起挂），加一点去抖只扫一遍。
     */
    private fun scheduleDeathConfirm() = requestScan()

    /**
     * 事件只负责「叫醒」：真正的前台/存活判定一律以扫描到的 oom_score_adj 为准。
     *
     * 事件行里没有 adj，进程创建事件分不清「用户打开了界面」还是「后台服务重启」，
     * resume 事件在切换应用时又可能丢。以前拿事件推断前台，后台服务一重启就把关闭
     * 倒计时清零，表现就是「没有会触发的进程了，代理就是不关」。现在事件只触发一次
     * 扫描（100ms 去抖，成串事件只扫一遍），判定完全由 adj 说话。
     *
     * [startHint] 只用于「用户确实打开了名单应用」的那一次：进程刚起来时 adj 可能
     * 还在前台档位之上，放行这一拍能保证立即连上，且只影响这一拍。
     */
    private fun requestScan(startHint: Boolean = false) {
        confirmJob?.cancel()
        confirmJob = scope.launch(Dispatchers.IO) {
            delay(CONFIRM_DEBOUNCE_MS)
            val su = RootProbe.suPath() ?: return@launch
            val adj = scanOnce(su) ?: return@launch
            dispatchTick(adj, fromEvent = true, scanned = true, startHint = startHint)
        }
    }

    /** 一次性扫描：只跑一轮，读到流结束就返回；卡住则超时强杀。 */
    private suspend fun scanOnce(su: String): Map<String, Int>? = withContext(Dispatchers.IO) {
        val packages = watchedPackages()
        if (packages.isEmpty()) return@withContext emptyMap<String, Int>()
        val process = runCatching {
            ProcessBuilder(su, "-c", scanBody()).redirectErrorStream(true).start()
        }.getOrNull() ?: return@withContext null
        val watchdog = launch {
            delay(SCAN_TIMEOUT_MS)
            runCatching { process.destroy() }
        }
        try {
            val text = process.inputStream.bufferedReader().readText()
            val adj = HashMap<String, Int>()
            text.lineSequence().forEach { line ->
                parseScanLine(line, packages)?.let { (pkg, value) ->
                    val old = adj[pkg]
                    if (old == null || value < old) adj[pkg] = value
                }
            }
            adj
        } catch (e: Exception) {
            Log.w(TAG, "scanOnce failed: ${e.javaClass.simpleName}")
            null
        } finally {
            watchdog.cancel()
            runCatching { process.destroy() }
        }
    }

    /**
     * 阻塞读心跳输出：每行一个「pid|adj|进程名」，TICK_MARKER 表示一轮扫完。
     * 读到流结束（shell 被杀 / 名单被改）就返回，由外层重开。
     */
    private fun readTicks(process: Process, packages: Set<String>, intervalSec: Int) {
        val reader = process.inputStream.bufferedReader()
        val adj = HashMap<String, Int>()
        while (true) {
            val line = reader.readLine() ?: return
            if (line == TICK_MARKER) {
                dispatchTick(adj.toMap(), scanned = true)
                adj.clear()
                if (watchedPackages() != packages || heartbeatSec != intervalSec) return
            } else {
                parseScanLine(line, packages)?.let { (pkg, value) ->
                    val old = adj[pkg]
                    // 同一个应用多个进程时取最小的 adj：有一个在前台就算在用
                    if (old == null || value < old) adj[pkg] = value
                }
            }
        }
    }

    /** 扫描输出「pid|adj|cmdline」，cmdline 里的 NUL 已经由 read 拼成一行，匹配仍交给 Kotlin。 */
    private fun parseScanLine(line: String, packages: Set<String>): Pair<String, Int>? {
        val first = line.indexOf('|')
        if (first <= 0) return null
        val second = line.indexOf('|', first + 1)
        if (second <= first) return null
        val adj = line.substring(first + 1, second).trim().toIntOrNull() ?: return null
        val pkg = matchWatched(line.substring(second + 1), packages) ?: return null
        return pkg to adj
    }

    // === 决策 ===

    private fun dispatchTick(
        adj: Map<String, Int>,
        fromEvent: Boolean = false,
        scanned: Boolean = false,
        startHint: Boolean = false,
    ) {
        recordAlive(adj)
        storage.putString(StorageKeys.APP_TRIGGER_LAST_TICK_AT, System.currentTimeMillis().toString())
        // 一拍出错绝不能把整条监听链带走：异常逸出会让自动起停彻底失效。
        runCatching { decide(adj, fromEvent, scanned, startHint) }
            .onFailure { Log.w(TAG, "tick failed: ${it.javaClass.simpleName}", it) }
        runCatching { evaluateDeepIdle() }
    }

    /** 把「谁还被算在运行、adj 多少」写进存储：关闭不生效时，只有这些数字能说明卡在哪。 */
    private fun recordAlive(adj: Map<String, Int>) {
        // 只记录扫描得到的真实 adj；事件通路那些 -1 不写，免得诊断行忽明忽暗
        val reason = if (adj.values.any { it >= 0 }) "scan" else "event"
        val text = "[" + adj.entries
            .filter { it.value >= 0 }
            .sortedBy { it.key }
            .joinToString(" ") { "${it.key}(${it.value})" } +
            "] " + reason + " fg=" + (lastResumedPkg ?: "-")
        val now = SystemClock.elapsedRealtime()
        if (text == aliveDetail && now - lastDiagWriteAt < DIAG_INTERVAL_MS) return
        aliveDetail = text
        lastDiagWriteAt = now
        runCatching { storage.putString(StorageKeys.APP_TRIGGER_LAST_ALIVE, text) }
    }

    /**
     * 一拍判定。输入只有扫描到的 adj（事件拍也会先扫再送进来），
     * 所以「前台是谁」「还剩哪些进程」都能从数据本身读出来，不再依赖事件是否齐全。
     */
    @Synchronized
    private fun decide(
        adj: Map<String, Int>,
        fromEvent: Boolean,
        scanned: Boolean = true,
        startHint: Boolean = false,
    ) {
        // 功能已被关闭（开关关掉 / ACTION_STOP）时，挂起的补扫、启动重试协程可能在服务
        // 停摆前醒来；此时直接返回，不能再下发启动指令，否则关掉开关后代理又被排队的
        // 旧重试重新拉起。事件流 / 心跳循环入口都查过 enabled，这里补上 decide 通路。
        if (!enabled()) return
        val watched = watchedPackages()
        // 关闭判定：只靠 oom_score_adj 区分不出「用户真的在用」和「后台服务撑着」：
        // 前台服务同样是 adj 200，Termux / 推送 / 下载类应用能让判定永远为“在用”。
        // 所以「在用」只认 adj < 200 的前台界面，进程还在（cached）只用来算宽限期。
        val closeDelaySec = storage.getString(
            StorageKeys.APP_TRIGGER_CLOSE_DELAY_SEC,
            DEFAULT_CLOSE_DELAY_SEC.toString(),
        ).toIntOrNull() ?: DEFAULT_CLOSE_DELAY_SEC
        val now = SystemClock.elapsedRealtime()
        // adj 100 才是真正的前台界面；前台服务是 200，cached 是 900 上下
        val scannedForegroundPkgs = adj.filter { (pkg, value) ->
            pkg in watched && value >= 0 && value < VISIBLE_ADJ
        }.keys
        val inForeground = scannedForegroundPkgs.isNotEmpty()
        // 进程还在（哪怕已经是 cached）就还有「切回来」的可能，宽限期从离开前台那刻算
        val processExists = adj.keys.any { it in watched }
        // 深度待机用：真在跑（含前台服务）才算忙，cached 进程不阻止熄屏待机
        val inUseAlive = adj.any { (pkg, value) -> pkg in watched && value in 0 until IN_USE_OOM_ADJ }
        lastProcessAlive = inUseAlive
        if (inForeground) {
            lastWatchedResumeAt = now
            sawWatchedForeground = true
        }
        // 手动关闭的封印只在「从后台回到前台」这一刻解除：一直待在前台的同一个应用不算
        // （否则用户手动关掉会被下一拍心跳立刻又拉起来）
        if (inForeground && !foregroundNow) setUserStopped(false)
        foregroundNow = inForeground
        val idleMs = if (lastWatchedResumeAt == 0L) Long.MAX_VALUE else now - lastWatchedResumeAt
        val active = when {
            // 关闭倒计时关掉时，退回「进程全部退出才关」的老语义
            closeDelaySec <= 0 -> inUseAlive
            // 用户刚打开名单应用、adj 还没落到前台档位：只放行这一拍，不写进前台时间
            startHint -> true
            inForeground -> true
            processExists && idleMs < closeDelaySec * 1000L -> true
            else -> false
        }
        val state = ProxyServiceBridge.state.value.state
        updateHolder(active, scannedForegroundPkgs)
        logDecision(
            active = active,
            state = state,
            inForeground = inForeground,
            processAlive = inUseAlive,
            idleMs = idleMs,
            closeDelaySec = closeDelaySec,
            fromScan = scanned,
            permissionOk = runCatching { controller.hasVpnPermission() }.getOrDefault(true),
        )

        // Stopped/Error 只可能来自用户手动断开或内核异常：此时不再自动拉起，
        // 等名单内应用下次启动再触发，避免「手动关了又被打开」
        if ((state == ProxyState.Stopped || state == ProxyState.Error) && startedByTrigger) {
            setOwned(false)
        }

        if (active) {
            stopJob?.cancel()
            stopJob = null
            storage.putString(StorageKeys.APP_TRIGGER_CLOSE_WANTED, "0")
            cancelCloseGuard()
            // 用户手动断开过：名单应用还在跑也先别拉起，等他重新打开某个名单应用
            if (userStopped) return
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
            if (detectedAt == 0L) {
                detectedAt = now
                lastFromEvent = fromEvent
            }
            // 上一拍刚发过、内核还在起：别连发，否则会撞上正在进行的启动协程
            if (now - lastStartAttemptAt < START_COOLDOWN_MS) return
            lastStartAttemptAt = now
            startIssuedAt = now
            // 先把监听服务自己升回前台再下发启动：Android 12 起后台应用不许拉起前台服务，
            // 代理断开后本服务已降级成后台服务，此时 startForegroundService 会被系统拒绝，
            // 表现就是「第一次能连，断开后再进应用就再也不连」
            ensureForeground()
            val result = runCatching { controller.start() }
            val failure = result.exceptionOrNull()
            when {
                failure != null -> {
                    lastStartFailure = failure.javaClass.simpleName
                    Log.w(TAG, "start failed: ${failure.javaClass.simpleName}", failure)
                    startIssuedAt = 0L
                    detectedAt = 0L
                    // 失败时内核并未起来，启动冷却时间戳一并清掉：否则 1 秒后的补试
                    // 会被 START_COOLDOWN_MS 挡在冷却窗口内，重试等于没有发出。
                    lastStartAttemptAt = 0L
                    scheduleStartRetry()
                }

                result.getOrNull() == true -> {
                    startRetryCount = 0
                    lastStartFailure = ""
                    setOwned(true)
                }

                // 返回 false：订阅无效或没有 VPN 授权，controller 已经提示过，重试没有意义
                else -> {
                    lastStartFailure = "rejected"
                    startIssuedAt = 0L
                    detectedAt = 0L
                }
            }
            return
        }

        detectedAt = 0L
        // 名单应用全都退出了，手动关闭的「封印」到此为止：下次启动重新自动连接
        if (userStopped) setUserStopped(false)
        // 关闭只看「名单应用是否还在用」，不看这个会话是谁开的：
        // 磁贴、ShortX、外部 intent 起的会话同样要按倒计时关掉。
        // 但从未见过名单应用前台的会话（用户手动开的）不动，免得刚开就被关。
        if (!sawWatchedForeground || state != ProxyState.Running || stopJob != null) return
        // 记下「这一轮是在关」，并挂一道保险：正常路径走不通时由闹钟兜底
        storage.putString(StorageKeys.APP_TRIGGER_CLOSE_WANTED, "1")
        armCloseGuard()
        stopJob = scope.launch {
            delay(STOP_GRACE_MS)
            if (ProxyServiceBridge.state.value.state == ProxyState.Running) {
                stopRequestedByUs = true
                stopIssuedAt = SystemClock.elapsedRealtime()
                // 主手段交给 root 直接下发 STOP；进程内的 controller.stop() 只作为兜底。
                // 关闭不稳定的一大原因是它依赖本进程的状态机与协程调度：
                // 服务被系统回收、协程被取消、状态恰好卡在 Starting 时，stop 就发不出去。
                hardStopByRoot()
                runCatching { controller.stop() }
                setOwned(false)
            }
            stopJob = null
        }
    }

    /** 用 root 直接把 STOP 指令送进 TunService：不依赖本进程状态机，TunService 活着就一定执行。 */
    private fun hardStopByRoot(): Boolean {
        val su = RootProbe.suPath() ?: return false
        return runCatching {
            val process = ProcessBuilder(su, "-c", HARD_STOP_COMMAND)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                process.destroy()
                false
            } else {
                true
            }
        }.getOrElse {
            Log.w(TAG, "hard stop failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * 挂一道「关闭保险」闹钟。
     *
     * 监听服务在代理连上后会主动退出前台，随时可能被系统回收；进程一旦没了，
     * 关闭就再没有代码去执行——这正是关闭时灵时不灵的根因之一。
     * 到点由 [AppTriggerCloseGuardReceiver] 检查：关闭还没落地、心跳也早就停了，
     * 就直接把 STOP 指令送进去。
     */
    private fun armCloseGuard() {
        runCatching {
            val manager = getSystemService(AlarmManager::class.java) ?: return
            manager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + CLOSE_GUARD_DELAY_MS,
                closeGuardIntent(),
            )
        }.onFailure { Log.w(TAG, "arm close guard failed: ${it.javaClass.simpleName}") }
    }

    private fun cancelCloseGuard() {
        runCatching {
            val manager = getSystemService(AlarmManager::class.java) ?: return
            manager.cancel(closeGuardIntent())
        }
    }

    private fun closeGuardIntent(): PendingIntent = PendingIntent.getBroadcast(
        this,
        AppTriggerCloseGuardReceiver.CLOSE_GUARD_REQUEST,
        Intent(this, AppTriggerCloseGuardReceiver::class.java)
            .setAction(AppTriggerCloseGuardReceiver.ACTION_CLOSE_GUARD),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * 记一拍判定摘要。状态没变就按 [DIAG_LOG_INTERVAL_MS] 降频，
     * 状态一变立刻记：自动起停出问题时，这份轨迹能直接说明是哪一段判定走偏。
     */
    private fun logDecision(
        active: Boolean,
        state: ProxyState,
        inForeground: Boolean,
        processAlive: Boolean,
        idleMs: Long,
        closeDelaySec: Int,
        fromScan: Boolean,
        permissionOk: Boolean,
    ) {
        val now = SystemClock.elapsedRealtime()
        val changed = active != lastLoggedActive || state != lastLoggedState
        if (!changed && now - lastDiagLogAt < DIAG_LOG_INTERVAL_MS) return
        lastDiagLogAt = now
        lastLoggedActive = active
        lastLoggedState = state
        val idleText = if (idleMs == Long.MAX_VALUE) "inf" else "${idleMs / 1000}s"
        val line = buildString {
            append(logTimeFormat.format(Date()))
            append(" fg=").append(inForeground)
            append(" alive=").append(processAlive)
            append(" idle=").append(idleText)
            append(" close=").append(closeDelaySec).append('s')
            append(" src=").append(if (fromScan) "scan" else "event")
            append(" state=").append(state.name.lowercase())
            append(" owned=").append(startedByTrigger)
            append(" perm=").append(permissionOk)
            append(" fgs=").append(isForeground)
            if (lastStartFailure.isNotEmpty()) append(" fail=").append(lastStartFailure)
            append(" userStop=").append(userStopped)
            append(" -> ").append(if (active) "on" else "off")
        }
        appendDiag(line)
    }

    private fun appendDiag(line: String) {
        val previous = runCatching {
            storage.getString(StorageKeys.APP_TRIGGER_DIAG_LOG, "")
        }.getOrNull().orEmpty()
        val lines = ArrayList<String>(DIAG_LOG_LINES)
        previous.lineSequence()
            .filter { it.isNotBlank() }
            .toList()
            .takeLast(DIAG_LOG_LINES - 1)
            .forEach { lines.add(it) }
        lines.add(line)
        runCatching {
            storage.putString(StorageKeys.APP_TRIGGER_DIAG_LOG, lines.joinToString("\n"))
        }
    }

    /** 归属标记同时写内存和存储：重建后还能认出这是自己拉起来的会话。 */
    private fun setOwned(owned: Boolean) {
        startedByTrigger = owned
        storage.putString(StorageKeys.APP_TRIGGER_OWNED, if (owned) "true" else "false")
    }

    /** 手动关闭标记：用户自己断开的会话，不能让下一拍又拉起来。 */
    private fun setUserStopped(stopped: Boolean) {
        if (userStopped == stopped) return
        userStopped = stopped
        storage.putString(StorageKeys.APP_TRIGGER_USER_STOP, if (stopped) "true" else "false")
    }

    /** 一次性迁移：老版本只有受代理名单，升级后拿它当初始触发名单，之后互不影响。 */
    private fun migrateTriggerPackages() {
        if (storage.getString(StorageKeys.APP_TRIGGER_MIGRATED, "false") == "true") return
        storage.putString(StorageKeys.APP_TRIGGER_MIGRATED, "true")
        val current = storage.getStringSet(StorageKeys.APP_TRIGGER_PACKAGES, emptySet())
        if (current.isNotEmpty()) return
        val proxy = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
        if (proxy.isNotEmpty()) storage.putStringSet(StorageKeys.APP_TRIGGER_PACKAGES, proxy)
    }

    /**
     * 触发名单。和「分应用代理」的受代理名单是两份独立配置：
     * 这里只管「谁来开代理」，不再受分应用代理模式影响。
     */
    @Synchronized
    private fun watchedPackages(): Set<String> {
        val packages = storage.getStringSet(StorageKeys.APP_TRIGGER_PACKAGES, emptySet())
        if (packages != cachedPackages) cachedPackages = packages
        return cachedPackages
    }

    /**
     * 扫描体：整轮不产生子进程，全靠 shell 内建命令。先按 oom_score_adj 粗筛
     * （glob 展开不开进程），只把少数在用进程的 cmdline 打印出来。
     * 匹配放在 Kotlin 侧做：cmdline 里是 NUL 分隔的原始字节，交给 shell 的 case
     * 比对容易被 NUL 或不可见字符搞坏，输出文本再解析最稳。
     */
    private fun scanBody(): String =
        "for f in /proc/[0-9]*/oom_score_adj; do " +
            "read -r a < \"\$f\" 2>/dev/null || continue; " +
            "[ -n \"\$a\" ] || continue; " +
            "[ \"\$a\" -lt $IN_USE_OOM_ADJ ] 2>/dev/null || continue; " +
            "p=\${f#/proc/}; p=\${p%%/*}; " +
            "read -r c < /proc/\$p/cmdline 2>/dev/null; " +
            "[ -n \"\$c\" ] && echo \"\$p|\$a|\$c\"; " +
            "done"

    /** 心跳脚本：先扫一轮再睡，保证启动后立刻有一次基线。 */
    private fun heartbeatScript(intervalSec: Int): String =
        "while :; do ${scanBody()}; echo $TICK_MARKER; sleep $intervalSec; done"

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

        /** root 直接下发关闭指令，绕开本进程状态机 */
        private const val HARD_STOP_COMMAND =
            "am start-foreground-service -a top.yukonga.mishka.STOP -n top.yukonga.mishka/.service.MishkaTunService"

        /** 关闭保险的触发延迟：留出足够的正常关闭时间，只在「关不掉」时才动手 */
        private const val CLOSE_GUARD_DELAY_MS = 15_000L

        /**
         * 事件流命令。标签用 tag:* 显式给全等级，并加引号避免被 shell 当通配符展开；
         * exec 让 logcat 直接接管这个 shell，省一层进程。
         */
        private const val EVENT_COMMAND =
            "exec logcat -b events -s 'am_proc_start:*' 'am_proc_died:*' 'am_resume_activity:*'"

        /** 兜底轮询间隔。事件流正常时它只是保命用，扫一轮约几十毫秒。 */
        private const val HEARTBEAT_SECONDS = 3

        /** 熄屏后的心跳间隔：降频但仍推动关闭倒计时，别把「自动关闭」冻死 */
        private const val IDLE_HEARTBEAT_SECONDS = 15
        private const val HEARTBEAT_MS = HEARTBEAT_SECONDS * 1000L

        /** shell 意外退出后重开的间隔，避免 su 反复失败时空转 */
        private const val RESTART_DELAY_MS = 1_000L

        /** 发出一次启动后，这段时间内不再重复下发，等状态落到 Starting */
        private const val START_COOLDOWN_MS = 3_000L

        /** 启动被系统一瞬间拒绝时的补试间隔与次数 */
        private const val START_RETRY_DELAY_MS = 1_000L
        private const val START_RETRY_MAX = 3

        /** 进程死亡事件的去抖：多进程应用往往连着挂几个，合并成一次确认 */
        private const val CONFIRM_DEBOUNCE_MS = 100L

        /** 一次性扫描的硬超时，避免 su 卡死后确认流程一直挂着 */
        private const val SCAN_TIMEOUT_MS = 3_000L

        /** 等 root 授权的重试间隔；首次授权会弹 Magisk/KernelSU 对话框，用户点掉即可继续 */
        private const val PROBE_RETRY_MS = 15_000L

        /** 名单应用确实不在了之后，再等这么久才关代理：只要盖住「应用之间互相跳转」的空档即可 */
        private const val STOP_GRACE_MS = 800L

        /** 扫描脚本中判定「仍在用」的 adj 上限：700 是 PREVIOUS_APP_ADJ，900 起是 cached */
        private const val IN_USE_OOM_ADJ = 700

        /** 诊断行写盘节流：内容没变时最长这么久写一次，避免每 5 秒敲一次存储 */
        private const val DIAG_INTERVAL_MS = 15_000L

        /** 决策轨迹保留条数与稳态写入间隔（状态变化不受此限） */
        private const val DIAG_LOG_LINES = 80
        private const val DIAG_LOG_INTERVAL_MS = 5_000L

        /** adj 低于此值算「真的在前台」：200 是 PERCEPTIBLE（可见但不可操作 / 前台服务） */
        private const val VISIBLE_ADJ = 200

        /** 默认：离开名单应用 30 秒后关闭。进程存活区分不出后台服务，只能靠这条倒计时 */
        private const val DEFAULT_CLOSE_DELAY_SEC = 30
        private const val TICK_MARKER = "T"

        /** am_proc_start: [User,PID,UID,Process Name,Type,Component] */
        private val START_EVENT = Regex("""am_proc_start: \[(\d+),(\d+),(\d+),([^,\]]+),([^,\]]+),""")

        /** am_proc_died: [User,PID,Process Name,OomAdj] */
        private val DIED_EVENT = Regex("""am_proc_died: \[(\d+),(\d+),([^,\]]+)""")

        /** am_resume_activity: [User,ActivityRecordId,Token,TaskId,Component] */
        private val RESUME_EVENT = Regex("""am_resume_activity: \[(\d+),(\d+),(\d+),(\d+),([^,\]]+)""")

        /** 兜底：行内任意「包名/Activity」形状的片段，用于字段结构被改过的 resume 事件 */
        private val COMPONENT_TOKEN = Regex("""([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)/[A-Za-z0-9_.$]+""")
    }
}