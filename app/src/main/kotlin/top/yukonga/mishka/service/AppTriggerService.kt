package top.yukonga.mishka.service

import android.accessibilityservice.AccessibilityService
import android.net.TrafficStats
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.viewmodel.AppProxyMode

/**
 * 按应用触发的代理：分应用名单（仅选中模式）里的应用切到前台时拉起代理，
 * 名单内应用都不再活动时停掉。
 *
 * 「应用是否还在运行」在非 root 的 Android 上观测不到（5.1 起 getRunningAppProcesses 只回自己，
 * 9 起 /proc 对他人不可读），这里用「名单内全部 UID 在采样窗口内零流量」近似：后台下载、
 * 后台播放都还有流量所以不会被误关，纯本地后台行为的应用会被当成已退出。
 *
 * 只做触发起停的判定，不碰会话所有权：开始/停止仍走 [ProxyServiceController]，
 * 且**只停自己拉起来的会话**——用户手动开的代理不能被这里悄悄停掉。
 */
class AppTriggerService : AccessibilityService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var storage: PlatformStorage
    private lateinit var controller: ProxyServiceController

    private var startedByTrigger = false
    private var idleJob: Job? = null
    private var foregroundPackage: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        storage = PlatformStorage(this)
        controller = ProxyServiceController(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return
        val watched = watchedPackages()
        if (watched.isEmpty()) return
        foregroundPackage = pkg
        if (pkg in watched) onWatchedForeground() else scheduleIdleStop(watched)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        idleJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun watchedPackages(): Set<String> {
        // root 通路在跑的时候，无障碍这条路径整体让位：两边都在起停代理会互相打架
        if (storage.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") == "true") return emptySet()
        if (storage.getString(StorageKeys.APP_PROXY_MODE, AppProxyMode.AllowAll.name) != AppProxyMode.AllowSelected.name) {
            return emptySet()
        }
        return storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
    }

    private fun onWatchedForeground() {
        idleJob?.cancel()
        idleJob = null
        val state = ProxyServiceBridge.state.value.state
        if (state == ProxyState.Running || state == ProxyState.Starting) return
        // 缺 VPN 授权时不能在这里弹窗（无障碍服务没有 Activity），交给用户手动启动一次
        if (!controller.hasVpnPermission()) return
        if (controller.start()) startedByTrigger = true
    }

    private fun scheduleIdleStop(watched: Set<String>) {
        if (!startedByTrigger) return
        if (ProxyServiceBridge.state.value.state != ProxyState.Running) return
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_GRACE_MS)
            if (isForeground(watched)) return@launch
            // root 可用时直接看进程：名单内一个活进程都没有就是真退出，不必再等采样窗口。
            // 有一条活进程（哪怕只是 cached）就继续走流量判定，避免把后台下载当成退出
            if (rootSaysAllGone(watched)) {
                stopByTrigger()
                return@launch
            }
            val first = trafficBytes(watched)
            delay(IDLE_SAMPLE_MS)
            if (isForeground(watched)) return@launch
            val second = trafficBytes(watched)
            // 采样不可用（ROM 不提供 /proc/net 统计）时宁可不关
            if (first < 0 || second < 0) return@launch
            if (second - first > IDLE_MAX_BYTES) return@launch
            stopByTrigger()
        }
    }

    private fun stopByTrigger() {
        if (ProxyServiceBridge.state.value.state != ProxyState.Running) return
        controller.stop()
        startedByTrigger = false
    }

    /** true = root 明确报告名单内已无活进程；false = 无 root 或仍有活进程。 */
    private suspend fun rootSaysAllGone(watched: Set<String>): Boolean {
        val uids = watched.mapNotNull { pkg ->
            runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull()?.let { pkg to it }
        }.toMap()
        if (uids.isEmpty()) return false
        val alive = RootProbe.activePackages(uids) ?: return false
        return alive.isEmpty()
    }

    private fun isForeground(watched: Set<String>): Boolean {
        val current = foregroundPackage ?: return false
        return current in watched
    }

    private fun trafficBytes(packages: Set<String>): Long {
        var total = 0L
        for (pkg in packages) {
            val uid = runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull() ?: continue
            val rx = TrafficStats.getUidRxBytes(uid)
            val tx = TrafficStats.getUidTxBytes(uid)
            if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) return -1L
            total += rx + tx
        }
        return total
    }

    private companion object {
        /** 离开名单应用后先等一会儿：应用之间互相跳转不该触发关闭 */
        const val IDLE_GRACE_MS = 20_000L

        /** 两次流量采样的间隔，决定「停手到关代理」的最短时间 */
        const val IDLE_SAMPLE_MS = 60_000L

        /** 窗口内增量低于此值即视为没有在跑；阈值只用来排除心跳级噪声 */
        const val IDLE_MAX_BYTES = 8L * 1024
    }
}