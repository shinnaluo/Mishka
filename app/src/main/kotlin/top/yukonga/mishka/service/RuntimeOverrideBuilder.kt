package top.yukonga.mishka.service

import top.yukonga.mishka.domain.model.ConfigurationOverride
import top.yukonga.mishka.domain.model.resolveSecretOrNull

object RuntimeOverrideBuilder {

    internal const val VPN_TUN_MTU = 9000
    internal const val VPN_GATEWAY = "172.19.0.1"
    internal const val VPN_GATEWAY6 = "fdfe:dcba:9876::1"
    internal const val VPN_PREFIX = 30
    internal const val VPN_PREFIX6 = 126
    internal const val VPN_DNS = "172.19.0.2"
    internal const val VPN_DNS6 = "fdfe:dcba:9876::2"

    internal fun build(
        userOverride: ConfigurationOverride,
        runtimeMode: String,
    ): ConfigurationOverride {
        val wifiRuntimeMode = runtimeMode
            .takeIf { it == "rule" || it == "global" || it == "direct" }
        return userOverride.copy(
            externalController = null,
            secret = userOverride.resolveSecretOrNull(),
            mode = wifiRuntimeMode ?: userOverride.mode,
            // unified-delay 默认开：海外节点被分段 TCP 拆包时，普通延迟会虚高到无法横向比较。
            // 用户显式关过就尊重用户设置
            unifiedDelay = userOverride.unifiedDelay ?: true,
            // tcp-concurrent 默认开：同一域名解析出多个 IP 时并发建连取最快的那个。
            // 烂线路上经常只有个别 IP 通，串行拨会把失败的 RTT 一个个叠上去
            tcpConcurrent = userOverride.tcpConcurrent ?: true,
        )
    }

    internal fun tunConfig(stack: String?, ipv6: Boolean, hijack: Boolean): ConfigGenerator.TunConfig =
        ConfigGenerator.TunConfig(
            gateway = buildString {
                append("$VPN_GATEWAY/$VPN_PREFIX")
                if (ipv6) append(",$VPN_GATEWAY6/$VPN_PREFIX6")
            },
            stack = stack ?: "mips",
            dnsHijack = buildList {
                add(if (hijack) "0.0.0.0:53" else "$VPN_DNS:53")
                if (ipv6 && !hijack) add("[$VPN_DNS6]:53")
            },
            mtu = VPN_TUN_MTU,
        )
}
