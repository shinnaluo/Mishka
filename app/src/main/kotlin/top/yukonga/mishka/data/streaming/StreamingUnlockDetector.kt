package top.yukonga.mishka.data.streaming

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** 单个流媒体平台的探测结果状态。 */
enum class StreamingStatus {
    /** 尚未探测。 */
    UNKNOWN,

    /** 当前出口可访问该平台（2xx）。 */
    UNLOCKED,

    /** 平台返回受限/不可用状态码（403/404/451 等）。 */
    BLOCKED,

    /** 网络异常、超时或其他请求失败。 */
    FAILED,
}

/** 单个平台的探测结果。 */
data class PlatformResult(
    val key: String,
    val status: StreamingStatus,
    val httpCode: Int = -1,
)

/**
 * 流媒体平台可达性探测。
 *
 * 只经当前系统出口（代理运行时即当前隧道）向公开特征端点发一次轻量请求，按状态码分类；
 * 不做登录态 / 地区资料库这类需要会话的严格解锁判定。是否发起探测由调用方按
 * STREAMING_DETECT_ENABLED 开关门控，本类不读取持久化偏好。
 */
object StreamingUnlockDetector {

    private const val TIMEOUT_MS = 6000

    /** 参与探测的平台；key 与 UI 文案映射保持一致。 */
    private val PLATFORMS = listOf(
        Platform("youtube", "https://www.youtube.com/"),
        Platform("netflix", "https://www.netflix.com/title/80018499"),
        Platform("disneyplus", "https://www.disneyplus.com/"),
    )

    private data class Platform(val key: String, val url: String)

    /** 对全部平台并行探测，返回顺序与 [PLATFORMS] 一致。 */
    suspend fun detectAll(): List<PlatformResult> = withContext(Dispatchers.IO) {
        PLATFORMS.map { probe(it) }
    }

    private fun probe(platform: Platform): PlatformResult {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(platform.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            val code = connection.responseCode
            PlatformResult(platform.key, classify(code), code)
        } catch (e: SocketTimeoutException) {
            PlatformResult(platform.key, StreamingStatus.FAILED)
        } catch (e: IOException) {
            PlatformResult(platform.key, StreamingStatus.FAILED)
        } finally {
            connection?.disconnect()
        }
    }

    private fun classify(code: Int): StreamingStatus = when {
        code in 200..299 -> StreamingStatus.UNLOCKED
        code in setOf(403, 404, 451) -> StreamingStatus.BLOCKED
        else -> StreamingStatus.FAILED
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
}
