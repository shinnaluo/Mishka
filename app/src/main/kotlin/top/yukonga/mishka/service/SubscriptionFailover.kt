package top.yukonga.mishka.service

import kotlin.time.Clock
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.domain.repository.SubscriptionRepository
import top.yukonga.mishka.platform.ProxyServiceController

/**
 * 订阅顺序与「失效自动切换」的判定中心。
 *
 * 失效口径刻意保守——只认有确定证据的两种情况，避免误切把用户从能用的线路上踢下来：
 *  - 到期：`expire > 0` 且已过
 *  - 超额：`total > 0` 且 上传+下载 已达标
 *
 * 「节点全挂」不在这里判：要测速才有结论，代价高、误判率也高，留给通知上的「换订阅」
 * 手动兜底（见 [QuickActionReceiver]）。
 */
object SubscriptionFailover {

    fun now(): Long = Clock.System.now().toEpochMilliseconds()

    fun isUnusable(subscription: Subscription, now: Long = now()): Boolean {
        if (subscription.expire > 0 && subscription.expire <= now) return true
        if (subscription.total > 0 && subscription.upload + subscription.download >= subscription.total) return true
        return false
    }

    /** 顺序里的下一个（环形），不看可用性；通知上的手动「换订阅」走这条。 */
    fun nextInOrder(list: List<Subscription>, currentId: String?): Subscription? {
        if (list.size < 2) return null
        val index = list.indexOfFirst { it.id == currentId }
        if (index < 0) return list.firstOrNull()
        return list[(index + 1) % list.size]
    }

    /** 顺序里下一个仍然可用的（环形）；全都不可用返回 null，表示不该动。 */
    fun nextUsable(list: List<Subscription>, currentId: String?, now: Long = now()): Subscription? {
        if (list.size < 2) return null
        val index = list.indexOfFirst { it.id == currentId }
        val start = if (index < 0) 0 else index + 1
        for (step in list.indices) {
            val candidate = list[(start + step) % list.size]
            if (candidate.id == currentId) continue
            if (!isUnusable(candidate, now)) return candidate
        }
        return null
    }

    /**
     * 切到 [target]：先写 active，再让在跑的代理跟着换。
     * 代理没在跑时 [ProxyServiceController.restartWhenReady] 什么都不做，下次启动自然用新订阅。
     */
    fun apply(
        repository: SubscriptionRepository,
        controller: ProxyServiceController,
        target: Subscription,
    ) {
        repository.setActive(target.id)
        // 上游把重启入口改成无参（内部自己读当前 active 订阅），这里跟着改
        controller.restartWhenReady()
    }
}