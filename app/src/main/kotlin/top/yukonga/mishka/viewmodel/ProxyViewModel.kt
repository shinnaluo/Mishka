package top.yukonga.mishka.viewmodel

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import top.yukonga.mishka.data.database.SelectionDao
import top.yukonga.mishka.data.database.SelectionEntity
import top.yukonga.mishka.data.speedtest.DelayCacheStore
import top.yukonga.mishka.data.speedtest.DelaySnapshot
import top.yukonga.mishka.data.speedtest.ProxyEndpointIndex
import top.yukonga.mishka.data.speedtest.TcpDelayProbe
import top.yukonga.mishka.data.streaming.PlatformResult
import top.yukonga.mishka.data.streaming.StreamingUnlockDetector
import top.yukonga.mishka.domain.model.DelayResult
import top.yukonga.mishka.domain.model.ProxyNode
import top.yukonga.mishka.domain.repository.MihomoRepository
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProfileFileManager
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.util.describe

@Immutable
data class ProxyGroupUi(
    val name: String = "",
    val type: String = "",
    val now: String = "",
    val all: ImmutableList<String> = persistentListOf(),
    val delays: ImmutableMap<String, Int> = persistentMapOf(),
    val nodeTypes: ImmutableMap<String, String> = persistentMapOf(),
    val icon: String = "",
    val fixed: String = "",
    val testUrl: String = "",
    val expectedStatus: String = "",
) {
    /** 对应 mihomo 的 `outboundgroup.SelectAble`；LoadBalance / Relay 不实现，PUT 返回 400 */
    val isSelectable: Boolean
        get() = isSelector ||
                type.equals("URLTest", ignoreCase = true) ||
                type.equals("Fallback", ignoreCase = true)

    /** 选中写 now；其余可选组写 fixed（now 仍是自动择优结果） */
    val isSelector: Boolean get() = type.equals("Selector", ignoreCase = true)

    val isFixed: Boolean get() = fixed.isNotEmpty()
}

@Immutable
data class ProxyUiState(
    val groups: ImmutableList<ProxyGroupUi> = persistentListOf(),
    val testingGroups: ImmutableSet<String> = persistentSetOf(),
    val testingNodes: ImmutableSet<String> = persistentSetOf(),
    // TCP 握手延迟，键是节点名；与 /proxies 的 HTTP 延迟分开存，不互相覆盖
    val tcpDelays: ImmutableMap<String, Int> = persistentMapOf(),
    val testingTcpGroups: ImmutableSet<String> = persistentSetOf(),
    val testingTcpNodes: ImmutableSet<String> = persistentSetOf(),
    // 丢包率百分比（0~100），键是节点名；只有「测丢包」跑过的节点才有值
    val lossRates: ImmutableMap<String, Int> = persistentMapOf(),
    // 流媒体解锁探测结果；未跑过或开关关闭时为空
    val streamingResults: ImmutableList<PlatformResult> = persistentListOf(),
    val streamingBusy: Boolean = false,
    val error: String = "",
    // mihomo 出站模式，小写；取不到配置时为空串
    val mode: String = "",
)

