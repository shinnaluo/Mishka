package top.yukonga.mishka

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.lsposed.hiddenapibypass.HiddenApiBypass
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.data.bridge.MishkaCoreBridge
import top.yukonga.mishka.di.androidAppModule
import top.yukonga.mishka.di.androidPlatformModule
import top.yukonga.mishka.di.dataModule
import top.yukonga.mishka.di.viewModelModule
import top.yukonga.mishka.platform.AppFunctionsController
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.platform.SystemDnsObserver
import top.yukonga.mishka.platform.initToastPlatform
import top.yukonga.mishka.service.NotificationHelper
import top.yukonga.mishka.service.PrivateDnsLinker
import top.yukonga.mishka.service.ProfileFileOps
import top.yukonga.mishka.service.ProfileUpdateScheduler
import top.yukonga.mishka.service.RootTriggerService

class MishkaApplication : Application() {

    // application 级单例：全 app 共享一对 mihomo 客户端，按 ProxyServiceBridge.state 自动 connect/disconnect
    // 消费方（ViewModel / Service）禁止自建 MihomoApiClient/WebSocket，只 collect connectionManager.repository
    // 由 Koin dataModule 提供（内部用 dataModule 的 application 级 CoroutineScope）
    val connectionManager: MihomoConnectionManager by inject()

    // 自动更新闹钟随 imported 表对账，进程一起就接上（后台服务拉起的进程同样需要）
    private val updateScheduler: ProfileUpdateScheduler by inject()
    private val appFunctionsController: AppFunctionsController by inject()
    private val storage: PlatformStorage by inject()
    private val appScope: CoroutineScope by inject()

    override fun onCreate() {
        super.onCreate()
        instance = this
        // The private bound worker has its own Go globals. It must never open Room or start the UI/service graph.
        if (getProcessName() != packageName) return
        startKoin {
            androidContext(this@MishkaApplication)
            modules(dataModule, androidPlatformModule, androidAppModule, viewModelModule)
        }
        initToastPlatform(this)
        NotificationHelper.createChannels(this)
        MishkaCoreBridge.init(
            homeDir = ProfileFileOps.getGeodataDir(this).absolutePath,
            userAgent = "ClashMetaForAndroid/${BuildConfig.VERSION_NAME}",
        )
        appScope.launch {
            SystemDnsObserver(this@MishkaApplication).observe().collect { network ->
                try {
                    MishkaCoreBridge.updateSystemDns(network)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to update in-process system DNS", e)
                }
            }
        }
        updateScheduler.start()
        PrivateDnsLinker.start(this, storage, appScope)
        ensureAppTriggerService()
        appFunctionsController.syncEnabledState()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val prefs = getSharedPreferences("mishka_prefs", MODE_PRIVATE)
            val enable = prefs.getString("predictive_back", "false") == "true"
            HiddenApiBypass.addHiddenApiExemptions("Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback")
            setEnableOnBackInvokedCallback(applicationInfo, enable)
        }
    }

    /**
     * 按应用自动连接（root 通路）的自愈：功能开着但服务被系统清掉、或升级后没被拉起来时，
     * 应用进程一启动就把它补上。已经是前台运行时再发一次 intent 只是多一次 onStartCommand，无副作用。
     */
    fun ensureAppTriggerService() {
        val enabled = runCatching {
            PlatformStorage(this).getString(StorageKeys.APP_TRIGGER_ROOT_ENABLED, "false") == "true"
        }.getOrDefault(false)
        if (!enabled) return
        runCatching {
            startForegroundService(Intent(this, RootTriggerService::class.java))
        }.onFailure { Log.w(TAG, "ensureAppTriggerService failed: ${it.javaClass.simpleName}") }
    }

    companion object {
        private const val TAG = "MishkaApplication"

        lateinit var instance: MishkaApplication
            private set

        fun setEnableOnBackInvokedCallback(appInfo: ApplicationInfo, enable: Boolean) {
            val _ = runCatching {
                val method = ApplicationInfo::class.java.getDeclaredMethod(
                    "setEnableOnBackInvokedCallback",
                    Boolean::class.javaPrimitiveType,
                )
                method.isAccessible = true
                method.invoke(appInfo, enable)
            }
        }
    }
}
