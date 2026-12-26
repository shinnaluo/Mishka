package top.yukonga.mishka.service

import android.content.Context
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import java.util.concurrent.TimeUnit

/**
 * 私人 DNS 联动：代理连上时把系统的「私人 DNS（Private DNS）」关掉，代理断开后再按配置恢复。
 *
 * 为什么需要它：私人 DNS 走的是系统解析器的 DoT 通道，和 VPN 自己的 DNS 劫持/分流是两套东西。
 * 开着 hostname 模式时，部分运营商会把 DoT 建连掐掉，表现就是「代理连上了，但系统 App 全都
 * 解析失败」；反过来，代理断开后如果还留着 off，用户又会丢掉运营商级的加密解析。
 *
 * 实现上只用 Settings.Global 这一条通路：
 * - 应用若拿到 WRITE_SECURE_SETTINGS（adb 授权或 root 提权装到 /system 分区），直接写，
 *   不起子进程、不弹 su 授权、当场生效；
 * - 没有权限时退回 `su -c settings put`，只在连接/断开这种低频时刻发生，开销可以忽略。
 *
 * 「关闭前先记原值」是必须的：用户原来可能是 opportunistic，恢复时不能硬写 hostname，
 * 否则等于替他改了系统设置。
 */
internal object PrivateDnsLinker {
    private const val TAG = "PrivateDnsLinker"
    private const val MODE_KEY = "private_dns_mode"
    private const val SPECIFIER_KEY = "private_dns_specifier"

    /** 一次性 `su -c` 往返上限；超时即强杀，避免常驻僵尸。 */
    private const val SU_TIMEOUT_SECONDS = 5L

    fun start(context: Context, storage: PlatformStorage, scope: CoroutineScope) {
        scope.launch {
            ProxyServiceBridge.state
                .map { it.state }
                .distinctUntilChanged()
                .collect { state ->
                    when (state) {
                        ProxyState.Running -> applyOff(context, storage)
                        ProxyState.Stopped, ProxyState.Error -> restore(context, storage)
                        else -> Unit
                    }
                }
        }
    }

    /** 代理进入 Running：记住原设置，然后把私人 DNS 置为 off。 */
    private fun applyOff(context: Context, storage: PlatformStorage) {
        if (!storage.getString(StorageKeys.PRIVATE_DNS_LINK_ENABLED, "false").toBool()) return
        if (storage.getString(StorageKeys.PRIVATE_DNS_LINK_ACTIVE, "false").toBool()) return
        if (read(context, MODE_KEY) == "off") return
        storage.putString(StorageKeys.PRIVATE_DNS_LINK_SAVED_MODE, read(context, MODE_KEY))
        storage.putString(StorageKeys.PRIVATE_DNS_LINK_SAVED_SPECIFIER, read(context, SPECIFIER_KEY))
        if (write(context, MODE_KEY, "off")) {
            storage.putString(StorageKeys.PRIVATE_DNS_LINK_ACTIVE, "true")
            Log.i(TAG, "private dns disabled while proxy running")
        }
    }

    /** 代理断开：填了地址就恢复成 hostname + 该地址，没填就原样恢复关闭前的值。 */
    private fun restore(context: Context, storage: PlatformStorage) {
        if (!storage.getString(StorageKeys.PRIVATE_DNS_LINK_ACTIVE, "false").toBool()) return
        val host = storage.getString(StorageKeys.PRIVATE_DNS_LINK_HOST, "").trim()
        val ok = if (host.isNotEmpty()) {
            write(context, SPECIFIER_KEY, host) && write(context, MODE_KEY, "hostname")
        } else {
            val mode = storage.getString(StorageKeys.PRIVATE_DNS_LINK_SAVED_MODE, "")
                .ifEmpty { "off" }
            val specifier = storage.getString(StorageKeys.PRIVATE_DNS_LINK_SAVED_SPECIFIER, "")
            if (specifier.isNotEmpty()) write(context, SPECIFIER_KEY, specifier)
            write(context, MODE_KEY, mode)
        }
        if (!ok) {
            Log.w(TAG, "restore private dns failed, will retry on next stop")
            return
        }
        storage.putString(StorageKeys.PRIVATE_DNS_LINK_ACTIVE, "false")
        storage.putString(StorageKeys.PRIVATE_DNS_LINK_SAVED_MODE, "")
        storage.putString(StorageKeys.PRIVATE_DNS_LINK_SAVED_SPECIFIER, "")
        Log.i(TAG, "private dns restored")
    }

    private fun read(context: Context, key: String): String =
        runCatching { Settings.Global.getString(context.contentResolver, key) }
            .getOrNull().orEmpty()

    /** 先走应用内直写，被权限挡掉再退回 su。返回值是「写完读回来确实变了」。 */
    private fun write(context: Context, key: String, value: String): Boolean {
        val direct = runCatching {
            Settings.Global.putString(context.contentResolver, key, value)
        }.isSuccess
        if (direct && read(context, key) == value) return true
        if (!direct) Log.i(TAG, "direct write denied on $key, falling back to su")
        return writeAsRoot(key, value) && read(context, key) == value
    }

    private fun writeAsRoot(key: String, value: String): Boolean {
        val su = RootProbe.suPath() ?: return false
        val command = "settings put global $key ${quote(value)}"
        val process = runCatching {
            ProcessBuilder(su, "-c", command).redirectErrorStream(true).start()
        }.getOrNull() ?: return false
        // 一次性 su：和 RootProbe / 关闭守卫一样带超时强杀；授权框没人点时不能让子进程常驻，
        // 也不能阻塞状态收集协程，导致后面的断开恢复一直跑不到。
        val finished = runCatching { process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            .getOrDefault(false)
        if (!finished) {
            runCatching { process.destroy() }
            return false
        }
        runCatching { process.inputStream.bufferedReader().readText() }
        return process.exitValue() == 0
    }

    /** 值来自用户输入，拼进 shell 前只保留安全字符，避免被当成命令分隔符。 */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun String.toBool(): Boolean = equals("true", ignoreCase = true)
}