class ProxyViewModel(
    private val selectionDao: SelectionDao? = null,
    private val getActiveUuid: () -> String? = { null },
    private val storage: PlatformStorage? = null,
    private val fileManager: ProfileFileManager? = null,
    // 物理网络切换信号；换网后旧延迟没有参考价值，直接失效
    private val networkChanges: () -> Flow<Unit> = { emptyFlow() },
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProxyUiState())
    val uiState: StateFlow<ProxyUiState> = _uiState.asStateFlow()

    // 节点排序状态：sortKeyIndex * 2 + (if reverse 1 else 0)
    // 0/1=默认 升/降，2/3=名称 升/降，4/5=延迟 升/降
    private val _sortOption = MutableStateFlow(loadInitialSortOption())
    val sortOption: StateFlow<Int> = _sortOption.asStateFlow()

    // 节点每行 1 个铺满宽度，关闭时每行 2 个
    private val _singleColumn = MutableStateFlow(loadInitialSingleColumn())
    val singleColumn: StateFlow<Boolean> = _singleColumn.asStateFlow()

    private val _showGroupIcons = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_GROUP_SHOW_ICONS, "true") != "false"
    )
    val showGroupIcons: StateFlow<Boolean> = _showGroupIcons.asStateFlow()

    // 隐藏已测速但失败的节点；未测速（无延迟记录）的节点仍保留
    private val _hideUnreachable = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_HIDE_UNREACHABLE, "false") == "true"
    )
    val hideUnreachable: StateFlow<Boolean> = _hideUnreachable.asStateFlow()

    private var repository: MihomoRepository? = null

    // mihomo 重启切 client 时取消旧的 loadProxies 协程，防止其 HTTP 响应已读完但 UI 写回
    // 晚于新 client 的写入，把刚切走的旧订阅代理组覆盖回来
    private var loadJob: Job? = null
    private var proxyRefreshId = 0L

    private var delayScope: CoroutineScope? = null
    private val groupTestJobs = mutableMapOf<String, Job>()
    private val tcpTestJobs = mutableMapOf<String, Job>()

    // 单节点并发闸门：连点一堆节点时别把内核和本机 socket 一起打满
    private val nodeDelayGate = Semaphore(NODE_TEST_CONCURRENCY)

    // 节点地址索引缓存，订阅目录没变就不重复解析 YAML
    private var endpointCacheKey: String = ""
    private var endpointCache: Map<String, ProxyEndpointIndex.Endpoint> = emptyMap()

    private data class ProviderProbe(val name: String, val testUrl: String, val expectedStatus: String)
    private var providerProbes: Map<String, ProviderProbe> = emptyMap()

    // 上一次测速结果：重启后先兜住空白的延迟列，换网络或换订阅立即作废
    private var cachedDelays: Map<String, Int> = emptyMap()
    private var cachedTcpDelays: Map<String, Int> = emptyMap()
    private var cachedLossRates: Map<String, Int> = emptyMap()
    // 上面三张内存兜底表归属的订阅 uuid；切换订阅后必须随之清空，不能跨订阅沿用
    private var cachedUuid: String? = null

    init {
        val uuid = getActiveUuid()
        val snapshot = DelayCacheStore.read(storage)
        if (uuid != null && snapshot.uuid == uuid) {
            cachedUuid = uuid
            cachedDelays = snapshot.delays
            cachedTcpDelays = snapshot.tcpDelays
            cachedLossRates = snapshot.lossRates
            _uiState.value = _uiState.value.copy(
                tcpDelays = snapshot.tcpDelays.toPersistentMap(),
                lossRates = snapshot.lossRates.toPersistentMap(),
            )
        }
        viewModelScope.launch {
            networkChanges().collect { onNetworkChanged() }
        }
    }

    /** 换网后上一轮的数值不再可信：缓存的、页面上的都清掉，下一次测的才是真的。 */
    private fun onNetworkChanged() {
        cachedUuid = null
        cachedDelays = emptyMap()
        cachedTcpDelays = emptyMap()
        cachedLossRates = emptyMap()
        DelayCacheStore.clear(storage)
        _uiState.value = _uiState.value.copy(
            groups = _uiState.value.groups.map { it.copy(delays = persistentMapOf()) }.toPersistentList(),
            tcpDelays = persistentMapOf(),
            lossRates = persistentMapOf(),
        )
    }

    fun updateSortOption(option: Int) {
        _sortOption.value = option
        storage?.putString(StorageKeys.PROXY_NODE_SORT_OPTION, option.toString())
    }

    private fun loadInitialSortOption(): Int =
        storage?.getString(StorageKeys.PROXY_NODE_SORT_OPTION, "0")?.toIntOrNull() ?: 0

    fun updateSingleColumn(enabled: Boolean) {
        _singleColumn.value = enabled
        storage?.putString(StorageKeys.PROXY_NODE_SINGLE_COLUMN, if (enabled) "true" else "false")
    }

    private fun loadInitialSingleColumn(): Boolean =
        storage?.getString(StorageKeys.PROXY_NODE_SINGLE_COLUMN, "false") == "true"

    fun updateShowGroupIcons(enabled: Boolean) {
        _showGroupIcons.value = enabled
        storage?.putString(StorageKeys.PROXY_GROUP_SHOW_ICONS, enabled.toString())
    }

    fun updateHideUnreachable(enabled: Boolean) {
        _hideUnreachable.value = enabled
        storage?.putString(StorageKeys.PROXY_HIDE_UNREACHABLE, if (enabled) "true" else "false")
    }

    fun setRepository(repo: MihomoRepository?) {
        if (repository === repo) return
        loadJob?.cancel()
        proxyRefreshId++
        repository = repo
        groupTestJobs.clear()
        tcpTestJobs.clear()
        delayScope?.cancel()
        delayScope = repo?.let {
            CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
        }
        providerProbes = emptyMap()
        if (repo != null) {
            // 旧连接上的测速已无意义，标记留着就是永久转圈的 spinner
            _uiState.value = _uiState.value.copy(
                testingGroups = persistentSetOf(),
                testingNodes = persistentSetOf(),
                testingTcpGroups = persistentSetOf(),
                testingTcpNodes = persistentSetOf(),
            )
            loadProxies()
        } else {
            _uiState.value = ProxyUiState()
        }
    }

    fun loadProxies() {
        val repo = repository ?: return
        _uiState.value = _uiState.value.copy(error = "")

        loadJob?.cancel()
        val requestId = ++proxyRefreshId
        loadJob = viewModelScope.launch {
            fetchAndApplyProxies(repo, reportError = true, requestId = requestId)
        }
    }

    /** 仅在存在自动选择组（URLTest / Fallback）且无活跃请求时静默同步最新出口与延迟。 */
    fun refreshAutoGroups() {
        val repo = repository ?: return
        if (_uiState.value.testingGroups.isNotEmpty()) return
        if (_uiState.value.groups.none { !it.isSelector && it.isSelectable }) return
        refreshProxiesIfIdle(repo)
    }

    private fun refreshProxiesIfIdle(repo: MihomoRepository) {
        if (loadJob?.isActive == true) return
        val requestId = ++proxyRefreshId
        loadJob = viewModelScope.launch {
            fetchAndApplyProxies(repo, reportError = false, requestId = requestId)
        }
    }

    private suspend fun fetchAndApplyProxies(
        repo: MihomoRepository,
        reportError: Boolean,
        requestId: Long,
    ) = coroutineScope {
        // 四个请求彼此无依赖，串行会把切 Tab 的刷新延迟叠成四个 RTT
        val groupsDeferred = async { repo.getGroups() }
        val proxiesDeferred = async { repo.getProxies() }
        val providersDeferred = async { repo.getProviders() }
        val configDeferred = async { repo.getConfig() }
        val groupsResult = groupsDeferred.await()
        val proxiesResult = proxiesDeferred.await()
        val providersResult = providersDeferred.await()
        val mode = configDeferred.await().getOrNull()?.mode?.lowercase().orEmpty()
        ensureActive()
        if (repository !== repo || requestId != proxyRefreshId) return@coroutineScope

        // 切订阅后旧的延迟兜底表不能套到新订阅的同名节点上；持久化缓存已按 uuid 隔离，
        // 这里对齐内存表，归属订阅一变就清空。
        val activeUuid = getActiveUuid()
        if (activeUuid != cachedUuid) {
            cachedUuid = activeUuid
            cachedDelays = emptyMap()
            cachedTcpDelays = emptyMap()
            cachedLossRates = emptyMap()
        }

        groupsResult.onSuccess { groupsResponse ->
            // /proxies 只含 runtime 节点（proxies: 段 + 代理组），proxy-provider 节点
            // 的类型与延迟 history 要从 /providers/proxies 合并（runtime 优先补缺）
            val runtimeProxies = proxiesResult.getOrNull()?.proxies ?: emptyMap()
            val allProxies = runtimeProxies.toMutableMap()
            val providerOf = mutableMapOf<String, ProviderProbe>()
            providersResult.getOrNull()?.providers?.forEach { (providerName, provider) ->
                val probe = ProviderProbe(providerName, provider.testUrl, provider.expectedStatus)
                provider.proxies.forEach { node ->
                    if (allProxies.putIfAbsent(node.name, node) == null) {
                        providerOf[node.name] = probe
                    }
                }
            }
            if (repository !== repo || requestId != proxyRefreshId) return@onSuccess
            providerProbes = providerOf

            val globalGroup = groupsResponse.proxies.firstOrNull { it.name == GLOBAL_GROUP }
            val orderMap = globalGroup?.all?.withIndex()?.associate { it.value to it.index } ?: emptyMap()

            // 过滤 hidden 策略组；GLOBAL 同样遵循 hidden，但在全局模式下作为唯一生效出口强制保留
            val orderedGroups = groupsResponse.proxies
                .filter { it.name != GLOBAL_GROUP && !it.hidden }
                .sortedBy { orderMap[it.name] ?: Int.MAX_VALUE }
            val arrangedGroups = when {
                globalGroup == null || (globalGroup.hidden && mode != MODE_GLOBAL) -> orderedGroups
                mode == MODE_GLOBAL -> listOf(globalGroup) + orderedGroups
                else -> orderedGroups + globalGroup
            }

            val groups = arrangedGroups
                .map { node ->
                    val delays = mutableMapOf<String, Int>()
                    val nodeTypes = mutableMapOf<String, String>()
                    node.all.forEach { proxyName ->
                        val proxy = allProxies[proxyName]
                        // 内核历史里没有时用上次本地测速值兜底，重启后不至于整列空白
                        val resolved = resolveDelay(proxyName, node.testUrl, allProxies)
                            ?: cachedDelays[proxyName]
                        if (resolved != null) delays[proxyName] = resolved
                        if (proxy != null && proxy.type.isNotEmpty()) {
                            nodeTypes[proxyName] = proxy.type
                        }
                    }
                    ProxyGroupUi(
                        name = node.name,
                        type = node.type,
                        now = node.now,
                        all = node.all.toPersistentList(),
                        delays = delays.toPersistentMap(),
                        nodeTypes = nodeTypes.toPersistentMap(),
                        icon = node.icon,
                        fixed = node.fixed,
                        testUrl = node.testUrl,
                        expectedStatus = node.expectedStatus,
                    )
                }
                .toPersistentList()
            if (repository === repo && requestId == proxyRefreshId) {
                _uiState.value = _uiState.value.copy(groups = groups, mode = mode)
                persistDelays(groups)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            if (reportError && repository === repo && requestId == proxyRefreshId) {
                // 只存原因，前缀文案由渲染方本地化；describe 兜住 Ktor 无参异常的 null message
                Log.w(TAG, "loadProxies failed", it)
                _uiState.value = _uiState.value.copy(error = it.describe())
            }
        }
    }

    fun selectProxy(group: String, proxy: String) {
        val repo = repository ?: return
        val target = groupOf(group) ?: return
        // 不可选组 PUT 必定 400，提前挡下省一个 RTT
        if (!target.isSelectable) return
        viewModelScope.launch {
            repo.selectProxy(group, proxy).onSuccess {
                if (repository !== repo) return@onSuccess
                _uiState.value = _uiState.value.copy(
                    groups = _uiState.value.groups
                        .map {
                            when {
                                it.name != group -> it
                                // 非 Selector 组的选中即固定，两个字段同步写
                                it.isSelector -> it.copy(now = proxy)
                                else -> it.copy(now = proxy, fixed = proxy)
                            }
                        }
                        .toPersistentList()
                )
                saveSelection(group, proxy)
            }
        }
    }

    /** 解除固定时清除保存的选择，否则下次启动会重新固定。 */
    fun unfixProxy(group: String) {
        val repo = repository ?: return
        viewModelScope.launch {
            repo.unfixProxy(group).onSuccess {
                // 校验先于 DB 写：clearSelection 按当前 uuid 定位，repo 切走后会误删新订阅
                if (repository !== repo) return@launch
                clearSelection(group)
                // now 由 mihomo 重新择优，本地推算不出
                loadProxies()
            }
        }
    }

    /** 流媒体解锁探测：开关关闭时不发起任何请求；结果覆盖上一轮。 */
    fun detectStreaming() {
        val enabled = storage?.getString(StorageKeys.STREAMING_DETECT_ENABLED, "false") == "true"
        if (!enabled || _uiState.value.streamingBusy) return
        _uiState.value = _uiState.value.copy(
            streamingBusy = true,
            streamingResults = persistentListOf(),
        )
        viewModelScope.launch {
            try {
                val results = StreamingUnlockDetector.detectAll().toPersistentList()
                _uiState.value = _uiState.value.copy(streamingResults = results)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Streaming detect failed", e)
            } finally {
                _uiState.value = _uiState.value.copy(streamingBusy = false)
            }
        }
    }

    /** 组测速。没设自定义地址走内核 healthcheck，设了就逐节点并发测（healthcheck 不认覆盖地址）。 */
    fun testGroupDelay(group: String) {
        val repo = repository ?: return
        val scope = delayScope ?: return
        val target = groupOf(group) ?: return
        if (group in _uiState.value.testingGroups || target.all.isEmpty()) return
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups + group).toPersistentSet(),
        )

        val customUrl = speedTestUrl()
        val timeout = speedTestTimeoutMs()
        var job: Job? = null
        job = scope.launch {
            try {
                if (customUrl.isNotEmpty()) {
                    testGroupByNodes(repo, target, customUrl, timeout)
                } else {
                    testGroupByHealthcheck(repo, group)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Group delay test failed", e)
            } finally {
                if (groupTestJobs[group] === job) {
                    groupTestJobs.remove(group)
                    if (repository === repo) {
                        _uiState.value = _uiState.value.copy(
                            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
                            testingNodes = _uiState.value.testingNodes
                                .filterNot { it in target.all }
                                .toPersistentSet(),
                        )
                    }
                }
            }
        }
        groupTestJobs[group] = job
    }

    /** 一次请求测完整组，轮询只负责刷新组头出口延迟；降频到 2.5 秒，避免整页重排闪动。 */
    private suspend fun CoroutineScope.testGroupByHealthcheck(repo: MihomoRepository, group: String) {
        val pollJob = launch {
            while (isActive) {
                delay(GROUP_TEST_POLL_INTERVAL_MS)
                if (repository !== repo) break
                refreshProxiesIfIdle(repo)
            }
        }
        try {
            repo.healthCheckGroup(group).getOrThrow()
        } finally {
            pollJob.cancel()
        }
        if (repository === repo) loadProxies()
    }

    /** 逐节点测：并发上限 8，结果一次性合并，避免每个节点触发一次全量重组。 */
    private suspend fun testGroupByNodes(
        repo: MihomoRepository,
        group: ProxyGroupUi,
        testUrl: String,
        timeout: Int,
    ) {
        _uiState.value = _uiState.value.copy(
            testingNodes = (_uiState.value.testingNodes + group.all).toPersistentSet(),
        )
        val gate = Semaphore(GROUP_TEST_CONCURRENCY)
        val results = coroutineScope {
            group.all.map { name ->
                async {
                    val provider = providerProbes[name]
                    val delay = gate.withPermit {
                        val result = if (provider != null) {
                            repo.getProviderProxyDelay(
                                provider = provider.name,
                                name = name,
                                testUrl = testUrl,
                                timeout = timeout,
                                expectedStatus = provider.expectedStatus,
                            )
                        } else {
                            repo.getProxyDelay(
                                name = name,
                                testUrl = testUrl,
                                timeout = timeout,
                                expectedStatus = group.expectedStatus,
                            )
                        }
                        result.getOrNull()?.delay?.takeUnless { it == 0 } ?: DelayResult.FAILED
                    }
                    name to delay
                }
            }.map { it.await() }.toMap()
        }
        if (repository !== repo) return
        val updatedGroups = _uiState.value.groups.map { current ->
            val touched = results.filterKeys { it in current.all }
            if (touched.isEmpty()) {
                current
            } else {
                current.copy(delays = (current.delays + touched).toPersistentMap())
            }
        }.toPersistentList()
        _uiState.value = _uiState.value.copy(
            groups = updatedGroups,
            testingNodes = _uiState.value.testingNodes.filterNot { it in group.all }.toPersistentSet(),
        )
    }

    fun cancelGroupDelayTest(group: String) {
        if (groupTestJobs[group] == null) return
        groupTestJobs[group]?.cancel()
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
        )
    }

    /**
     * 组的 TCP 握手延迟：直连节点 server:port，不用隧道，所以 VPN 没连上也能测。
     * 再点一次取消；结果与 HTTP 延迟分开存，互不覆盖。
     */
    fun testGroupTcpDelay(group: String) {
        if (group in _uiState.value.testingTcpGroups) {
            cancelGroupTcpDelayTest(group)
            return
        }
        val target = groupOf(group) ?: return
        val manager = fileManager ?: return
        val uuid = getActiveUuid() ?: return

        _uiState.value = _uiState.value.copy(
            testingTcpGroups = (_uiState.value.testingTcpGroups + group).toPersistentSet(),
        )
        val timeout = speedTestTimeoutMs()
        var job: Job? = null
        job = viewModelScope.launch {
            try {
                val endpoints = loadEndpoints(manager, uuid)
                if (endpoints.isEmpty()) {
                    Log.w(TAG, "No proxy endpoint found in profile, skip tcp delay")
                    return@launch
                }
                val gate = Semaphore(GROUP_TEST_CONCURRENCY)
                val results = coroutineScope {
                    target.all.map { name ->
                        async {
                            val endpoint = endpoints[name] ?: return@async null
                            name to gate.withPermit {
                                TcpDelayProbe.handshake(endpoint.host, endpoint.port, timeout)
                            }
                        }
                    }.mapNotNull { it.await() }.toMap()
                }
                if (tcpTestJobs[group] !== job) return@launch
                if (results.isEmpty()) return@launch
                _uiState.value = _uiState.value.copy(
                    tcpDelays = (_uiState.value.tcpDelays + results).toPersistentMap(),
                )
                persistDelays(_uiState.value.groups)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Tcp delay test failed", e)
            } finally {
                if (tcpTestJobs[group] === job) {
                    tcpTestJobs.remove(group)
                    _uiState.value = _uiState.value.copy(
                        testingTcpGroups = (_uiState.value.testingTcpGroups - group).toPersistentSet(),
                    )
                }
            }
        }
        tcpTestJobs[group] = job
    }

    fun cancelGroupTcpDelayTest(group: String) {
        tcpTestJobs[group]?.cancel()
    }

    /** 单节点 TCP 握手：长按节点延迟徽章触发，只测这一个，不用等整组。 */
    fun testNodeTcpDelay(groupName: String, nodeName: String) {
        if (nodeName in _uiState.value.testingTcpNodes) return
        val manager = fileManager ?: return
        val activeUuid = getActiveUuid() ?: return
        groupOf(groupName) ?: return

        _uiState.value = _uiState.value.copy(
            testingTcpNodes = (_uiState.value.testingTcpNodes + nodeName).toPersistentSet(),
        )
        val timeout = speedTestTimeoutMs()
        viewModelScope.launch {
            try {
                val endpoint = withContext(Dispatchers.IO) { loadEndpoints(manager, activeUuid)[nodeName] }
                // 代际校验：握手期间换了订阅，旧结果不能写进新订阅的延迟表与快照
                if (getActiveUuid() != activeUuid) return@launch
                if (endpoint == null) {
                    Log.w(TAG, "No endpoint for node, skip tcp delay")
                    return@launch
                }
                val delay = TcpDelayProbe.handshake(endpoint.host, endpoint.port, timeout)
                if (getActiveUuid() != activeUuid) return@launch
                _uiState.value = _uiState.value.copy(
                    tcpDelays = (_uiState.value.tcpDelays + (nodeName to delay)).toPersistentMap(),
                )
                persistDelays(_uiState.value.groups)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Node tcp delay failed", e)
            } finally {
                // 仅同代际清理转圈标记，避免旧协程清空新订阅的状态
                if (getActiveUuid() == activeUuid) {
                    _uiState.value = _uiState.value.copy(
                        testingTcpNodes = (_uiState.value.testingTcpNodes - nodeName).toPersistentSet(),
                    )
                }
            }
        }
    }

    fun testNodeDelay(groupName: String, nodeName: String) {
        val repo = repository ?: return
        val scope = delayScope ?: return
        if (nodeName in _uiState.value.testingNodes) return
        val group = groupOf(groupName) ?: return
        val provider = providerProbes[nodeName]
        val testUrl = resolveTestUrl(group, provider)
        val timeout = speedTestTimeoutMs()
        val expectedStatus = provider?.expectedStatus ?: group.expectedStatus
        _uiState.value = _uiState.value.copy(
            testingNodes = (_uiState.value.testingNodes + nodeName).toPersistentSet(),
        )

        scope.launch {
            try {
                val result = nodeDelayGate.withPermit {
                    if (provider != null) {
                        repo.getProviderProxyDelay(provider.name, nodeName, testUrl, timeout, expectedStatus)
                    } else {
                        repo.getProxyDelay(nodeName, testUrl, timeout, expectedStatus)
                    }
                }
                if (repository !== repo) return@launch
                val error = result.exceptionOrNull()
                if (error is CancellationException) throw error
                val delayValue = result.getOrNull()?.delay?.takeUnless { it == 0 } ?: DelayResult.FAILED

                // 单节点就地更新延迟，不全量重拉配置
                val updatedGroups = _uiState.value.groups.map { group ->
                    if (nodeName in group.all) {
                        val newDelays = group.delays.toMutableMap()
                        newDelays[nodeName] = delayValue
                        group.copy(delays = newDelays.toPersistentMap())
                    } else {
                        group
                    }
                }.toPersistentList()

                _uiState.value = _uiState.value.copy(groups = updatedGroups)
            } finally {
                if (repository === repo) {
                    _uiState.value = _uiState.value.copy(
                        testingNodes = (_uiState.value.testingNodes - nodeName).toPersistentSet(),
                    )
                }
            }
        }
    }

    // === 测速设置 ===

    /** 用户自设的测速地址；空串表示跟随组内 url。 */
    fun speedTestUrl(): String = storage?.getString(StorageKeys.SPEEDTEST_URL, "").orEmpty()

    /** 超时毫秒，限制在 1~20 秒，避免手滑填出 0 或天文数字。 */
    fun speedTestTimeoutMs(): Int =
        storage?.getString(StorageKeys.SPEEDTEST_TIMEOUT_MS, DEFAULT_TIMEOUT_MS.toString())
            ?.toIntOrNull()
            ?.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
            ?: DEFAULT_TIMEOUT_MS

    /** 地址优先级：用户设置 > provider 自带 url > 组 url > 默认。 */
    private fun resolveTestUrl(group: ProxyGroupUi, provider: ProviderProbe?): String {
        val custom = speedTestUrl()
        if (custom.isNotEmpty()) return custom
        val providerUrl = provider?.testUrl.orEmpty()
        if (providerUrl.isNotEmpty()) return providerUrl
        return group.testUrl.ifEmpty { DEFAULT_TEST_URL }
    }

    /**
     * 只存成功值：失败/超时会随网络恢复而变化，缓存它们只会误导。
     */
    private fun persistDelays(groups: List<ProxyGroupUi>) {
        val uuid = getActiveUuid() ?: return
        val merged = LinkedHashMap<String, Int>()
        val mergedTcp = LinkedHashMap<String, Int>(cachedTcpDelays)
        val mergedLoss = LinkedHashMap<String, Int>(cachedLossRates)
        groups.forEach { group ->
            group.delays.forEach { (name, delay) -> if (delay > 0) merged[name] = delay }
        }
        _uiState.value.tcpDelays.forEach { (name, delay) -> if (delay > 0) mergedTcp[name] = delay }
        _uiState.value.lossRates.forEach { (name, loss) -> mergedLoss[name] = loss }
        cachedUuid = uuid
        cachedDelays = merged
        cachedTcpDelays = mergedTcp
        cachedLossRates = mergedLoss
        DelayCacheStore.write(
            storage,
            DelaySnapshot(
                uuid = uuid,
                savedAt = System.currentTimeMillis(),
                delays = merged,
                tcpDelays = mergedTcp,
                lossRates = mergedLoss,
            ),
        )
    }

    /**
     * 测丢包并选最优。
     *
     * 烂线路上丢包比延迟更能决定体感：80ms 但两成丢包的节点，实际还不如 200ms 一点不丢的。
     * 对组内每个节点打 [LOSS_PROBE_COUNT] 次探测，按失败次数算丢包率，再在「丢包最低」的
     * 那一档里挑延迟最低的节点选中。探测走内核 delay 接口，与逐节点测速同一条通路。
     */
    fun testGroupLossAndSelectBest(group: String) {
        val repo = repository ?: return
        val scope = delayScope ?: return
        val target = groupOf(group) ?: return
        if (!target.isSelectable || target.all.isEmpty()) return
        if (group in _uiState.value.testingGroups) return
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups + group).toPersistentSet(),
        )

        var job: Job? = null
        job = scope.launch {
            try {
                val gate = Semaphore(GROUP_TEST_CONCURRENCY)
                val probes = coroutineScope {
                    target.all.map { name ->
                        async {
                            val provider = providerProbes[name]
                            val url = resolveTestUrl(target, provider)
                            val expected = provider?.expectedStatus ?: target.expectedStatus
                            name to gate.withPermit {
                                probeLoss(repo, name, url, expected, provider)
                            }
                        }
                    }.map { it.await() }.toMap()
                }
                if (repository !== repo) return@launch
                applyLossProbes(group, probes)
                val best = probes.entries
                    .filter { it.value.meanDelay > 0 }
                    .minWithOrNull(
                        compareBy<Map.Entry<String, LossProbe>>(
                            { it.value.loss },
                            { it.value.meanDelay },
                        )
                    )
                    ?.key
                if (best != null) applySelection(repo, group, best)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Loss test failed", e)
            } finally {
                if (groupTestJobs[group] === job) {
                    groupTestJobs.remove(group)
                    if (repository === repo) {
                        _uiState.value = _uiState.value.copy(
                            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
                        )
                    }
                }
            }
        }
        groupTestJobs[group] = job
    }

    private data class LossProbe(val loss: Int, val meanDelay: Int)

    /** 连续探测同一节点：失败按丢包计，成功值取平均作为该节点这一轮的延迟。 */
    private suspend fun probeLoss(
        repo: MihomoRepository,
        name: String,
        testUrl: String,
        expectedStatus: String,
        provider: ProviderProbe?,
    ): LossProbe {
        var failed = 0
        var delaySum = 0L
        var ok = 0
        repeat(LOSS_PROBE_COUNT) { index ->
            if (index > 0) delay(LOSS_PROBE_GAP_MS)
            val outcome = if (provider != null) {
                repo.getProviderProxyDelay(
                    provider = provider.name,
                    name = name,
                    testUrl = testUrl,
                    timeout = LOSS_PROBE_TIMEOUT_MS,
                    expectedStatus = expectedStatus,
                )
            } else {
                repo.getProxyDelay(
                    name = name,
                    testUrl = testUrl,
                    timeout = LOSS_PROBE_TIMEOUT_MS,
                    expectedStatus = expectedStatus,
                )
            }
            val value = outcome.getOrNull()?.delay ?: 0
            if (value > 0) {
                ok++
                delaySum += value
            } else {
                failed++
            }
        }
        return LossProbe(
            loss = failed * 100 / LOSS_PROBE_COUNT,
            meanDelay = if (ok > 0) (delaySum / ok).toInt() else DelayResult.FAILED,
        )
    }

    /** 丢包率与这一轮的平均延迟一起落到状态与缓存，页面上立刻能看到数字。 */
    private fun applyLossProbes(group: String, probes: Map<String, LossProbe>) {
        val losses = probes.mapValues { it.value.loss }
        val delays = probes.mapValues { it.value.meanDelay }
        val updatedGroups = _uiState.value.groups.map { current ->
            if (current.name != group) return@map current
            current.copy(
                delays = (current.delays + delays.filterKeys { it in current.all }).toPersistentMap(),
            )
        }.toPersistentList()
        _uiState.value = _uiState.value.copy(
            groups = updatedGroups,
            lossRates = (_uiState.value.lossRates + losses).toPersistentMap(),
        )
        persistDelays(updatedGroups)
    }

    /** 测速并选最优：测完把组切到延迟最低的节点，省掉逐个数数字挑节点的步骤。 */
    fun testGroupAndSelectBest(group: String) {
        val repo = repository ?: return
        val scope = delayScope ?: return
        val target = groupOf(group) ?: return
        if (!target.isSelectable || target.all.isEmpty()) return
        if (group in _uiState.value.testingGroups) return
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups + group).toPersistentSet(),
        )

        val customUrl = speedTestUrl()
        val timeout = speedTestTimeoutMs()
        var job: Job? = null
        job = scope.launch {
            try {
                if (customUrl.isNotEmpty()) {
                    testGroupByNodes(repo, target, customUrl, timeout)
                } else {
                    repo.healthCheckGroup(group).getOrThrow()
                    refreshAfterTest(repo)
                }
                if (repository !== repo) return@launch
                val best = groupOf(group)?.let { current ->
                    current.delays
                        .filterKeys { it in current.all }
                        .filterValues { it > 0 }
                        .minByOrNull { it.value }
                        ?.key
                }
                if (best != null) applySelection(repo, group, best)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Test and select best failed", e)
            } finally {
                if (groupTestJobs[group] === job) {
                    groupTestJobs.remove(group)
                    if (repository === repo) {
                        _uiState.value = _uiState.value.copy(
                            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
                        )
                    }
                }
            }
        }
        groupTestJobs[group] = job
    }

    /** 全量刷新并等它落盘，最多 3 秒，供「测完选最优」读到最新的逐节点延迟。 */
    private suspend fun refreshAfterTest(repo: MihomoRepository) {
        loadProxies()
        repeat(30) {
            if (loadJob?.isActive != true) return
            delay(100)
        }
    }

    private suspend fun applySelection(repo: MihomoRepository, group: String, proxy: String) {
        repo.selectProxy(group, proxy).onSuccess {
            if (repository !== repo) return@onSuccess
            _uiState.value = _uiState.value.copy(
                groups = _uiState.value.groups
                    .map {
                        when {
                            it.name != group -> it
                            it.isSelector -> it.copy(now = proxy)
                            else -> it.copy(now = proxy, fixed = proxy)
                        }
                    }
                    .toPersistentList()
            )
            saveSelection(group, proxy)
        }
    }

    /**
     * 节点地址表。订阅目录没变就复用上次解析结果：测速是高频操作，
     * 每次都重新读整份 YAML 会拖慢点按响应。
     */
    private suspend fun loadEndpoints(
        manager: ProfileFileManager,
        uuid: String,
    ): Map<String, ProxyEndpointIndex.Endpoint> = withContext(Dispatchers.IO) {
        val stamp = runCatching { manager.getDirectoryLastModified(uuid, false) }.getOrNull() ?: 0L
        val key = "$uuid:$stamp"
        if (key == endpointCacheKey) return@withContext endpointCache
        val loaded = ProxyEndpointIndex.load(manager, uuid)
        endpointCacheKey = key
        endpointCache = loaded
        loaded
    }

    private suspend fun saveSelection(group: String, proxy: String) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        dao.insert(SelectionEntity(uuid = uuid, proxy = group, selected = proxy))
    }

    private fun groupOf(name: String): ProxyGroupUi? =
        _uiState.value.groups.firstOrNull { it.name == name }

    private suspend fun clearSelection(group: String) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        dao.remove(uuid = uuid, proxy = group)
    }

    companion object {
        const val GLOBAL_GROUP = "GLOBAL"
        const val MODE_GLOBAL = "global"
        const val MODE_DIRECT = "direct"
        const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
        const val DEFAULT_TIMEOUT_MS = 5000
        const val MIN_TIMEOUT_MS = 1000
        const val MAX_TIMEOUT_MS = 20000

        // 2.5 秒一轮足够反映组内出口变化，1 秒会把测速期的整页刷新变成闪烁
        private const val GROUP_TEST_POLL_INTERVAL_MS = 2_500L

        // 并发上限：组测速 8，手点单节点 6（探针是廉价 HTTP 请求，再高内核会排队反而更慢）
        private const val GROUP_TEST_CONCURRENCY = 8
        private const val NODE_TEST_CONCURRENCY = 6

        // 丢包探测：每个节点打 8 发（12.5% 一档），失败即计入丢包；单发超时压到 1.5 秒，
        // 整组几十个节点也不至于等到没耐心
        private const val LOSS_PROBE_COUNT = 8
        private const val LOSS_PROBE_TIMEOUT_MS = 1_500
        private const val LOSS_PROBE_GAP_MS = 60L
        private const val TAG = "ProxyViewModel"
    }

    private fun resolveDelay(name: String, groupTestUrl: String, allProxies: Map<String, ProxyNode>): Int? =
        resolveProxyDelay(name, groupTestUrl, allProxies) { providerProbes[it]?.testUrl }
}

