package top.yukonga.mishka.service

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * root 侧的进程探测：回答「名单内应用的进程是不是真的没了」。
 *
 * 为什么需要 root：非 root 下 `getRunningAppProcesses` 只回自己（Android 5.1 起），
 * `/proc/<pid>` 对他人不可读（Android 9 起），只能退回流量近似。拿到 root 后可以直接读
 * `/proc/<pid>/oom_score_adj` 区分「活进程」与「cached/empty 进程」——后者是应用退出后
 * 被系统缓存几分钟的壳，只看进程存在会让代理多挂十几分钟。
 *
 * 约定：任何一步失败（没 root、用户拒绝授权、命令超时、输出解析不出）一律返回 `null`，
 * 由调用方退回流量近似，不做猜测。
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

    /** 一次 `su -c` 往返的上限。首次授权会弹 Magisk 对话框，超时就当没授权。 */
    private const val SU_TIMEOUT_SECONDS = 5L

    /** cached / empty 进程的 oom_score_adj 区间下界；低于它的才算「真在跑」。 */
    private const val CACHED_OOM_ADJ = 900

    @Volatile
    private var cachedSuPath: String? = null

    @Volatile
    private var probed = false

    fun suPath(): String? {
        if (probed) return cachedSuPath
        val found = SU_CANDIDATES.firstOrNull { runCatching { File(it).exists() }.getOrDefault(false) }
        cachedSuPath = found
        probed = true
        return found
    }

    /** 一次性探测 root 是否可用（会触发授权弹窗，别在主线程调）。 */
    suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        val su = suPath() ?: return@withContext false
        val out = runSu(su, "id") ?: return@withContext false
        out.contains("uid=0")
    }

    /**
     * 名单内仍「活着」的包集合。
     *
     * @param packageUids 包名 → uid（调用方用 PackageManager 解析，解析不到的包不必传）
     * @return null 表示 root 不可用，调用方应退回流量近似
     */
    suspend fun activePackages(packageUids: Map<String, Int>): Set<String>? = withContext(Dispatchers.IO) {
        if (packageUids.isEmpty()) return@withContext emptySet()
        val su = suPath() ?: return@withContext null
        // toybox 的 ps 没有 --ppid 之类的花活，用 while read 拼「uid + oom_score_adj」两列，
        // 一次往返拿全表：进程数约几百，Android 的 mksh 跑这个循环在 200ms 量级
        val script = "ps -A -o PID,UID | tail -n +2 | while read pid uid; do " +
            "adj=\$(cat /proc/\$pid/oom_score_adj 2>/dev/null || echo 600); " +
            "echo \"\$uid \$adj\"; done"
        val out = runSu(su, script) ?: return@withContext null

        val aliveUids = HashSet<Int>()
        out.lineSequence().forEach { line ->
            val parts = line.trim().split(' ')
            if (parts.size < 2) return@forEach
            val uid = parts[0].toIntOrNull() ?: return@forEach
            val adj = parts[1].toIntOrNull() ?: return@forEach
            if (adj < CACHED_OOM_ADJ) aliveUids += uid
        }
        packageUids.filterValues { it in aliveUids }.keys
    }

    private fun runSu(su: String, script: String): String? = runCatching {
        val process = ProcessBuilder(su, "-c", script).redirectErrorStream(true).start()
        // waitFor 带超时：超时说明 Magisk 授权框没人点，把子进程收掉，避免常驻僵尸
        val finished = process.waitFor(SU_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroy()
            return@runCatching null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (process.exitValue() == 0) output else null
    }.onFailure { Log.w(TAG, "su probe failed: ${it.javaClass.simpleName}") }.getOrNull()

    private const val TAG = "RootProbe"
}