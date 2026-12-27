package io.github.wmdhs12138.millet.system

import android.content.Context
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import io.github.libxposed.api.XposedInterface
import io.github.wmdhs12138.millet.core.HookMode
import io.github.wmdhs12138.millet.core.HookSpec
import io.github.wmdhs12138.millet.core.HookInstallRegistry
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.ModernHookInstaller
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.PrefsKeys
import io.github.wmdhs12138.millet.core.RomCapabilities
import io.github.wmdhs12138.millet.core.XReflect
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import io.github.wmdhs12138.millet.ipc.VivoIpcContract

/**
 * `com.vivo.pem`（PowerEffectManager）进程内 Hook。
 *
 * PEM 的 `FreezeApp` 在 `/freeze` 组里直接读取 `white_list`，并在自己进程内决定是否跳过冻结，
 * 这部分不会经过 system_server，所以只有同时给 `com.vivo.pem` 作用域才能在源头屏蔽。
 *
 * VP1: `UEPPApplication#onCreate` 捕获 Context 并建立到 system_server 的配置回调通道。
 * VP2: `FreezeApp#onConfigurationChanged` 读取配置后，若 `blockCloudFrozenWhitelist` 开启，
 *      清空内存中的 `white_list`（字段 `a`）；关闭开关后用最近一次配置重新加载。
 */
object VivoPemHooks {

    private const val CLS_UEPP_APPLICATION = "com.vivo.pem.UEPPApplication"
    private const val CLS_FREEZE_APP = "com.ueppp.misc.appstate.FreezeApp"
    private const val CLS_FORCE_STOP_UTILS = "com.ueppp.misc.appstate.ForceStopUtils"
    private const val CLS_DOZE_WHITE_APP = "com.ueppp.misc.doze.DozeWhiteAppPlugin"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var freezeAppInstance: Any? = null

    @Volatile
    private var lastPluginConfig: Any? = null

    @Volatile
    private var registered: Boolean = false

