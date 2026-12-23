package top.yukonga.mishka.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.widget.RemoteViews
import top.yukonga.mishka.MainActivity
import top.yukonga.mishka.R
import top.yukonga.mishka.service.NotificationHelper.PROFILE_PROGRESS_ID_BASE
import java.util.concurrent.atomic.AtomicInteger

/**
 * 通知 id 分区（同一 NotificationManager 命名空间，撞号即互相覆盖/取消）：
 * - 1..99      前台服务等固定通知
 * - 100..999   更新结果，环形复用
 * - 0x10000+   per 订阅的更新进度，uuid 低 16 位散列，与上面两段天然不相交
 */
object NotificationHelper {

    // VPN 服务通知
    private const val CHANNEL_VPN = "mishka_vpn"
    const val NOTIFICATION_ID_VPN = 1

    /** 通知快捷动作的 PendingIntent requestCode 基数；动态通知另起一组，避免互相覆盖。 */
    private const val QUICK_ACTION_REQUEST_BASE = 0x2000

    // 配置更新进度通知
    private const val CHANNEL_PROFILE_STATUS = "mishka_profile_status"
    const val NOTIFICATION_ID_PROFILE_WORKER = 2
    private const val PROFILE_PROGRESS_ID_BASE = 0x10000

    // 配置更新结果通知
    private const val CHANNEL_PROFILE_RESULT = "mishka_profile_result"
    private const val RESULT_ID_BASE = 100
    private const val RESULT_ID_RANGE = 900
    private val nextResultId = AtomicInteger(0)

    // Wi-Fi 自动切换内部服务通知与状态切换事件通知
    private const val CHANNEL_WIFI_POLICY_SERVICE = "mishka_wifi_policy_service"
    private const val CHANNEL_WIFI_POLICY_EVENT = "mishka_wifi_policy_event"
    const val NOTIFICATION_ID_WIFI_POLICY = 3

    // 事件通知用固定 id 互相覆盖，只保留最新一条，避免在通知栏堆积历史事件
    private const val NOTIFICATION_ID_WIFI_POLICY_EVENT = 4

    // 按应用自动连接（root 通路）的服务通知与一次性提示
    private const val CHANNEL_APP_TRIGGER = "mishka_app_trigger"
    const val NOTIFICATION_ID_APP_TRIGGER = 5
    private const val NOTIFICATION_ID_APP_TRIGGER_EVENT = 6

    /**
     * 服务状态通知单开一条「低」重要性渠道。原来复用 IMPORTANCE_MIN 的渠道，
     * 小米等 ROM 会把「最低」渠道默认折叠/隐藏，通知就凭空消失了；
     * 渠道建好之后重要性改不了，只能换新 id。
     */
    private const val CHANNEL_APP_TRIGGER_STATUS = "mishka_app_trigger_status"

    /** per 订阅的更新进度通知 id。落在 [PROFILE_PROGRESS_ID_BASE] 之上的独立区间。 */
    fun profileProgressId(uuid: String): Int =
        PROFILE_PROGRESS_ID_BASE + (uuid.hashCode() and 0xFFFF)

