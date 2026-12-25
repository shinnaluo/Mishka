package top.yukonga.mishka.data.speedtest

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import top.yukonga.mishka.platform.PlatformStorage

/** 上一次测速结果快照。重启后先把它画出来，避免整页刷新图标；换网络或换订阅即失效。 */
@Serializable
data class DelaySnapshot(
    val uuid: String = "",
    val savedAt: Long = 0L,
    val delays: Map<String, Int> = emptyMap(),
    val tcpDelays: Map<String, Int> = emptyMap(),
    // 丢包率百分比，键是节点名；缺省空表，老快照照样能读
    val lossRates: Map<String, Int> = emptyMap(),
)

object DelayCacheStore {

    private const val KEY = "proxy_delay_cache"

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    fun read(storage: PlatformStorage?): DelaySnapshot {
        val text = storage?.getString(KEY, "").orEmpty()
        if (text.isEmpty()) return DelaySnapshot()
        return runCatching { json.decodeFromString<DelaySnapshot>(text) }.getOrDefault(DelaySnapshot())
    }

    fun write(storage: PlatformStorage?, snapshot: DelaySnapshot) {
        val text = runCatching { json.encodeToString(snapshot) }.getOrNull() ?: return
        storage?.putString(KEY, text)
    }

    fun clear(storage: PlatformStorage?) {
        storage?.putString(KEY, "")
    }
}