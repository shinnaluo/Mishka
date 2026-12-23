package top.yukonga.mishka.ui.screen.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.mishka.BuildConfig
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.StorageKeys
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.BackNavigationIcon
import top.yukonga.mishka.ui.component.CardItem
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.groupedCardItems
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.platform.AppIcon
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 触发名单选择页：这里选出来的应用决定「谁启动时自动开代理」，
 * 和分应用代理页的受代理名单互不影响。两项都选同一个应用是常态，但不必相同。
 */
@Composable
fun AppTriggerScreen(
    storage: PlatformStorage,
    onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()

    var apps by remember { mutableStateOf<List<TriggerApp>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var showSystemApps by remember { mutableStateOf(false) }
    // 关闭倒计时：0 表示退回「进程全部退出才关」
    var closeDelay by remember {
        mutableStateOf(
            storage.getString(StorageKeys.APP_TRIGGER_CLOSE_DELAY_SEC, "30")?.toIntOrNull() ?: 30,
        )
    }
    var selected by remember {
        mutableStateOf(storage.getStringSet(StorageKeys.APP_TRIGGER_PACKAGES, emptySet()))
    }
    // 上一次自动起停的耗时，直接读监听服务写下的摘要
    val lastCost = remember(storage) {
        storage.getString(StorageKeys.APP_TRIGGER_LAST_COST, "").orEmpty()
    }
    // 最近一拍被判「还在用」的进程：关闭不生效时，这行直接指出是谁撑住了判定
    val aliveNow = remember(storage) {
        storage.getString(StorageKeys.APP_TRIGGER_LAST_ALIVE, "").orEmpty()
    }

    LaunchedEffect(Unit) {
        // 枚举失败也要让页面正常显示（列表为空即可），不能把整个应用带走
        apps = runCatching {
            withContext(Dispatchers.IO) {
                val pm = context.packageManager
                val self = context.packageName
                pm.getInstalledApplications(0)
                    .asSequence()
                    .filter { it.packageName != self }
                    .map {
                        TriggerApp(
                            packageName = it.packageName,
                            appName = runCatching { pm.getApplicationLabel(it).toString() }
                                .getOrDefault(it.packageName),
                            isSystemApp = it.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                        )
                    }
                    .sortedBy { it.appName.lowercase() }
                    .toList()
            }
        }.getOrDefault(emptyList())
        isLoading = false
        // 名单里可能残留已卸载应用的包名（老版本从受代理名单迁移过来的还带过重复项），
        // 这些条目在页面上根本显示不出来，会让「已选 N 个」和实际勾选对不上，顺手清掉
        val installed = apps.mapTo(HashSet()) { it.packageName }
        val cleaned = storage.getStringSet(StorageKeys.APP_TRIGGER_PACKAGES, emptySet())
            .map { it.trim() }
            .filter { it.isNotEmpty() && it in installed }
            .toSet()
        if (cleaned != selected) {
            selected = cleaned
            storage.putStringSet(StorageKeys.APP_TRIGGER_PACKAGES, cleaned)
        }
    }

    fun toggle(packageName: String) {
        val next = if (packageName in selected) selected - packageName else selected + packageName
        selected = next
        storage.putStringSet(StorageKeys.APP_TRIGGER_PACKAGES, next)
    }

    /** 诊断报告：版本/开关/名单规模 + 最近一拍判定 + 决策轨迹，出问题时不用再靠回忆描述 */
    fun buildDiagnostic(): String = buildString {
        appendLine(context.getString(R.string.app_trigger_diag_title))
        appendLine("version: ${BuildConfig.VERSION_NAME}")
        appendLine("time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        val rootEnabled = storage.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") == "true"
        appendLine("root listen: $rootEnabled")
        appendLine("trigger list: ${selected.size}")
        appendLine("close delay: ${if (closeDelay <= 0) "off" else "${closeDelay}s"}")
        appendLine("owned by trigger: ${storage.getString(StorageKeys.APP_TRIGGER_OWNED, "-")}")
        appendLine("user stopped: ${storage.getString(StorageKeys.APP_TRIGGER_USER_STOP, "-")}")
        appendLine("vpn state: ${ProxyServiceBridge.state.value.state}")
        appendLine("last run: ${storage.getString(StorageKeys.APP_TRIGGER_LAST_COST, "-").orEmpty()}")
        appendLine("alive now: ${storage.getString(StorageKeys.APP_TRIGGER_LAST_ALIVE, "-").orEmpty()}")
        appendLine("--- decisions ---")
        append(storage.getString(StorageKeys.APP_TRIGGER_DIAG_LOG, "-").orEmpty())
    }

    fun copyDiagnostic() {
        val text = buildDiagnostic()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            Toast.makeText(context, R.string.app_trigger_diag_failed, Toast.LENGTH_SHORT).show()
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("Mishka", text))
        Toast.makeText(context, R.string.app_trigger_diag_copied, Toast.LENGTH_SHORT).show()
    }

    fun shareDiagnostic() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, buildDiagnostic())
        }
        runCatching {
            context.startActivity(
                Intent.createChooser(intent, context.getString(R.string.app_trigger_diag_share))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            Toast.makeText(context, R.string.app_trigger_diag_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // 已选的排前面，方便回看；其余按名称
    val visible = remember(apps, showSystemApps, selected) {
        apps.filter { showSystemApps || !it.isSystemApp }
            .sortedWith(
                compareByDescending<TriggerApp> { it.packageName in selected }
                    .thenBy { it.appName.lowercase() },
            )
    }

    PageBackdropBox(modifier = Modifier.background(MiuixTheme.colorScheme.surface)) {
        Scaffold(
            topBar = {
                BlurredBar(backdrop = backdrop, blurActive = backdrop != null) {
                    AdaptiveTopAppBar(
                        title = stringResource(R.string.app_trigger_list_title),
                        scrollBehavior = scrollBehavior,
                        navigationIcon = { BackNavigationIcon(onClick = onBack) },
                    )
                }
            },
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .horizontalCutoutPadding()
                    .scrollEndHaptic()
                    .overScrollVertical(scrollBehavior)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(top = innerPadding.calculateTopPadding()),
            ) {
                item(key = "hint") {
                    Text(
                        text = stringResource(R.string.app_trigger_list_hint),
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    )
                }
                if (lastCost.isNotEmpty()) {
                    // 连上之后状态通知会被收掉，耗时数字只有在这里才看得到
                    item(key = "cost") {
                        Text(
                            text = lastCost,
                            fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                        )
                    }
                }
                item(key = "alive") {
                    Text(
                        text = stringResource(
                            R.string.app_trigger_alive_now,
                            aliveNow.ifEmpty { context.getString(R.string.app_trigger_alive_none) },
                        ),
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
                    )
                }
                groupedCardItems(
                    keyPrefix = "app_trigger_options",
                    outerTopPadding = 2.dp,
                    outerBottomPadding = 6.dp,
                    items = listOf(
                        CardItem("show_system") {
                            SwitchPreference(
                                title = stringResource(R.string.app_trigger_list_show_system),
                                summary = stringResource(R.string.app_trigger_list_show_system_summary),
                                checked = showSystemApps,
                                onCheckedChange = { showSystemApps = it },
                            )
                        },
                        CardItem("close_delay") {
                            ArrowPreference(
                                title = stringResource(R.string.app_trigger_close_delay),
                                summary = if (closeDelay <= 0) {
                                    stringResource(R.string.app_trigger_close_delay_off)
                                } else {
                                    stringResource(R.string.app_trigger_close_delay_value, closeDelay)
                                },
                                onClick = {
                                    val next = when {
                                        closeDelay <= 0 -> 10
                                        closeDelay < 30 -> 30
                                        closeDelay < 60 -> 60
                                        closeDelay < 120 -> 120
                                        else -> 0
                                    }
                                    closeDelay = next
                                    storage.putString(
                                        StorageKeys.APP_TRIGGER_CLOSE_DELAY_SEC,
                                        next.toString(),
                                    )
                                },
                                holdDownState = closeDelay > 0,
                            )
                        },
                        CardItem("copy_diag") {
                            ArrowPreference(
                                title = stringResource(R.string.app_trigger_diag_copy),
                                summary = stringResource(R.string.app_trigger_diag_summary),
                                onClick = { copyDiagnostic() },
                            )
                        },
                        CardItem("share_diag") {
                            ArrowPreference(
                                title = stringResource(R.string.app_trigger_diag_share),
                                summary = stringResource(R.string.app_trigger_diag_share_summary),
                                onClick = { shareDiagnostic() },
                            )
                        },
                    ),
                )
                if (isLoading) {
                    item(key = "loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(240.dp),
                            contentAlignment = Alignment.Center,
                        ) { InfiniteProgressIndicator() }
                    }
                } else {
                    item(key = "count") {
                        SmallTitle(text = stringResource(R.string.app_trigger_list_selected, selected.size))
                    }
                    items(items = visible, key = { it.packageName }, contentType = { "app" }) { app ->
                        Card(
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp),
                        ) {
                            BasicComponent(
                                title = app.appName,
                                summary = app.packageName,
                                startAction = {
                                    AppIcon(
                                        packageName = app.packageName,
                                        modifier = Modifier.padding(end = 6.dp),
                                        size = 40.dp,
                                    )
                                },
                                endActions = {
                                    Checkbox(
                                        state = if (app.packageName in selected) ToggleableState.On else ToggleableState.Off,
                                        onClick = { toggle(app.packageName) },
                                    )
                                },
                                onClick = { toggle(app.packageName) },
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

private data class TriggerApp(
    val packageName: String,
    val appName: String,
    val isSystemApp: Boolean,
)

/**
 * 数一遍触发名单里真正还装着的应用，并把已卸载、重复、带空白的残留从存储里清掉。
 * 设置页和名单页共用，保证「已选 N 个」和实际能勾上的条目一致。
 */
internal fun readInstalledTriggerCount(context: Context, storage: PlatformStorage): Int {
    val stored = storage.getStringSet(StorageKeys.APP_TRIGGER_PACKAGES, emptySet())
    if (stored.isEmpty()) return 0
    val pm = context.packageManager
    val kept = stored.asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .filter { runCatching { pm.getApplicationInfo(it, 0) }.isSuccess }
        .toSet()
    if (kept != stored) storage.putStringSet(StorageKeys.APP_TRIGGER_PACKAGES, kept)
    return kept.size
}