    private var retryCount: Int = 0

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val callbackStub = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(VivoIpcContract.DESCRIPTOR_CLIENT_CALLBACK)
                return true
            }
            if (code == VivoIpcContract.TX_ON_CLIENT_MESSAGE) {
                data.enforceInterface(VivoIpcContract.DESCRIPTOR_CLIENT_CALLBACK)
                val message = data.readString().orEmpty()
                mainHandler.post { handleInboundMessage(message) }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    fun buildSpecs(): List<HookSpec> = listOf(
        buildApplicationOnCreateHook(),
        buildFreezeAppConfigHook(),
        buildForceStopUtilsHook(),
        buildDozeAddWhitelistHook(),
        buildDozeRemoveWhitelistHook(),
    )

    fun installAllModern(xposed: XposedInterface, classLoader: ClassLoader) {
        ModernHookInstaller.installAll(
            xposed,
            classLoader,
            RomCapabilities.filterInstallable(buildSpecs(), classLoader, "vivo PEM 云名单"),
        )
    }

    /** 冷启动时 Application 可能尚未创建，onCreate Hook 会补上这一步。 */
    fun ensureBinderLinkFromCurrentApplication() {
        val ctx = appContext ?: currentApplication()
        if (ctx != null) {
            appContext = ctx.applicationContext ?: ctx
            ensureBinderLink(appContext!!, force = true)
        }
    }

    fun exportContext(): Context? = appContext

    fun restoreContext(context: Context?) {
        if (context != null) {
            appContext = context.applicationContext ?: context
        }
    }

    fun onHotReloading() {
        registered = false
        freezeAppInstance = null
        lastPluginConfig = null
        appContext = null
    }

    private fun buildApplicationOnCreateHook(): HookSpec = HookSpec(
        id = "VP1",
        name = "UEPPApplication#onCreate",
        targetClass = CLS_UEPP_APPLICATION,
        methodName = "onCreate",
        paramTypes = emptyList(),
        mode = HookMode.BEFORE,
        before = { param ->
            val ctx = param.thisObject as? Context ?: return@HookSpec
            appContext = ctx.applicationContext ?: ctx
            ensureBinderLink(appContext!!, force = true)
        },
    )

    private fun buildFreezeAppConfigHook(): HookSpec = HookSpec(
        id = "VP2",
        name = "FreezeApp#onConfigurationChanged",
        targetClass = CLS_FREEZE_APP,
        methodName = "onConfigurationChanged",
        paramTypes = emptyList(),
        paramResolver = { _, clazz ->
            clazz.declaredMethods
                .firstOrNull { it.name == "onConfigurationChanged" && it.parameterCount == 1 }
                ?.parameterTypes
                ?.toList()
        },
        mode = HookMode.AFTER,
        after = { param ->
            val plugin = param.thisObject ?: return@HookSpec
            freezeAppInstance = plugin
            lastPluginConfig = param.args.getOrNull(0)
            val ctx = runCatching { XReflect.getObjectField(plugin, "f") as? Context }.getOrNull()
            if (ctx != null) {
                appContext = ctx.applicationContext ?: ctx
                ensureBinderLink(appContext!!, force = false)
            }
            if (PrefReader.pemPrefs.blockCloudFrozenWhitelist) {
                clearFreezeWhiteList(plugin)
            }
        },
    )

    /**
     * VP3: PEM 的后台强制停止入口。
     *
     * `ForceStopUtils.execute("force_stop", ...)` 会异步构造 uid→包名映射，最终通过
     * `ActivityManager.forceStopPackageAsUser` 绕过 vivo RMS 的 V12 判定。
     * 只拦 `force_stop` 这一后台清理分支；`high_temp_protect` / `pack_mode`
     * （force_stop_with_check）等高热/口袋模式安全清理保持原样。
     */
    private fun buildForceStopUtilsHook(): HookSpec = HookSpec(
        id = "VP3",
        name = "ForceStopUtils#execute",
        targetClass = CLS_FORCE_STOP_UTILS,
        methodName = "execute",
        paramTypes = emptyList(),
        paramResolver = { _, clazz ->
            clazz.declaredMethods
                .firstOrNull {
                    it.name == "execute" &&
                        it.parameterCount == 3 &&
                        it.parameterTypes.getOrNull(0) == String::class.java
                }
                ?.parameterTypes
                ?.toList()
        },
        mode = HookMode.BEFORE,
        before = { param ->
            val action = param.args.getOrNull(0) as? String ?: return@HookSpec
            if (action != "force_stop") return@HookSpec
            if (!PrefReader.pemPrefs.disableKill) return@HookSpec
            // execute 返回 boolean；true 表示本次后台清理事件已经处理完毕。
            param.result = true
            if (PrefReader.pemPrefs.isLog) {
                Logger.alwaysInfo("已拦截 PEM ForceStopUtils force_stop 清理")
            }
        },
    )

    /**
     * VP4: DozeWhiteAppPlugin 把 doze_white 里的应用直接写入 AOSP DeviceIdle 白名单。
     * 云 Doze 屏蔽开关打开时，阻止其直接 addPowerSaveWhitelistApp；
     * 用户手动设置和其他系统路径不受影响。
     */
    private fun buildDozeAddWhitelistHook(): HookSpec = HookSpec(
        id = "VP4",
        name = "DozeWhiteAppPlugin#d",
        targetClass = CLS_DOZE_WHITE_APP,
        methodName = "d",
        paramTypes = listOf(String::class.java),
        mode = HookMode.BEFORE,
        before = {
            if (!PrefReader.pemPrefs.blockAddPowerSaveWhitelistApps) return@HookSpec
            if (PrefReader.pemPrefs.isLog) {
                Logger.alwaysInfo("已拦截 PEM DozeWhiteAppPlugin 添加 AOSP 白名单")
            }
            it.blockSafely()
        },
    )

    /** VP5: DozeWhiteAppPlugin 的静态删除 helper，同样直接调用 removePowerSaveWhitelistApp。 */
    private fun buildDozeRemoveWhitelistHook(): HookSpec = HookSpec(
        id = "VP5",
        name = "DozeWhiteAppPlugin#a",
        targetClass = CLS_DOZE_WHITE_APP,
        methodName = "a",
        paramTypes = listOf(CLS_DOZE_WHITE_APP, String::class.java),
        mode = HookMode.BEFORE,
        before = {
            if (!PrefReader.pemPrefs.blockAddPowerSaveWhitelistApps) return@HookSpec
            if (PrefReader.pemPrefs.isLog) {
                Logger.alwaysInfo("已拦截 PEM DozeWhiteAppPlugin 移除 AOSP 白名单")
            }
            it.blockSafely()
        },
    )

    private fun ensureBinderLink(context: Context, force: Boolean) {
        if (!force && registered) return
        val binder = VivoBinderClient.acquireSystemBinder(context, forceRefresh = force)
        if (binder == null) {
            if (retryCount < 5) {
                retryCount++
                mainHandler.postDelayed(
                    { appContext?.let { ensureBinderLink(it, force = true) } },
                    1_500L * retryCount,
                )
            }
            return
        }
        retryCount = 0
        VivoBinderClient.registerAuxClient(
            binder,
            callbackStub,
            VivoIpcContract.CLIENT_VIVO_PEM,
        )
        runCatching {
            VivoBinderClient.reportAuxHookCoverage(
                binder,
                VivoIpcContract.CLIENT_VIVO_PEM,
                HookInstallRegistry.toWireFormat(),
            )
        }.onFailure { Logger.warn("PEM Hook 覆盖账本上报失败: ${it.javaClass.simpleName}") }
        registered = true
        runCatching { PrefReader.reloadPemByKey("*") }
            .onFailure { Logger.error("PEM 配置快照重载失败", it) }
        applyBlockState()
        Logger.alwaysInfo("PEM 云名单配置回调已连接 system_server")
    }

    private fun handleInboundMessage(message: String) {
        if (message == VivoIpcContract.MSG_REBIND_SYSTEM_BINDER) {
            registered = false
            appContext?.let { ensureBinderLink(it, force = true) }
            return
        }
        runCatching { PrefReader.reloadPemByKey(message) }
            .onFailure { Logger.error("PEM 配置增量重载失败[$message]", it) }
        if (message == PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST || message == "*") {
            applyBlockState()
        }
    }

    private fun applyBlockState() {
        val plugin = freezeAppInstance ?: return
        if (PrefReader.pemPrefs.blockCloudFrozenWhitelist) {
            clearFreezeWhiteList(plugin)
        } else {
            val config = lastPluginConfig ?: return
            runCatching { XReflect.callMethod(plugin, "onConfigurationChanged", config) }
                .onSuccess { Logger.alwaysInfo("已恢复 PEM 云免冻 white_list") }
                .onFailure { Logger.error("恢复 PEM 云免冻 white_list 失败", it) }
        }
    }

    private fun clearFreezeWhiteList(plugin: Any) {
        val list = runCatching {
            XReflect.getObjectField(plugin, "a") as? MutableList<*>
        }.getOrNull() ?: return
        if (list.isEmpty()) return
        val removed = list.size
        runCatching { list.clear() }
            .onSuccess { Logger.alwaysInfo("已屏蔽 PEM 云免冻 white_list: 移除 $removed 项") }
            .onFailure { Logger.error("清空 PEM white_list 失败", it) }
    }

    private fun currentApplication(): Context? = runCatching {
        Class.forName("android.app.ActivityThread")
            .getMethod("currentApplication")
            .invoke(null) as? Context
    }.getOrNull()
}
