package top.yukonga.mishka.data.backup

import android.content.Context
import android.net.Uri
import androidx.room3.withWriteTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import top.yukonga.mishka.data.database.AppDatabase
import top.yukonga.mishka.data.database.ImportedEntity
import top.yukonga.mishka.data.database.PendingEntity
import top.yukonga.mishka.data.database.SelectionEntity
import top.yukonga.mishka.data.repository.ProfileProcessor
import top.yukonga.mishka.data.repository.SubscriptionRepositoryImpl
import top.yukonga.mishka.domain.model.ProfileType
import top.yukonga.mishka.platform.BootStartManager
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.service.AppOwnedFiles
import top.yukonga.mishka.service.ProfileFileOps
import top.yukonga.mishka.service.ProfileRevision
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupException(message: String) : Exception(message)

@Serializable
data class BackupProfile(
    val uuid: String,
    val name: String,
    val type: String,
    val source: String,
    val userAgent: String = "",
    val ageSecretKey: String = "",
    val interval: Long = 0,
    val upload: Long = 0,
    val download: Long = 0,
    val total: Long = 0,
    val expire: Long = 0,
    val createdAt: Long,
)

@Serializable
data class BackupSelection(
    val uuid: String,
    val proxy: String,
    val selected: String,
)

@Serializable
data class BackupSnapshot(
    val version: Int,
    val createdAt: Long,
    val imported: List<BackupProfile> = emptyList(),
    val pending: List<BackupProfile> = emptyList(),
    val selections: List<BackupSelection> = emptyList(),
    val stringPrefs: Map<String, String> = emptyMap(),
    val stringSetPrefs: Map<String, List<String>> = emptyMap(),
    val bootStartEnabled: Boolean = false,
) {
    init {
        if (version != BackupManager.BACKUP_VERSION) throw BackupException("Unsupported backup version $version")
    }
}

/**
 * WebDAV 备份/恢复的打包与落地。
 *
 * The manifest carries Room rows and portable preferences. Files include committed profiles,
 * drafts, stopped profile caches and global user settings. The process lock excludes lease acquisition
 * and import. The nested repository lock keeps the rows and directories together.
 * After restoring, restart the app to reload its in-memory stores.
 */
