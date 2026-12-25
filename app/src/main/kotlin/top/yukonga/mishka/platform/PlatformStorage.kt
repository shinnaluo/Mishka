package top.yukonga.mishka.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object StorageKeys {
    // 服务状态
    const val SERVICE_WAS_RUNNING = "service_was_running"

    // 打开应用时自动连接。与开机自启（BootStartManager 的组件位）相互独立：后者只在关机前
    // 代理在运行时恢复，这个不看上次状态，只要有可用订阅就启动
    const val AUTO_CONNECT_ON_LAUNCH = "auto_connect_on_launch"

    // 订阅
    const val ACTIVE_PROFILE_UUID = "active_profile_uuid"
    const val ACTIVE_PROFILE_NAME = "active_profile_name"
    const val SUBSCRIPTION_UPDATE_VIA_PROXY = "subscription_update_via_proxy"

    /** 订阅自定义排序（逗号分隔的 uuid）与「按序自动切换」开关。 */
    const val SUBSCRIPTION_ORDER = "subscription_order"
    const val SUBSCRIPTION_AUTO_FAILOVER = "subscription_auto_failover"

    // 更新 active 订阅后自动重启代理，默认开；理由见 ProxyServiceController.restartAfterProfileUpdate
    const val RESTART_AFTER_PROFILE_UPDATE = "restart_after_profile_update"

    // Wi-Fi 自动切换
    const val WIFI_POLICY_ENABLED = "wifi_policy_enabled"
    const val WIFI_POLICY_SSIDS = "wifi_policy_ssids"
    const val WIFI_POLICY_ACTION = "wifi_policy_action"
    const val WIFI_POLICY_MATCHED = "wifi_policy_matched"
    const val WIFI_POLICY_MATCHED_ACTION = "wifi_policy_matched_action"
    const val WIFI_POLICY_PENDING_RESTART = "wifi_policy_pending_restart"
    const val WIFI_POLICY_RUNTIME_MODE = "wifi_policy_runtime_mode"
    const val WIFI_POLICY_NOTIFY_SWITCH = "wifi_policy_notify_switch"
    const val WIFI_POLICY_HIDE_MONITOR_NOTIFICATION = "wifi_policy_hide_monitor_notification"

    // VPN 设置
    const val VPN_BYPASS_PRIVATE_NETWORK = "vpn_bypass_private_network"
    const val VPN_ALLOW_BYPASS = "vpn_allow_bypass"
    const val VPN_DNS_HIJACKING = "vpn_dns_hijacking"
    const val VPN_SYSTEM_PROXY = "vpn_system_proxy"
    const val VPN_ALLOW_IPV6 = "vpn_allow_ipv6"

    const val TAILSCALE_FEATURE_ENABLED = "tailscale_feature_enabled"
    const val TAILSCALE_ENABLED = "tailscale_enabled"
    const val TAILSCALE_ONLY = "tailscale_only"
    const val TAILSCALE_AUTH_KEY = "tailscale_auth_key"
    const val TAILSCALE_HOSTNAME = "tailscale_hostname"
    const val TAILSCALE_CONTROL_URL = "tailscale_control_url"
    const val TAILSCALE_ACCEPT_ROUTES = "tailscale_accept_routes"
    const val TAILSCALE_EXIT_NODE = "tailscale_exit_node"
    const val TAILSCALE_EXIT_NODE_ALLOW_LAN = "tailscale_exit_node_allow_lan"
    const val TAILSCALE_UDP = "tailscale_udp"
    const val TAILSCALE_ROUTES = "tailscale_routes"
    const val TAILSCALE_MAGIC_DNS_SUFFIX = "tailscale_magic_dns_suffix"

    // 外部应用能否通过 intent 控制代理，默认关。四个导出 action 没有调用方校验，任何应用都能发；
    // 磁贴由系统绑定、内部跳板走应用内调用，两者都不经过此开关
    const val EXTERNAL_CONTROL_ALLOWED = "external_control_allowed"

    // Android 16+ AppFunctions 开关，默认关。开启后同步系统索引并允许受系统授权的 AI 助手调用
    const val APP_FUNCTIONS_ENABLED = "app_functions_enabled"

    // 分应用代理
    const val APP_PROXY_MODE = "app_proxy_mode"
    const val APP_PROXY_PACKAGES = "app_proxy_packages"

    // 按应用自动连接是否走 root 通路。true 时由 RootTriggerService 常驻监听进程，
    // 无障碍服务退居备用（无 root 时才需要用户去系统里开启）
    const val APP_TRIGGER_ROOT_ENABLED = "app_trigger_root_enabled"

    // 触发自动连接的名单，与「分应用代理」的受代理名单分开：
    // 一个决定「谁来开代理」，一个决定「代理谁的流量」，两者可以完全不同
    const val APP_TRIGGER_PACKAGES = "app_trigger_packages"

    // 老版本把触发名单和受代理名单合成一份，升级后首次启动时按受代理名单补一次，
    // 之后两份各自独立，用户改了哪份就是哪份
    const val APP_TRIGGER_MIGRATED = "app_trigger_migrated"

    // 当前这个代理会话是不是由「按应用自动连接」拉起来的。必须落盘：
    // 服务被系统回收后 START_STICKY 重建时内存状态全丢，不落盘就再也不会去关它
    const val APP_TRIGGER_OWNED = "app_trigger_owned"

    // 用户手动断开过的标记：只要名单应用还在跑就不要再自动拉起，
    // 等名单应用全部退出、或用户重新打开某个名单应用时才清掉
    const val APP_TRIGGER_USER_STOP = "app_trigger_user_stop"

    // 上一次自动起停的耗时摘要（形如「开 检测 0.3s 起核 2.1s · 关 1.4s」），
    // 写到设置页里给用户看：连上之后状态通知会被收掉，光靠通知看不到这些数字
    const val APP_TRIGGER_LAST_COST = "app_trigger_last_cost"

    // 最近一拍仍被判「在用」的进程与它们的 oom_score_adj。
    // 自动关闭不生效时，这串数字能直接说明是哪个应用在后台撑住了判定
    const val APP_TRIGGER_LAST_ALIVE = "app_trigger_last_alive"

    // 关闭判定：false = 名单应用进程全部消失才关（默认）；true = 只要不再处于前台就关。
    // 后者用于「后台常驻服务一直撑着进程」导致始终不关的情况
    const val APP_TRIGGER_VISIBLE_ONLY = "app_trigger_visible_only"

    // 离开名单应用后等多少秒自动关闭（0 = 只在进程全部退出时关）。
    // 进程是否存活区分不出「前台服务撑着的后台进程」，所以关闭主要靠这条倒计时
    const val APP_TRIGGER_CLOSE_DELAY_SEC = "app_trigger_close_delay_sec"

    // 最近若干拍子的判定摘要（滚动覆盖），自动起停不生效时用来定位卡在哪一步
    const val APP_TRIGGER_DIAG_LOG = "app_trigger_diag_log"

    // 代理页设置
    const val PROXY_NODE_SORT_OPTION = "proxy_node_sort_option"
    const val PROXY_GROUP_SHOW_ICONS = "proxy_group_show_icons"

    // 节点单列显示，默认 false（每行 2 个）
    const val PROXY_NODE_SINGLE_COLUMN = "proxy_node_single_column"

    // 测速地址（空串 = 用组内自带 url，没有则用 gstatic generate_204）
    const val SPEEDTEST_URL = "speedtest_url"

    // 测速超时毫秒，默认 5000
    const val SPEEDTEST_TIMEOUT_MS = "speedtest_timeout_ms"

    // 通用设置
    const val DARK_MODE = "dark_mode"
    const val THEME_PURE_BLACK = "theme_pure_black"
    const val THEME_MONET = "theme_monet"
    const val THEME_PALETTE_STYLE = "theme_palette_style"
    const val THEME_COLOR_SPEC = "theme_color_spec"
    const val THEME_ACCENT_COLOR = "theme_accent_color"
    const val THEME_BLUR = "theme_blur"
    const val THEME_BLUR_STYLE = "theme_blur_style"
    const val THEME_FLOATING_BOTTOM_BAR_STYLE = "theme_floating_bottom_bar_style"
    const val THEME_PAGER_GESTURE_MODE = "theme_pager_gesture_mode"
    const val THEME_DENSITY_SCALE = "theme_density_scale"
    const val NAV_RAIL_EXPANDED = "nav_rail_expanded"
    const val DYNAMIC_NOTIFICATION = "dynamic_notification"
    const val PREDICTIVE_BACK = "predictive_back"

    // 横移返回手势，默认启用；由 AppNavigation 持有状态实时生效，这里只作持久化
    const val SWIPE_DISMISS = "swipe_dismiss"
    const val HIDE_TASK_CARD = "hide_task_card"

    // WebDAV 备份
    // 私人 DNS 联动：代理运行时关掉系统私人 DNS，断开后按配置恢复
    const val PRIVATE_DNS_LINK_ENABLED = "private_dns_link_enabled"
    const val PRIVATE_DNS_LINK_HOST = "private_dns_link_host"
    const val PRIVATE_DNS_LINK_ACTIVE = "private_dns_link_active"
    const val PRIVATE_DNS_LINK_SAVED_MODE = "private_dns_link_saved_mode"
    const val PRIVATE_DNS_LINK_SAVED_SPECIFIER = "private_dns_link_saved_specifier"

    // 自动关闭的落地状态：关闭保险靠这三个键判断「关闭是否真的发生了」
    const val APP_TRIGGER_CLOSE_WANTED = "app_trigger_close_wanted"
    const val APP_TRIGGER_SESSION_UP = "app_trigger_session_up"
    const val APP_TRIGGER_LAST_TICK_AT = "app_trigger_last_tick_at"

    const val WEBDAV_URL = "webdav_url"
    const val WEBDAV_USERNAME = "webdav_username"
    const val WEBDAV_PASSWORD = "webdav_password"
}

class PlatformStorage(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("mishka_prefs", Context.MODE_PRIVATE)

    fun getString(key: String, default: String): String =
        prefs.getString(key, default) ?: default

    fun putString(key: String, value: String) {
        prefs.edit { putString(key, value) }
    }

    internal fun clearTailscaleSignIn(): Boolean = prefs.edit()
        .putString(StorageKeys.TAILSCALE_ENABLED, "false")
        .remove(StorageKeys.TAILSCALE_AUTH_KEY)
        .commit()

    fun getStringSet(key: String, default: Set<String>): Set<String> =
        prefs.getStringSet(key, default) ?: default

    fun putStringSet(key: String, value: Set<String>) {
        prefs.edit { putStringSet(key, value) }
    }

    /** 全量导出（WebDAV 备份用）；Mishka 只写 String / Set<String> 两种类型。 */
    fun dumpAll(): Map<String, Any?> = prefs.all
}
