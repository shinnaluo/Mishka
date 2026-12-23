package top.yukonga.mishka.platform

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * 物理网络切换信号。
 *
 * 用 [SystemDnsObserver] 的 networkHandle 判断「换没换网」，不需要额外注册回调：
 * Wi-Fi 与蜂窝互切、连上新 AP 都会换 handle，同一条网络上下线不会误触发。
 * 首帧是注册时的当前网络，所以丢掉第一个值，只有真正切换才算变化。
 */
class NetworkChangeSignal(observer: SystemDnsObserver) {

    val changes: Flow<Unit> = observer.observe()
        .map { it.handle }
        .distinctUntilChanged()
        .drop(1)
        .map { }
}