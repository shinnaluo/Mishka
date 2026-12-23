package top.yukonga.mishka.data.speedtest

import top.yukonga.mishka.platform.ProfileFileManager
import java.io.File

/**
 * 节点地址索引：从订阅 YAML 里取 name -> server/port。
 *
 * mihomo 的 RESTful API 不暴露节点地址，所以「TCP 握手延迟」只能自己从配置文件取 endpoint。
 * 这里用容错的行解析而不引入 YAML 库：只关心 proxies: 段里的 name / server / port 三个键，
 * 支持块状写法与流式写法两种常见排版，解析不出来就跳过，不影响其他功能。
 */
object ProxyEndpointIndex {

    data class Endpoint(val host: String, val port: Int)

    // 单文件超过这个体积基本不是节点列表（多为规则集），跳过省 IO
    private const val MAX_FILE_CHARS = 4 * 1024 * 1024

    /** 汇总订阅目录下所有 YAML 的节点地址；读不到就返回空表，调用方按「无地址」处理。 */
    fun load(fileManager: ProfileFileManager, uuid: String): Map<String, Endpoint> {
        val result = LinkedHashMap<String, Endpoint>()
        val files = runCatching { fileManager.listImportedFiles(uuid) }.getOrNull().orEmpty()
        files.forEach { relativePath ->
            if (!relativePath.endsWith(".yaml", true) && !relativePath.endsWith(".yml", true)) return@forEach
            val text = runCatching { fileManager.readImportedFile(uuid, relativePath) }.getOrNull()
                ?: return@forEach
            if (text.length > MAX_FILE_CHARS) return@forEach
            parse(text, result)
        }
        // proxy-provider 的节点来自远程，不会写进订阅文件，mihomo 另存一份缓存，从那里补
        providerCacheFiles(fileManager).forEach { file ->
            val text = runCatching {
                if (file.length() > MAX_FILE_CHARS) return@forEach
                file.readText()
            }.getOrNull() ?: return@forEach
            parse(text, result)
        }
        return result
    }

    /** providers 缓存目录里的节点文件；不存在就返回空（未使用 proxy-provider 时是常态）。 */
    private fun providerCacheFiles(fileManager: ProfileFileManager): List<File> {
        val dir = runCatching { File(fileManager.getMihomoWorkDir(), "providers") }.getOrNull()
            ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { file ->
            file.isFile && (file.name.endsWith(".yaml", true) ||
                file.name.endsWith(".yml", true) ||
                !file.name.contains('.'))
        }?.toList().orEmpty()
    }

    /** 把一段 YAML 文本里的节点地址并入 [out]，同名以先出现的为准。 */
    fun parse(text: String, out: MutableMap<String, Endpoint>) {
        var inProxies = false
        var name: String? = null
        var server: String? = null
        var port: Int? = null

        fun flush() {
            val n = name
            val s = server
            val p = port
            if (n != null && s != null && p != null && p in 1..65535 && n !in out) {
                out[n] = Endpoint(s, p)
            }
            name = null
            server = null
            port = null
        }

        fun put(rawKey: String, rawValue: String) {
            val key = rawKey.trim()
            val value = unquote(rawValue.trim())
            if (value.isEmpty()) return
            when (key) {
                "name" -> name = value
                "server" -> server = value
                "port" -> port = value.toIntOrNull()
                else -> Unit
            }
        }

        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            if (line.isEmpty()) return@forEach
            val trimmed = line.trimStart()
            if (trimmed.startsWith("#")) return@forEach
            val indent = line.length - trimmed.length

            // 顶层键：proxies: 段开始，其它顶层键结束
            if (indent == 0) {
                flush()
                inProxies = trimmed.startsWith("proxies:") && !trimmed.startsWith("proxy-providers") &&
                        !trimmed.startsWith("proxy-groups")
                return@forEach
            }
            if (!inProxies) return@forEach

            if (trimmed.startsWith("- ") || trimmed == "-") {
                flush()
                val body = trimmed.removePrefix("-").trim()
                if (body.startsWith("{")) {
                    // 流式写法：一条节点写在一行里
                    body.removePrefix("{").removeSuffix("}").split(",").forEach { pair ->
                        val index = pair.indexOf(':')
                        if (index > 0) put(pair.substring(0, index), pair.substring(index + 1))
                    }
                    flush()
                    return@forEach
                }
                if (body.isEmpty()) return@forEach
                val index = body.indexOf(':')
                if (index > 0) put(body.substring(0, index), body.substring(index + 1))
                return@forEach
            }

            val index = trimmed.indexOf(':')
            if (index > 0) put(trimmed.substring(0, index), trimmed.substring(index + 1))
        }
        flush()
    }

    private fun unquote(value: String): String {
        if (value.length >= 2) {
            val first = value.first()
            val last = value.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length - 1)
            }
        }
        return value
    }
}