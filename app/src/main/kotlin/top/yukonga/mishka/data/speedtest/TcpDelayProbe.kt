package top.yukonga.mishka.data.speedtest

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.mishka.domain.model.DelayResult
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * TCP 握手延迟：直接连节点的 server:port，量一次 connect 的耗时。
 *
 * 和 mihomo 的 /proxies/{name}/delay 相比，它不经过隧道，所以内核没启动、VPN 没连上也能测；
 * 代价是只反映「本机到节点端口」的连通与 RTT，不含隧道内 HTTP 请求的开销。
 */
object TcpDelayProbe {

    suspend fun handshake(host: String, port: Int, timeoutMs: Int): Int = withContext(Dispatchers.IO) {
        val startNanos = System.nanoTime()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            val elapsed = (System.nanoTime() - startNanos) / 1_000_000L
            // 亚毫秒也会被标成 0，交给 UI 前统一抬到 1
            elapsed.toInt().coerceIn(1, MAX_DELAY_MS)
        } catch (e: SocketTimeoutException) {
            DelayResult.TIMEOUT
        } catch (e: ConnectException) {
            DelayResult.REFUSED
        } catch (e: IOException) {
            DelayResult.FAILED
        }
    }

    private const val MAX_DELAY_MS = 100_000
}