/** 子组沿 now 取当前出口；叶子尚无记录时回退到子组自身测速历史，步数上限防配置环。 */
internal fun resolveProxyDelay(
    name: String,
    groupTestUrl: String,
    allProxies: Map<String, ProxyNode>,
    providerTestUrlOf: (String) -> String? = { null },
): Int? {
    fun readOwnDelay(proxy: ProxyNode, nodeName: String, testUrl: String): Int? {
        val delay = proxy.extra[testUrl]?.history?.lastOrNull()?.delay
            ?: providerTestUrlOf(nodeName)?.let { proxy.extra[it] }?.history?.lastOrNull()?.delay
            ?: proxy.history.lastOrNull()?.delay
            ?: return null
        return if (delay > 0) delay else DelayResult.FAILED
    }

    var current = name
    var testUrl = groupTestUrl
    var remaining = allProxies.size + 1
    while (remaining-- > 0) {
        val proxy = allProxies[current] ?: return null
        if (proxy.now.isNotEmpty()) {
            testUrl = proxy.testUrl.ifEmpty { testUrl }
            current = proxy.now
            continue
        }
        val leafDelay = readOwnDelay(proxy, current, testUrl)
        if (leafDelay != null) return leafDelay
        break
    }
    val origin = allProxies[name] ?: return null
    return if (origin.now.isNotEmpty()) readOwnDelay(origin, name, groupTestUrl) else null
}
