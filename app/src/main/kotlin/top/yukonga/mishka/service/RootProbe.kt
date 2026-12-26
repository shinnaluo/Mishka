package top.yukonga.mishka.service

import java.io.File

/**
 * root 路径探测：只回答「系统里有没有 su」。
 *
 * 私人 DNS 联动写系统设置被直接写拒绝时，才退回一次性 su；探测到路径即可，
 * 命令往返由调用方自己带超时强杀。
 */
object RootProbe {

    /** 常见 su 路径；Magisk / KernelSU 都会在其中之一落一个 su。 */
    private val SU_CANDIDATES = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/su/bin/su",
        "/debug_ramdisk/su",
    )

    @Volatile
    private var cachedSuPath: String? = null

    @Volatile
    private var probed = false

    /** 找到的 su 路径；没有 root 候选返回 null。 */
    fun suPath(): String? {
        if (probed) return cachedSuPath
        val found = SU_CANDIDATES.firstOrNull { File(it).exists() }
        cachedSuPath = found
        probed = true
        return found
    }
}
