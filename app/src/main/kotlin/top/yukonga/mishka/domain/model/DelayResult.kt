package top.yukonga.mishka.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class DelayResult(
    val delay: Int = 0,
) {
    companion object {
        const val TIMEOUT = -1
        const val FAILED = -2

        // 内核明确拒绝（节点类型不支持该方式测速 / 节点已不存在），与网络层失败分开报
        const val UNSUPPORTED = -3

        // TCP 握手被对端拒绝（端口不通），能连但拒绝 ≠ 超时
        const val REFUSED = -4
    }
}
