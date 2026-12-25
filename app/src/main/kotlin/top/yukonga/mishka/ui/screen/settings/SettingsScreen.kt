package top.yukonga.mishka.ui.screen.settings

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.mishka.BuildConfig
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.BootStartManager
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.service.RootProbe
import top.yukonga.mishka.service.RootTriggerService
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.CardItem
import top.yukonga.mishka.ui.component.GlassDialogTextButton
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.LocalPageBackdrop
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.groupedCardItems
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.navigation.Route
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 0.dp,
    selectedRoute: Route? = null,
    onNavigateVpnSettings: () -> Unit = {},
    onNavigateNetworkSettings: () -> Unit = {},
    onNavigateMetaSettings: () -> Unit = {},
    onNavigateExternalControl: () -> Unit = {},
    onNavigateAutomation: () -> Unit = {},
    onNavigateAppProxy: () -> Unit = {},
    onNavigateAppTrigger: () -> Unit = {},
    onNavigateWifiPolicy: () -> Unit = {},
    onNavigateThemeSettings: () -> Unit = {},
    onNavigateFileManager: () -> Unit = {},
    onNavigateBackup: () -> Unit = {},
    onNavigateAbout: () -> Unit = {},
    bootStartManager: BootStartManager? = null,
    storage: PlatformStorage? = null,
    onHideTaskCardChange: ((Boolean) -> Unit)? = null,
    allowLan: Boolean = false,
    onAllowLanChange: ((Boolean) -> Unit)? = null,
    tailscaleEnabled: Boolean = false,
    onTailscaleEnabledChange: (Boolean) -> Unit = {},
) {
    val scrollBehavior = MiuixScrollBehavior()
    var isAutoStartEnabled by remember {
        mutableStateOf(bootStartManager?.isEnabled() ?: false)
    }
    var isAutoConnectEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.AUTO_CONNECT_ON_LAUNCH, "false") == "true")
    }
    var isDynamicNotificationEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.DYNAMIC_NOTIFICATION, "true") != "false")
    }
    var isUpdateViaProxyEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, "true") != "false")
    }
    var isRestartAfterUpdateEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.RESTART_AFTER_PROFILE_UPDATE, "true") != "false")
    }
    var isHideTaskCardEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.HIDE_TASK_CARD, "false") == "true")
    }
    var isAppTriggerRootEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") == "true")
    }
    // 测速地址与超时：地址留空表示跟随订阅里的组 url
    var speedTestUrl by remember {
        mutableStateOf(storage?.getString(StorageKeys.SPEEDTEST_URL, "").orEmpty())
    }
    var speedTestTimeoutSec by remember {
        mutableStateOf(
            (storage?.getString(StorageKeys.SPEEDTEST_TIMEOUT_MS, "5000")?.toIntOrNull() ?: 5000) / 1000
        )
    }
    // 私人 DNS 联动：开关与地址放在设置首页的「网络」组里，不再藏进二级页面
    var privateDnsLinkEnabled by remember {
        mutableStateOf(storage?.getString(StorageKeys.PRIVATE_DNS_LINK_ENABLED, "false") == "true")
    }
    var privateDnsHost by remember {
        mutableStateOf(storage?.getString(StorageKeys.PRIVATE_DNS_LINK_HOST, "").orEmpty())
    }
    var showPrivateDnsHostDialog by remember { mutableStateOf(false) }
    val privateDnsHostTextState = rememberTextFieldState()
    var showSpeedTestUrlDialog by remember { mutableStateOf(false) }
    val speedTestUrlTextState = rememberTextFieldState()
    var rootChecking by remember { mutableStateOf(false) }
    // 触发名单数量：只算「确实还装着的应用」，名单里已卸载的残留包名不算，
    // 否则这里显示的数字会和名单页里能看到的勾选对不上
    var triggerCount by remember { mutableStateOf(0) }
    val triggerCountScope = rememberCoroutineScope()
    val triggerCountContext = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, storage) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && storage != null) {
                triggerCountScope.launch {
                    triggerCount = withContext(Dispatchers.IO) {
                        readInstalledTriggerCount(triggerCountContext, storage)
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val scope = rememberCoroutineScope()
    val backdrop = rememberBlurBackdrop()
    val blurActive = backdrop != null
    val context = LocalContext.current

    Scaffold(
        modifier = modifier,
        topBar = {
            BlurredBar(backdrop = backdrop, blurActive = blurActive) {
                AdaptiveTopAppBar(
                    title = stringResource(R.string.settings_title),
                    scrollBehavior = scrollBehavior,
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                .horizontalCutoutPadding()
                .semantics { testTagsAsResourceId = true }
                .testTag("settings_list")
                .scrollEndHaptic()
                .overScrollVertical(scrollBehavior)
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding(),
                bottom = bottomPadding,
            ),
        ) {
            item {
                SmallTitle(text = stringResource(R.string.settings_network))
            }
            groupedCardItems(
                keyPrefix = "settings_network",
                items = buildList {
                    // 允许局域网直连放在这里：热点共享要用它，不必为此保留整个覆写菜单
                    add(CardItem("allowLan") {
                        SwitchPreference(
                            title = stringResource(R.string.network_allow_lan),
                            summary = stringResource(R.string.settings_allow_lan_summary),
                            checked = allowLan,
                            onCheckedChange = { onAllowLanChange?.invoke(it) },
                        )
                    })
                    add(CardItem("speedTestUrl") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_speedtest_url),
                            summary = speedTestUrl.ifEmpty {
                                stringResource(R.string.settings_speedtest_url_follow)
                            },
                            onClick = {
                                speedTestUrlTextState.edit { replace(0, length, speedTestUrl) }
                                showSpeedTestUrlDialog = true
                            },
                        )
                    })
                    add(CardItem("speedTestTimeout") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_speedtest_timeout),
                            summary = stringResource(
                                R.string.settings_speedtest_timeout_value,
                                speedTestTimeoutSec,
                            ),
                            onClick = {
                                val next = SPEEDTEST_TIMEOUT_STEPS[
                                    (SPEEDTEST_TIMEOUT_STEPS.indexOf(speedTestTimeoutSec) + 1)
                                        .mod(SPEEDTEST_TIMEOUT_STEPS.size)
                                ]
                                speedTestTimeoutSec = next
                                storage?.putString(
                                    StorageKeys.SPEEDTEST_TIMEOUT_MS,
                                    (next * 1000).toString(),
                                )
                            },
                        )
                    })
                    // Meta / 外部控制器两项仍不出现在列表里：默认值固化在代码中，
                    // 路由与页面本身保留，需要时可直接从 Route 进入
                    add(CardItem("automation") {
                        ArrowPreference(
                            title = stringResource(R.string.automation_title),
                            summary = stringResource(R.string.settings_automation_summary),
                            onClick = onNavigateAutomation,
                            holdDownState = selectedRoute is Route.Automation,
                        )
                    })
                    add(CardItem("appProxy") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_app_proxy),
                            summary = stringResource(R.string.settings_app_proxy_summary),
                            onClick = onNavigateAppProxy,
                            holdDownState = selectedRoute is Route.AppProxy,
                        )
                    })
                    add(CardItem("privateDnsLink") {
                        SwitchPreference(
                            title = stringResource(R.string.network_private_dns_link),
                            summary = stringResource(R.string.network_private_dns_link_summary),
                            checked = privateDnsLinkEnabled,
                            onCheckedChange = { v ->
                                privateDnsLinkEnabled = v
                                storage?.putString(
                                    StorageKeys.PRIVATE_DNS_LINK_ENABLED,
                                    v.toString(),
                                )
                            },
                        )
                    })
                    if (privateDnsLinkEnabled) {
                        add(CardItem("privateDnsHost") {
                            val hostTitle = stringResource(R.string.network_private_dns_link_host)
                            ArrowPreference(
                                title = hostTitle,
                                summary = privateDnsHost.ifBlank {
                                    stringResource(R.string.network_private_dns_link_host_empty)
                                },
                                onClick = {
                                    privateDnsHostTextState.edit { replace(0, length, privateDnsHost) }
                                    showPrivateDnsHostDialog = true
                                },
                            )
                        })
                    }
                    add(CardItem("wifiPolicy") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_wifi_policy),
                            summary = stringResource(R.string.settings_wifi_policy_summary),
                            onClick = onNavigateWifiPolicy,
                            holdDownState = selectedRoute is Route.WifiPolicy,
                        )
                    })
                    add(CardItem("fileManager") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_file_manager),
                            summary = stringResource(R.string.settings_file_manager_summary),
                            onClick = onNavigateFileManager,
                            holdDownState = selectedRoute is Route.FileManager || selectedRoute is Route.FileManagerEditor,
                        )
                    })
                    add(CardItem("backup") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_backup),
                            summary = stringResource(R.string.settings_backup_summary),
                            onClick = onNavigateBackup,
                            holdDownState = selectedRoute is Route.BackupRestore,
                        )
                    })
                },
            )
            item {
                SmallTitle(text = stringResource(R.string.settings_general))
            }
            groupedCardItems(
                keyPrefix = "settings_general",
                outerBottomPadding = 12.dp,
                items = buildList {
                    add(CardItem("tailscale") {
                        SwitchPreference(
                            title = stringResource(R.string.tailscale_settings_title),
                            summary = stringResource(R.string.settings_tailscale_summary),
                            checked = tailscaleEnabled,
                            onCheckedChange = onTailscaleEnabledChange,
                        )
                    })
                    if (onHideTaskCardChange != null) {
                        add(CardItem("hideTaskCard") {
                            SwitchPreference(
                                title = stringResource(R.string.settings_hide_task_card),
                                summary = stringResource(R.string.settings_hide_task_card_summary),
                                checked = isHideTaskCardEnabled,
                                onCheckedChange = { checked ->
                                    storage?.putString(StorageKeys.HIDE_TASK_CARD, if (checked) "true" else "false")
                                    isHideTaskCardEnabled = checked
                                    onHideTaskCardChange(checked)
                                },
                            )
                        })
                    }
                    add(CardItem("dynamicNotification") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_dynamic_notification),
                            summary = stringResource(R.string.settings_dynamic_notification_summary),
                            checked = isDynamicNotificationEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(StorageKeys.DYNAMIC_NOTIFICATION, if (checked) "true" else "false")
                                isDynamicNotificationEnabled = checked
                                ProxyServiceBridge.requestNotificationRefresh()
                            },
                        )
                    })
                    add(CardItem("subscriptionViaProxy") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_subscription_via_proxy),
                            summary = stringResource(R.string.settings_subscription_via_proxy_summary),
                            checked = isUpdateViaProxyEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, if (checked) "true" else "false")
                                isUpdateViaProxyEnabled = checked
                            },
                        )
                    })
                    add(CardItem("restartAfterUpdate") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_restart_after_update),
                            summary = stringResource(R.string.settings_restart_after_update_summary),
                            checked = isRestartAfterUpdateEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(
                                    StorageKeys.RESTART_AFTER_PROFILE_UPDATE,
                                    if (checked) "true" else "false",
                                )
                                isRestartAfterUpdateEnabled = checked
                            },
                        )
                    })
                    add(CardItem("autoConnect") {
                        SwitchPreference(
                            title = stringResource(R.string.settings_auto_connect),
                            summary = stringResource(R.string.settings_auto_connect_summary),
                            checked = isAutoConnectEnabled,
                            onCheckedChange = { checked ->
                                storage?.putString(StorageKeys.AUTO_CONNECT_ON_LAUNCH, if (checked) "true" else "false")
                                isAutoConnectEnabled = checked
                            },
                        )
                    })
                    if (bootStartManager != null) {
                        add(CardItem("autoRestart") {
                            SwitchPreference(
                                title = stringResource(R.string.settings_auto_restart),
                                summary = stringResource(R.string.settings_auto_restart_summary),
                                checked = isAutoStartEnabled,
                                onCheckedChange = { checked ->
                                    bootStartManager.setEnabled(checked)
                                    isAutoStartEnabled = checked
                                },
                            )
                        })
                    }
                    add(CardItem("appTrigger") {
                        // 有 root 时走 RootTriggerService（常驻 root shell 看进程），压根不需要无障碍；
                        // 只有拿不到 root 才回退到无障碍方式，那时才需要用户去系统里开启
                        SwitchPreference(
                            title = stringResource(R.string.settings_app_trigger),
                            summary = stringResource(
                                if (rootChecking) R.string.settings_app_trigger_checking_root
                                else if (isAppTriggerRootEnabled) R.string.settings_app_trigger_summary_root
                                else R.string.settings_app_trigger_summary,
                            ),
                            checked = isAppTriggerRootEnabled,
                            onCheckedChange = { checked ->
                                if (rootChecking) return@SwitchPreference
                                if (!checked) {
                                    storage?.putString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false")
                                    isAppTriggerRootEnabled = false
                                    runCatching {
                                        context.startService(
                                            Intent(context, RootTriggerService::class.java).setAction(RootTriggerService.ACTION_STOP),
                                        )
                                    }
                                } else {
                                    rootChecking = true
                                    scope.launch {
                                        val granted = RootProbe.isAvailable()
                                        rootChecking = false
                                        if (granted) {
                                            storage?.putString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "true")
                                            isAppTriggerRootEnabled = true
                                            runCatching {
                                                ContextCompat.startForegroundService(
                                                    context,
                                                    Intent(context, RootTriggerService::class.java),
                                                )
                                            }
                                        } else {
                                            isAppTriggerRootEnabled = false
                                            Toast.makeText(context, R.string.settings_app_trigger_root_denied, Toast.LENGTH_LONG).show()
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                            }
                                        }
                                    }
                                }
                            },
                        )
                    })
                    if (!isAppTriggerRootEnabled) {
                        add(CardItem("appTriggerAccessibility") {
                            ArrowPreference(
                                title = stringResource(R.string.settings_app_trigger_accessibility),
                                summary = stringResource(R.string.settings_app_trigger_accessibility_summary),
                                onClick = {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }
                                },
                            )
                        })
                    }
                    // 两份名单分开：触发名单决定谁开代理，受代理名单决定谁的流量走代理
                    add(CardItem("appTriggerList") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_app_trigger_list),
                            summary = stringResource(R.string.settings_app_trigger_list_summary, triggerCount),
                            onClick = onNavigateAppTrigger,
                            holdDownState = selectedRoute is Route.AppTrigger,
                        )
                    })
                    add(CardItem("theme") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_theme_title),
                            summary = stringResource(R.string.settings_theme_summary),
                            onClick = onNavigateThemeSettings,
                            holdDownState = selectedRoute is Route.ThemeSettings,
                        )
                    })
                    add(CardItem("about") {
                        ArrowPreference(
                            title = stringResource(R.string.settings_about),
                            summary = "Mishka v${BuildConfig.VERSION_NAME}",
                            onClick = onNavigateAbout,
                            holdDownState = selectedRoute is Route.About,
                        )
                    })
                },
            )
        }
    }

    SpeedTestUrlDialog(
        show = showSpeedTestUrlDialog,
        title = stringResource(R.string.settings_speedtest_url),
        textState = speedTestUrlTextState,
        onDismiss = { showSpeedTestUrlDialog = false },
        onConfirm = { value ->
            val cleaned = value.orEmpty().trim()
            speedTestUrl = cleaned
            storage?.putString(StorageKeys.SPEEDTEST_URL, cleaned)
        },
    )

    SpeedTestUrlDialog(
        show = showPrivateDnsHostDialog,
        title = stringResource(R.string.network_private_dns_link_host),
        textState = privateDnsHostTextState,
        placeholder = "a757696712.6.00p.net",
        onDismiss = { showPrivateDnsHostDialog = false },
        onConfirm = { value ->
            val cleaned = value.orEmpty().trim()
            privateDnsHost = cleaned
            storage?.putString(StorageKeys.PRIVATE_DNS_LINK_HOST, cleaned)
        },
    )
}

