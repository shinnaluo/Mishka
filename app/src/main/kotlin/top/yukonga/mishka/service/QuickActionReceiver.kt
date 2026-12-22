package top.yukonga.mishka.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import top.yukonga.mishka.R
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.domain.repository.SubscriptionRepository
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.showToast

/**
 * 通知栏快捷动作的落地端：「换订阅」与「最优节点」。
 *
 * 为什么挂在通知而不是磁贴/悬浮窗：通知一直在，不受快捷设置面板数量限制，
 * 也不需要在别的应用上面盖东西；点一下就走，不打开 App 界面。
 *
 * BroadcastReceiver 的生命周期只有十几秒，所以用 [goAsync] 拿一段续命时间并在 finally
 * 里 finish；测速节点数也压到 [MAX_TEST_NODES]，保证在系统收回之前出结果。
 */
class QuickActionReceiver : BroadcastReceiver(), KoinComponent {

    private val repository: SubscriptionRepository by inject()
    private val connectionManager: MihomoConnectionManager by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                when (action) {
                    ACTION_NEXT_SUBSCRIPTION -> switchToNextSubscription(context)
                    ACTION_FASTEST_NODE -> pickFastestNode(context)
                }
            } catch (e: Exception) {
                Log.e(TAG, "quick action $action failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun switchToNextSubscription(context: Context) {
        val list = repository.subscriptions.value
        val activeId = repository.getActiveId()
        val target = SubscriptionFailover.nextInOrder(list, activeId)
        if (target == null) {
            showToast(context.getString(R.string.quick_action_no_other_subscription), true)
            return
        }
        SubscriptionFailover.apply(repository, ProxyServiceController(context), target)
        showToast(context.getString(R.string.quick_action_switched, target.name.ifBlank { "Mishka" }))
    }

    private suspend fun pickFastestNode(context: Context) {
        val repo = connectionManager.repository.value
        if (repo == null) {
            showToast(context.getString(R.string.quick_action_proxy_not_running), true)
            return
        }
        val proxies = repo.getProxies().getOrNull()?.proxies ?: return
        val groups = proxies.values.filter { it.type in GROUP_TYPES && it.all.isNotEmpty() }
        val mainGroup = groups.firstOrNull { it.name.contains("🚀") } ?: groups.firstOrNull() ?: return

        // 内核自带的自动选择组（url-test/fallback）已经带健康检查，把它选进主组最省事也最稳
        val auto = groups.firstOrNull {
            (it.type == "URLTest" || it.type == "Fallback") && it.name != mainGroup.name
        }
        if (auto != null && mainGroup.all.contains(auto.name)) {
            repo.healthCheckGroup(auto.name)
            repo.selectProxy(mainGroup.name, auto.name)
            showToast(context.getString(R.string.quick_action_fastest_group, auto.name))
            return
        }

        val candidates = mainGroup.all
            .mapNotNull { proxies[it] }
            .filter { it.type !in GROUP_TYPES }
            .take(MAX_TEST_NODES)
        if (candidates.isEmpty()) return

        val semaphore = Semaphore(TEST_CONCURRENCY)
        val results = coroutineScope {
            candidates.map { node ->
                async {
                    val delay = semaphore.withPermit {
                        repo.getProxyDelay(node.name, TEST_URL, TEST_TIMEOUT).getOrNull()?.delay ?: -1
                    }
                    node.name to delay
                }
            }.awaitAll()
        }
        val best = results.filter { it.second > 0 }.minByOrNull { it.second } ?: run {
            showToast(context.getString(R.string.quick_action_no_node_alive), true)
            return
        }
        repo.selectProxy(mainGroup.name, best.first)
        showToast(context.getString(R.string.quick_action_fastest_node, best.first, best.second))
    }

    companion object {
        private const val TAG = "QuickAction"

        const val ACTION_NEXT_SUBSCRIPTION = "top.yukonga.mishka.action.NEXT_SUBSCRIPTION"
        const val ACTION_FASTEST_NODE = "top.yukonga.mishka.action.FASTEST_NODE"

        /** 代理组类型：出现在 `all` 里的组名不是真实节点，测速要排除。 */
        private val GROUP_TYPES = setOf(
            "Selector", "URLTest", "Fallback", "LoadBalance", "Relay", "Compatible",
        )
        private const val TEST_URL = "https://www.gstatic.com/generate_204"
        private const val TEST_TIMEOUT = 2000
        private const val TEST_CONCURRENCY = 16
        private const val MAX_TEST_NODES = 60
    }
}