class BackupManager(
    private val context: Context,
    private val storage: PlatformStorage,
    private val database: AppDatabase,
    private val repository: SubscriptionRepositoryImpl,
    private val bootStartManager: BootStartManager,
) {
    private val importedDao get() = database.importedDao()
    private val pendingDao get() = database.pendingDao()
    private val selectionDao get() = database.selectionDao()

    private val mihomoDir: File
        get() = File(context.filesDir, "mihomo").also {
            if (Files.isSymbolicLink(it.toPath())) throw BackupException("Unexpected symlink: $it")
            Files.createDirectories(it.toPath())
        }

    /** 已勾选的备份类别；首次使用（未存过集合）视为全选，保持与历史全量备份一致。 */
    private fun includedCategories(): Set<String> {
        val saved = storage.getStringSet(StorageKeys.BACKUP_INCLUDE_CATEGORIES, emptySet())
        return if (saved.isEmpty()) BackupManager.ALL_CATEGORIES else saved
    }

    /** 打包到 SAF 文档。 */
    suspend fun exportTo(uri: Uri) = withContext(Dispatchers.IO) {
        // 先生成完整快照，读取失败或 VPN 仍在写缓存时不能截断已有的 SAF 备份。
        withTransferFile { file ->
            writeBackupTo(file)
            val out = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw BackupException("Cannot open $uri for writing")
            out.use { file.inputStream().use { input -> input.copyTo(out) } }
        }
        Unit
    }

    /** 打包到普通文件（WebDAV 上传的中转）。 */
    suspend fun writeBackupTo(file: File) = withContext(Dispatchers.IO) {
        file.outputStream().use { writeBackup(it) }
    }

    /**
     * 逐条目流式打包，整包不进内存。
     *
     * 备份内容可达数十 MB（provider 缓存），先攒成 ByteArray 再交出去等于把压缩包与它的
     * 来源同时按在堆上，恢复侧再叠一份全量解压结果——恰好是最容易 OOM 的组合。
     */
    private suspend fun writeBackup(out: OutputStream) = ProfileProcessor.withProcessLock {
        repository.withProfileLock {
            ProfileRevision.requireStopped()
            val prefs = storage.dumpAll()
            val categories = includedCategories()
            val includeProfiles = categories.contains(BackupManager.CATEGORY_PROFILES)
            val includeSelections = categories.contains(BackupManager.CATEGORY_SELECTIONS)
            val includePrefs = categories.contains(BackupManager.CATEGORY_PREFS)
            val snapshot = BackupSnapshot(
                version = BACKUP_VERSION,
                createdAt = System.currentTimeMillis(),
                imported = if (includeProfiles) importedDao.queryAll().map { it.toBackup() } else emptyList(),
                pending = if (includeProfiles) pendingDao.queryAll().map { it.toBackup() } else emptyList(),
                selections = if (includeSelections) selectionDao.queryAll()
                    .map { BackupSelection(it.uuid, it.proxy, it.selected) } else emptyList(),
                stringPrefs = if (includePrefs) portableStringPrefs(prefs) else emptyMap(),
                stringSetPrefs = if (includePrefs) prefs.filterKeys { it in SET_PREFS }
                    .mapNotNull { (k, v) ->
                        @Suppress("UNCHECKED_CAST")
                        (v as? Set<String>)?.let { k to it.toList() }
                    }
                    .toMap() else emptyMap(),
                bootStartEnabled = if (includePrefs) bootStartManager.isEnabled() else false,
            )

            val root = mihomoDir
            validateProfileFiles(snapshot, root)
            ZipOutputStream(out.buffered()).use { zip ->
                zip.putEntry(ENTRY_SNAPSHOT, json.encodeToString(snapshot).toByteArray())
                for (name in RESTORE_TARGETS) {
                    // 目录按勾选类别归类：配置/缓存随订阅，override 随偏好
                    val belongsToCategory = when (name) {
                        OVERRIDE_FILE -> includePrefs
                        else -> includeProfiles
                    }
                    if (!belongsToCategory) continue
                    val file = File(root, name)
                    if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) continue
                    if (Files.isSymbolicLink(file.toPath())) throw BackupException("Unexpected symlink: $file")
                    if (name == OVERRIDE_FILE) zip.putFile("$ENTRY_FILES_PREFIX/$name", file)
                    else zipDir(zip, file, "$ENTRY_FILES_PREFIX/$name", cache = name == PROFILE_CACHE)
                }
            }
        }
    }

    /**
     * 中转文件：WebDAV 收发都需要一个能带长度、可重复读的 body，用完即删。
     */
    suspend fun <T> withTransferFile(block: suspend (File) -> T): T {
        // The SAF/WebDAV writers create the file on IO. Keep callbacks on the caller's context.
        val file = File(context.cacheDir, "mishka-backup-${java.util.UUID.randomUUID()}.zip")
        return try {
            block(file)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { Files.deleteIfExists(file.toPath()) }
        }
    }

    /** 从 SAF 文档恢复。 */
    suspend fun importFrom(uri: Uri) = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw BackupException("Cannot open $uri for reading")
        input.use { restoreBackup(it) }
    }

    /**
     * 只读解析备份归档里的 backup.json：不落 staging、不解压任何文件，
     * 供恢复前在确认对话框展示摘要（版本、创建时间、订阅数量）。
     */
    suspend fun readSnapshot(uri: Uri): BackupSnapshot = withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw BackupException("Cannot open $uri for reading")
        input.use { readSnapshotPayload(it) }
    }

    /** 从普通文件恢复（WebDAV 下载的中转）。 */
    suspend fun restoreBackupFrom(file: File) = withContext(Dispatchers.IO) {
        file.inputStream().use { restoreBackup(it) }
    }

    private suspend fun restoreBackup(input: InputStream) = ProfileProcessor.withProcessLock {
        ProfileRevision.requireStopped()
        val root = mihomoDir
        val staging = Files.createTempDirectory(root.toPath(), ".restore-").toFile()
        try {
            val snapshot = extractToStaging(input, staging)
            repository.withProfileLock {
                ProfileRevision.requireStopped()
                withContext(NonCancellable) {
                    swapStagedFiles(root, staging) { replaceDatabase(snapshot) }
                    snapshot.stringPrefs.forEach { (k, v) -> if (k in STRING_PREFS) storage.putString(k, v) }
                    snapshot.stringSetPrefs.forEach { (k, v) -> if (k in SET_PREFS) storage.putStringSet(k, v.toSet()) }
                    val active = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "")
                    if (active.isNotEmpty() && importedDao.queryByUUID(active) == null) {
                        storage.putString(StorageKeys.ACTIVE_PROFILE_UUID, "")
                        storage.putString(StorageKeys.ACTIVE_PROFILE_NAME, "")
                    }
                    bootStartManager.setEnabled(snapshot.bootStartEnabled)
                }
            }
        } finally {
            AppOwnedFiles.delete(staging)
        }
    }

    private fun ImportedEntity.toBackup() = BackupProfile(
        uuid, name, type.name, source, userAgent, ageSecretKey,
        interval, upload, download, total, expire, createdAt,
    )

    private fun PendingEntity.toBackup() = BackupProfile(
        uuid, name, type.name, source, userAgent, ageSecretKey,
        interval, upload, download, total, expire, createdAt,
    )

    private fun BackupProfile.toImportedEntity(): ImportedEntity? = profileType()?.let {
        ImportedEntity(
            uuid, name, it, source, userAgent, ageSecretKey,
            interval, upload, download, total, expire, createdAt,
        )
    }

    private fun BackupProfile.toPendingEntity(): PendingEntity? = profileType()?.let {
        PendingEntity(
            uuid, name, it, source, userAgent, ageSecretKey,
            interval, upload, download, total, expire, createdAt,
        )
    }

    private fun ZipOutputStream.putEntry(name: String, data: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(data)
        closeEntry()
    }

    private fun ZipOutputStream.putFile(name: String, file: File) {
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) throw BackupException("Invalid backup file: $file")
        putNextEntry(ZipEntry(name))
        file.inputStream().use { it.copyTo(this) }
        closeEntry()
    }

    /**
     * 三表清空重放。**必须整体一个事务**：逐条 insert 各自一个隐式事务，中途抛（备份里
     * 重复 uuid 会撞上 ImportedDao 的 ABORT）就留下半张表，而此时文件已经换完了。
     * 未知 ProfileType（未来版本新增）跳过该条而非让整次恢复失败。
     */
    private suspend fun replaceDatabase(snapshot: BackupSnapshot) {
        database.withWriteTransaction {
            importedDao.clearAll()
            pendingDao.clearAll()
            selectionDao.clearAll()
            snapshot.imported.forEach { p -> p.toImportedEntity()?.let { importedDao.insert(it) } }
            snapshot.pending.forEach { p -> p.toPendingEntity()?.let { pendingDao.insert(it) } }
            snapshot.selections.forEach {
                selectionDao.insert(SelectionEntity(it.uuid, it.proxy, it.selected))
            }
        }
    }

    /** 每次换入可逆，直到对应的 Room 事务成功才能删除原文件。 */
    private suspend fun swapStagedFiles(root: File, staging: File, commit: suspend () -> Unit) {
        val old = Files.createTempDirectory(root.toPath(), ".restore-old-").toFile()
        val moves = mutableListOf<Pair<File, File>>()
        fun move(from: File, to: File) {
            if (Files.notExists(from.toPath(), NOFOLLOW_LINKS)) return
            Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
            moves.add(from to to)
        }
        try {
            for (name in RESTORE_TARGETS) {
                val current = File(root, name)
                move(current, File(old, name))
                move(File(staging, name), current)
            }
            commit()
        } catch (error: Throwable) {
            try {
                for ((from, to) in moves.asReversed()) Files.move(to.toPath(), from.toPath(), ATOMIC_MOVE)
                Files.delete(old.toPath())
            } catch (failure: IOException) {
                throw IOException("Cannot roll back restore. Previous data retained at $old", failure).also { it.addSuppressed(error) }
            }
            throw error
        }
        AppOwnedFiles.delete(old)
    }

    private fun zipDir(zip: ZipOutputStream, dir: File, prefix: String, cache: Boolean) {
        val children = dir.listFiles() ?: throw BackupException("Cannot list $dir")
        for (file in children) {
            if (Files.isSymbolicLink(file.toPath()) || file.name in ProfileFileOps.GEODATA_FILES) continue
            if (cache && transientCacheEntry(file.name)) continue
            val name = "$prefix/${file.name}"
            if (file.isDirectory) zipDir(zip, file, name, cache) else zip.putFile(name, file)
        }
    }

    companion object {
        const val BACKUP_VERSION = 2

        private const val ENTRY_SNAPSHOT = "backup.json"
        private const val ENTRY_FILES_PREFIX = "files"
        private const val OVERRIDE_FILE = "override.user.json"
        private const val PROFILE_CACHE = "profile-cache"
        private const val RETIRED_OVERRIDES_DIR = "overrides"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun BackupProfile.profileType(): ProfileType? =
            ProfileType.entries.firstOrNull { it.name == type }

        /**
         * 单遍读归档：文件条目落进 staging，backup.json 留在内存（KB 级）并在读完后校验。
         * 任何一步失败都只留下一个待删的 staging，正式目录未被触碰。
         */
        @OptIn(ExperimentalSerializationApi::class)
        internal fun readSnapshotPayload(input: InputStream): BackupSnapshot {
            var snapshot: BackupSnapshot? = null
            ZipInputStream(input.buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == ENTRY_SNAPSHOT) {
                        snapshot = json.decodeFromStream<BackupSnapshot>(zis)
                        break
                    }
                }
            }
            return snapshot ?: throw BackupException("Missing $ENTRY_SNAPSHOT")
        }

        @OptIn(ExperimentalSerializationApi::class)
        internal fun extractToStaging(input: InputStream, staging: File): BackupSnapshot {
            var snapshot: BackupSnapshot? = null
            ZipInputStream(input.buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val name = entry.name
                    if (name == ENTRY_SNAPSHOT) {
                        if (snapshot != null) throw BackupException("Duplicate $ENTRY_SNAPSHOT")
                        snapshot = json.decodeFromStream<BackupSnapshot>(zis)
                        continue
                    }
                    if (!name.startsWith("$ENTRY_FILES_PREFIX/") || name == "$ENTRY_FILES_PREFIX/") continue
                    val relative = name.removePrefix("$ENTRY_FILES_PREFIX/").removeSuffix("/")
                    val parts = relative.split('/')
                    if (parts.any { it.isEmpty() || it == "." || it == ".." }) throw BackupException("Invalid entry: $name")
                    val directory = parts.first()
                    if (name.startsWith("$ENTRY_FILES_PREFIX/$RETIRED_OVERRIDES_DIR/")) continue
                    if (directory !in RESTORE_TARGETS) throw BackupException("Unknown backup entry: $name")
                    if (entry.isDirectory) continue
                    when (directory) {
                        OVERRIDE_FILE -> if (parts.size != 1) throw BackupException("Invalid override file: $name")
                        else -> if (parts.size < 3 || !PROFILE_UUID.matches(parts[1])) throw BackupException("Invalid profile path: $name")
                    }
                    if (parts.any { it in ProfileFileOps.GEODATA_FILES }) continue
                    if (directory == PROFILE_CACHE && parts.any(::transientCacheEntry)) continue
                    val target = File(staging, relative)
                    Files.createDirectories(target.parentFile!!.toPath())
                    if (!target.createNewFile()) throw BackupException("Duplicate entry: $name")
                    target.outputStream().use { zis.copyTo(it) }
                }
            }
            val manifest = snapshot ?: throw BackupException("$ENTRY_SNAPSHOT not found in archive")
            validateProfileFiles(manifest, staging)
            return manifest
        }

        private fun validateProfileFiles(manifest: BackupSnapshot, root: File) {
            val canonicalRoot = root.canonicalFile
            val importedIds = HashSet<String>(manifest.imported.size)
            for (profile in manifest.imported) {
                validateProfileId(profile.uuid)
                if (profile.profileType() == null) continue
                val config = requireProfileConfig(canonicalRoot, "imported/${profile.uuid}/config.yaml")
                if (config.length() == 0L) throw BackupException("Empty imported configuration: $config")
                ProfileRevision.readRevisionId(config.parentFile!!)
                importedIds += profile.uuid
            }
            for (profile in manifest.pending) {
                validateProfileId(profile.uuid)
                // 编辑已有订阅时，草稿可复用 imported 的配置；链接草稿可重新下载。
                if (profile.type == ProfileType.File.name && profile.uuid !in importedIds) {
                    requireProfileConfig(canonicalRoot, "pending/${profile.uuid}/config.yaml")
                }
            }
        }

        private fun validateProfileId(uuid: String) {
            if (!PROFILE_UUID.matches(uuid)) throw BackupException("Invalid profile ID: $uuid")
        }

        private fun requireProfileConfig(root: File, relative: String): File {
            val config = File(root, relative)
            if (config.canonicalFile != config || !config.isFile) {
                throw BackupException("Missing or inaccessible configuration: $config")
            }
            return config
        }

        internal fun portableStringPrefs(prefs: Map<String, Any?>): Map<String, String> = buildMap {
            for ((key, value) in prefs) if (key in STRING_PREFS && value is String) put(key, value)
            // 恢复只覆盖归档中存在的键；新归档须显式记录缺省值。
            for ((key, default) in TAILSCALE_PREF_DEFAULTS) if (key !in this) put(key, default)
        }

        private fun transientCacheEntry(name: String) = name == ".mishka" || name.startsWith(".prepare-")

        private val RESTORE_TARGETS = listOf("imported", "pending", PROFILE_CACHE, OVERRIDE_FILE)
        private val PROFILE_UUID = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        // 备份范围类别：订阅/配置、节点选择记录、全局偏好（含 Tailscale 组网设置）
        internal const val CATEGORY_PROFILES = "profiles"
        internal const val CATEGORY_SELECTIONS = "selections"
        internal const val CATEGORY_PREFS = "prefs"
        internal val ALL_CATEGORIES = setOf(CATEGORY_PROFILES, CATEGORY_SELECTIONS, CATEGORY_PREFS)

        // 只备份可跨设备恢复的偏好；允许列表同时限定键和值类型。
        private val SET_PREFS = setOf(
            StorageKeys.WIFI_POLICY_SSIDS,
            StorageKeys.APP_PROXY_PACKAGES,
        )
        private val TAILSCALE_PREF_DEFAULTS = mapOf(
            StorageKeys.TAILSCALE_FEATURE_ENABLED to "false",
            StorageKeys.TAILSCALE_ENABLED to "false",
            StorageKeys.TAILSCALE_ONLY to "false",
            StorageKeys.TAILSCALE_HOSTNAME to "",
            StorageKeys.TAILSCALE_CONTROL_URL to "",
            StorageKeys.TAILSCALE_ACCEPT_ROUTES to "true",
            StorageKeys.TAILSCALE_EXIT_NODE to "",
            StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN to "false",
            StorageKeys.TAILSCALE_UDP to "true",
            StorageKeys.TAILSCALE_ROUTES to "",
            StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX to "ts.net",
        )
        private val STRING_PREFS = setOf(
            StorageKeys.ACTIVE_PROFILE_UUID, StorageKeys.ACTIVE_PROFILE_NAME,
            // 订阅的手动排序是持久化配置，换机恢复后不能退回默认顺序
            StorageKeys.SUBSCRIPTION_ORDER,
            StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY,
            StorageKeys.RESTART_AFTER_PROFILE_UPDATE, StorageKeys.WIFI_POLICY_ENABLED,
            StorageKeys.WIFI_POLICY_ACTION, StorageKeys.WIFI_POLICY_NOTIFY_SWITCH,
            StorageKeys.WIFI_POLICY_HIDE_MONITOR_NOTIFICATION, StorageKeys.VPN_BYPASS_PRIVATE_NETWORK,
            StorageKeys.VPN_ALLOW_BYPASS, StorageKeys.VPN_DNS_HIJACKING, StorageKeys.VPN_SYSTEM_PROXY,
            StorageKeys.VPN_ALLOW_IPV6,
            StorageKeys.EXTERNAL_CONTROL_ALLOWED, StorageKeys.APP_FUNCTIONS_ENABLED,
            StorageKeys.APP_PROXY_MODE,
            StorageKeys.PROXY_NODE_SORT_OPTION, StorageKeys.PROXY_GROUP_SHOW_ICONS, StorageKeys.PROXY_NODE_SINGLE_COLUMN,
            // 隐藏不可用节点同为代理显示偏好，换机恢复后不能退回默认展示失败节点
            StorageKeys.PROXY_HIDE_UNREACHABLE,
            StorageKeys.DARK_MODE, StorageKeys.THEME_PURE_BLACK, StorageKeys.THEME_MONET, StorageKeys.THEME_PALETTE_STYLE,
            StorageKeys.THEME_COLOR_SPEC, StorageKeys.THEME_ACCENT_COLOR, StorageKeys.THEME_BLUR, StorageKeys.THEME_BLUR_STYLE,
            StorageKeys.THEME_FLOATING_BOTTOM_BAR_STYLE, StorageKeys.THEME_PAGER_GESTURE_MODE,
            StorageKeys.THEME_DENSITY_SCALE, StorageKeys.NAV_RAIL_EXPANDED, StorageKeys.DYNAMIC_NOTIFICATION,
            StorageKeys.PREDICTIVE_BACK, StorageKeys.SWIPE_DISMISS, StorageKeys.HIDE_TASK_CARD,
            // 测速偏好
            StorageKeys.SPEEDTEST_URL, StorageKeys.SPEEDTEST_TIMEOUT_MS,
            // 私人 DNS 联动：只备份用户的配置（开关 + 域名），
            // 不备份 PRIVATE_DNS_LINK_ACTIVE / SAVED_MODE / SAVED_SPECIFIER 这类运行时状态，
            // 它们描述的是「本机此刻把系统 DNS 改成了什么」，跨设备恢复会写坏新机的系统设置
            StorageKeys.PRIVATE_DNS_LINK_ENABLED, StorageKeys.PRIVATE_DNS_LINK_HOST,
        ) + TAILSCALE_PREF_DEFAULTS.keys
    }
}