// 超时可选项：点一次换一档，不弹键盘；默认 5 秒
private val SPEEDTEST_TIMEOUT_STEPS = listOf(3, 5, 8, 10, 15, 20)

@Composable
private fun SpeedTestUrlDialog(
    show: Boolean,
    title: String,
    textState: TextFieldState,
    placeholder: String = "https://www.gstatic.com/generate_204",
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit,
) {
    GlassDialog(
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = title,
        onDismissRequest = onDismiss,
    ) {
        GlassTextField(
            state = textState,
            modifier = Modifier.fillMaxWidth(),
            label = placeholder,
        )
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 清空 = 跟随订阅
            GlassDialogTextButton(
                text = stringResource(R.string.common_clear),
                modifier = Modifier.weight(1f),
                onClick = {
                    onConfirm("")
                    onDismiss()
                },
            )
            GlassDialogTextButton(
                text = stringResource(R.string.common_confirm),
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
                onClick = {
                    onConfirm(textState.text.toString())
                    onDismiss()
                },
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    MiuixTheme {
        PageBackdropBox {
            SettingsScreen()
        }
    }
}

@Preview(showBackground = true, widthDp = 1280, heightDp = 800)
@Composable
private fun SettingsScreenWidePreview() {
    MiuixTheme {
        PageBackdropBox(modifier = Modifier.fillMaxSize()) {
            Row(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .width(360.dp)
                        .fillMaxHeight(),
                ) {
                    SettingsScreen(selectedRoute = Route.About)
                }
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                ) {
                    AboutScreen(
                        onBack = {},
                        mihomoVersion = "1.19.0",
                        onOpenUrl = {},
                    )
                }
            }
        }
    }
}