    private fun nextResultId(): Int =
        RESULT_ID_BASE + (nextResultId.getAndIncrement() % RESULT_ID_RANGE)

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(
                    CHANNEL_VPN,
                    context.getString(R.string.channel_vpn_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.channel_vpn_desc)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_PROFILE_STATUS,
                    context.getString(R.string.channel_profile_status_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.channel_profile_status_desc)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_PROFILE_RESULT,
                    context.getString(R.string.channel_profile_result_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.channel_profile_result_desc)
                },
                NotificationChannel(
                    CHANNEL_WIFI_POLICY_SERVICE,
                    context.getString(R.string.channel_wifi_policy_service_name),
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = context.getString(R.string.channel_wifi_policy_service_desc)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_WIFI_POLICY_EVENT,
                    context.getString(R.string.channel_wifi_policy_event_name),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = context.getString(R.string.channel_wifi_policy_event_desc)
                },
                NotificationChannel(
                    CHANNEL_APP_TRIGGER,
                    context.getString(R.string.channel_app_trigger_name),
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = context.getString(R.string.channel_app_trigger_desc)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_APP_TRIGGER_STATUS,
                    context.getString(R.string.channel_app_trigger_status_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.channel_app_trigger_status_desc)
                    setShowBadge(false)
                    setSound(null, null)
                },
            )
        )
    }

    // === VPN 通知 ===

    /**
     * 通知栏快捷动作。用 broadcast 而不是拉起 Activity：不需要窗口、不打断当前应用，
     * 也不会触发后台启动 Activity 的限制。
     */
    private fun quickActions(context: Context, requestCodeBase: Int): Array<Notification.Action> {
        fun action(action: String, titleRes: Int, offset: Int): Notification.Action {
            val intent = Intent(context, QuickActionReceiver::class.java).setAction(action)
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCodeBase + offset,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_launcher_foreground),
                context.getString(titleRes),
                pendingIntent,
            ).build()
        }
        return arrayOf(
            action(QuickActionReceiver.ACTION_FASTEST_NODE, R.string.notification_action_fastest_node, 0),
            action(QuickActionReceiver.ACTION_NEXT_SUBSCRIPTION, R.string.notification_action_next_subscription, 1),
        )
    }

    fun buildNotification(context: Context, title: String, content: String): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val actions = quickActions(context, QUICK_ACTION_REQUEST_BASE)
        return Notification.Builder(context, CHANNEL_VPN)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(actions[0])
            .addAction(actions[1])
            .build()
    }

    fun buildLoadingNotification(context: Context): Notification {
        return buildNotification(
            context,
            context.getString(R.string.app_name),
            context.getString(R.string.notification_loading),
        )
    }

    fun buildRunningNotification(context: Context): Notification {
        return buildNotification(
            context,
            context.getString(R.string.notification_running_title),
            context.getString(R.string.notification_running_content)
        )
    }

    fun buildDynamicNotification(
        context: Context,
        profileName: String,
        uploadTotal: String,
        downloadTotal: String,
        uploadSpeed: String,
        downloadSpeed: String,
        triggerApp: String? = null,
    ): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val actions = quickActions(context, QUICK_ACTION_REQUEST_BASE + 2)
        val title = "$profileName • $uploadTotal↑ $downloadTotal↓"
        val content = "$uploadSpeed↑ $downloadSpeed↓"
        val builder = Notification.Builder(context, CHANNEL_VPN)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(actions[0])
            .addAction(actions[1])
        // 有触发应用时换成自定义布局：右下角要写应用名，系统模板里没有能放的位置。
        // 刻意不用 DecoratedCustomViewStyle —— 它会在模板上再加一行头部，通知比别的通知更高；
        // 这里自己画图标，两行文字的行高按系统模板对齐，收起态高度和普通通知一致。
        if (!triggerApp.isNullOrEmpty()) {
            builder.setCustomContentView(
                triggerContentView(context, title, content, triggerApp, expanded = false),
            )
            builder.setCustomBigContentView(
                triggerContentView(context, title, content, triggerApp, expanded = true),
            )
        }
        return builder.build()
    }

    /**
     * 触发应用存在时的通知内容视图。
     *
     * 自定义 [expanded] 视图会把系统模板整块换掉，动作按钮（最快节点 / 下一个订阅）随之消失，
     * 所以在展开态布局里自己画了这两个按钮，点击走和通知动作同一个广播。
     */
    private fun triggerContentView(
        context: Context,
        title: String,
        content: String,
        triggerApp: String,
        expanded: Boolean,
    ): RemoteViews {
        val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val primary = if (night) 0xF2FFFFFF.toInt() else 0xE6000000.toInt()
        val secondary = if (night) 0xB3FFFFFF.toInt() else 0x99000000.toInt()
        val tertiary = if (night) 0x80FFFFFF.toInt() else 0x66000000.toInt()

        val layout = if (expanded) R.layout.notification_vpn_expanded else R.layout.notification_vpn_content
        val iconId = if (expanded) R.id.notification_vpn_icon_big else R.id.notification_vpn_icon
        val titleId = if (expanded) R.id.notification_vpn_title_big else R.id.notification_vpn_title
        val contentId = if (expanded) R.id.notification_vpn_content_big else R.id.notification_vpn_content
        val triggerId = if (expanded) R.id.notification_vpn_trigger_big else R.id.notification_vpn_trigger

        return RemoteViews(context.packageName, layout).apply {
            setTextViewText(titleId, title)
            setTextViewText(contentId, content)
            setTextViewText(triggerId, triggerApp)
            setTextColor(titleId, primary)
            setTextColor(contentId, secondary)
            setTextColor(triggerId, tertiary)
            // 自适应图标直接塞 Icon 有不渲染的情况，先画成位图最稳
            appIconBitmap(context, 24)?.let { setImageViewBitmap(iconId, it) }
            if (expanded) {
                setOnClickPendingIntent(
                    R.id.notification_vpn_action_fastest,
                    quickActionIntent(context, QuickActionReceiver.ACTION_FASTEST_NODE, 0),
                )
                setOnClickPendingIntent(
                    R.id.notification_vpn_action_next,
                    quickActionIntent(context, QuickActionReceiver.ACTION_NEXT_SUBSCRIPTION, 1),
                )
            }
        }
    }

    /** 单个快捷动作的广播：布局里的自绘按钮和系统动作共用同一套接收器。 */
    private fun quickActionIntent(context: Context, action: String, offset: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            QUICK_ACTION_REQUEST_BASE + 2 + offset,
            Intent(context, QuickActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** 把应用图标画成指定 dp 大小的位图，供自定义通知布局使用。 */
    private fun appIconBitmap(context: Context, sizeDp: Int): Bitmap? = runCatching {
        val icon = context.packageManager.getApplicationIcon(context.packageName)
        val size = (sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            icon.setBounds(0, 0, size, size)
            icon.draw(canvas)
        }
    }.getOrNull()

    fun buildWifiPolicyServiceNotification(context: Context): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, NOTIFICATION_ID_WIFI_POLICY, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return Notification.Builder(context, CHANNEL_WIFI_POLICY_SERVICE)
            .setContentTitle(context.getString(R.string.notification_wifi_policy_title))
            .setContentText(context.getString(R.string.notification_wifi_policy_service_content))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    fun notifyWifiPolicyEvent(context: Context, contentResId: Int) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, NOTIFICATION_ID_WIFI_POLICY_EVENT, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(context, CHANNEL_WIFI_POLICY_EVENT)
            .setContentTitle(context.getString(R.string.notification_wifi_policy_title))
            .setContentText(context.getString(contentResId))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()

        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID_WIFI_POLICY_EVENT, notification)
    }

    // === 按应用自动连接（root 通路）===

    fun buildAppTriggerNotification(
        context: Context,
        waitingRoot: Boolean = false,
        detail: String? = null,
    ): Notification {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, NOTIFICATION_ID_APP_TRIGGER, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val base = context.getString(
            if (waitingRoot) R.string.notification_app_trigger_waiting_root
            else R.string.notification_app_trigger_service_content,
        )
        val text = if (detail.isNullOrEmpty()) base else "$base · $detail"

        return Notification.Builder(context, CHANNEL_APP_TRIGGER_STATUS)
            .setContentTitle(context.getString(R.string.notification_app_trigger_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** 缺 VPN 授权时的一次性提示：root 通路没有 Activity，只能靠通知把用户引回应用连一次。 */
    fun notifyAppTriggerNeedsVpn(context: Context) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, NOTIFICATION_ID_APP_TRIGGER_EVENT, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(context, CHANNEL_APP_TRIGGER)
            .setContentTitle(context.getString(R.string.notification_app_trigger_title))
            .setContentText(context.getString(R.string.notification_app_trigger_need_vpn))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .build()

        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID_APP_TRIGGER_EVENT, notification)
    }

    // === 配置更新进度通知 ===

    fun buildProfileWorkerNotification(context: Context): Notification {
        return Notification.Builder(context, CHANNEL_PROFILE_STATUS)
            .setContentTitle(context.getString(R.string.notification_profile_update))
            .setContentText(context.getString(R.string.notification_profile_running))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    fun buildProfileUpdatingNotification(context: Context, name: String): Notification {
        return Notification.Builder(context, CHANNEL_PROFILE_STATUS)
            .setContentTitle(context.getString(R.string.notification_profile_updating))
            .setContentText(name)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setGroup(CHANNEL_PROFILE_STATUS)
            .build()
    }

    // === 配置更新结果通知 ===

    fun notifyProfileUpdateSuccess(context: Context, name: String): Int {
        val id = nextResultId()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(context, CHANNEL_PROFILE_RESULT)
            .setContentTitle(context.getString(R.string.notification_update_success))
            .setContentText(context.getString(R.string.notification_update_success_content, name))
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(CHANNEL_PROFILE_RESULT)
            .build()

        context.getSystemService(NotificationManager::class.java).notify(id, notification)
        return id
    }

    fun notifyProfileUpdateFailed(context: Context, name: String, reason: String): Int {
        val id = nextResultId()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val text = "$name: $reason"
        val notification = Notification.Builder(context, CHANNEL_PROFILE_RESULT)
            .setContentTitle(context.getString(R.string.notification_update_failed))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(CHANNEL_PROFILE_RESULT)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .build()

        context.getSystemService(NotificationManager::class.java).notify(id, notification)
        return id
    }
}
