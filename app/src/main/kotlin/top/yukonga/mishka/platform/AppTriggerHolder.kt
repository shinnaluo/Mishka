package top.yukonga.mishka.platform

/**
 * 「按应用自动连接」当前让代理保持开启的应用。
 *
 * 只在内存里放一个标签：代理通知每秒刷新一次流量，直接读这个字段即可，
 * 不必为了一个名字去查包名映射或落盘。进程一死就自然清空，不会留下陈旧值。
 */
object AppTriggerHolder {

    /** 应用名（已本地化），没有触发应用时为 null。 */
    @Volatile
    var label: String? = null
        private set

    /** 当前持有者的包名，用于判断候选集变化时是否要重新挑一个。 */
    @Volatile
    var packageName: String? = null
        private set

    fun set(packageName: String, label: String) {
        this.packageName = packageName
        this.label = label
    }

    fun clear() {
        packageName = null
        label = null
    }
}