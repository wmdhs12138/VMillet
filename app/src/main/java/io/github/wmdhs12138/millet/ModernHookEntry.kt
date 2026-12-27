package io.github.wmdhs12138.millet

import android.app.Application
import android.content.Context
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.wmdhs12138.millet.core.HookInstallRegistry
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.ModernBridge
import io.github.wmdhs12138.millet.core.ModernHookInstaller
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.ipc.VivoIpcContract
import io.github.wmdhs12138.millet.ipc.SystemBinderService
import io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks
import io.github.wmdhs12138.millet.system.FreezeStatsRecorder
import io.github.wmdhs12138.millet.system.ModuleCleanupManager
import io.github.wmdhs12138.millet.system.OomRetentionController
import io.github.wmdhs12138.millet.system.PostFreezeCompactor
import io.github.wmdhs12138.millet.system.SystemHooks
import io.github.wmdhs12138.millet.system.SystemState
import io.github.wmdhs12138.millet.system.VivoFreezeHooks
import io.github.wmdhs12138.millet.system.VivoKeepAliveSync
import io.github.wmdhs12138.millet.system.VivoPemHooks

/**
 * VMillet（VMillet vivo 移植版）Modern LSPosed / LibXposed (API 102) 模块入口。
 *
 * 作用域：
 * - `system`（system_server）：vivo fast_freezer 与 system_server 侧云名单接收点；
 * - `com.vivo.pem`：PEM 的 FreezeApp 在自己的进程内读取 white_list 并决定是否跳过冻结，
 *   需要在 PEM 进程内才能从源头屏蔽这份官方云免冻名单。
 */
class ModernHookEntry : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        loadedProcessName = param.processName
        isSystemServerProcess = param.isSystemServer
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        role = ROLE_SYSTEM_SERVER
        roleClassLoader = param.classLoader
        bootstrapSystemServer(param.classLoader, "API 102")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val pkgName = param.packageName
        if (pkgName == SCOPE_PEM) {
            if (role == null) {
                role = ROLE_PEM
                roleClassLoader = param.classLoader
                bootstrapPem(param.classLoader, "API 102")
            }
        } else if (pkgName == SCOPE_ANDROID || pkgName == SCOPE_SYSTEM) {
            if (role == null && isSystemServerProcess && SystemState.freezerManager == null) {
                role = ROLE_PACKAGE_SYSTEM
                roleClassLoader = param.classLoader
                bootstrapSystemServer(param.classLoader, "API 102 - PackageReady Fallback")
            } else if (role == null && !isSystemServerProcess) {
                role = ROLE_IGNORED
                log(Log.WARN, Logger.TAG, "跳过非 system_server 的 $pkgName 进程，保持空载待命")
            }
        } else {
            if (role == null) {
                role = ROLE_IGNORED
                log(Log.WARN, Logger.TAG, "模块被注入非目标进程 $pkgName，保持空载待命")
            }
        }
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        val savedRole = role
        if (savedRole == ROLE_IGNORED) {
            param.setSavedInstanceState(arrayOf<Any?>(ROLE_IGNORED, null, null, null, null))
            Logger.onHotReloading()
            return true
        }
        val savedLoader = roleClassLoader
        if (savedRole == null || savedLoader == null) {
            Logger.alwaysWarn("VMillet 热重载：缺少上一代装机上下文，放弃本次热重载，请重启设备")
            return false
        }
        if (savedRole == ROLE_PEM) {
            param.setSavedInstanceState(
                arrayOf<Any?>(savedRole, savedLoader, VivoPemHooks.exportContext(), null, null)
            )
            Logger.alwaysWarn("VMillet 热重载：接受重装请求（$savedRole）")
            VivoPemHooks.onHotReloading()
            ModernHookInstaller.clearTrackedHandles()
            Logger.onHotReloading()
            return true
        }
        val carriedSnapshot = runCatching { SystemBinderService.exportRegistrationSnapshot() }.getOrNull()
        val projectedDozePkgs = runCatching { BroadcastAndDozeHooks.snapshotProjectedMessageDozePackages() }.getOrNull()
        val carriedCompactHandle = PostFreezeCompactor.exportHostHandle()
        val carriedKeepAlive = runCatching { VivoKeepAliveSync.exportProjected() }.getOrNull()
        param.setSavedInstanceState(
            arrayOf<Any?>(
                savedRole,
                savedLoader,
                carriedSnapshot,
                projectedDozePkgs,
                carriedCompactHandle,
                carriedKeepAlive,
            )
        )
        Logger.alwaysWarn("VMillet 热重载：接受重装请求（$savedRole）")
        SystemHooks.onHotReloading()
        ModernHookInstaller.clearTrackedHandles()
        Logger.onHotReloading()
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        loadedProcessName = param.processName
        val saved = param.savedInstanceState as? Array<*>
        val savedRole = saved?.getOrNull(0) as? String
        val savedLoader = saved?.getOrNull(1) as? ClassLoader
        val carriedSnapshot = saved?.getOrNull(2) as? Array<*>
        val carriedProjectedDoze = saved?.getOrNull(3) as? Array<*>
        val carriedCompactHandle = saved?.getOrNull(4)
        val carriedKeepAlive = saved?.getOrNull(5) as? Array<*>

        ModernBridge.xposedModule = this
        HookInstallRegistry.clear()

        if (savedRole == ROLE_IGNORED) {
            role = ROLE_IGNORED
            roleClassLoader = null
            for (handle in param.oldHookHandles) {
                try { handle.unhook() } catch (_: Throwable) {}
            }
            return
        }
        if (savedRole == null || savedLoader == null) {
            var removed = 0
            for (handle in param.oldHookHandles) {
                if (runCatching { handle.unhook() }.isSuccess) removed++
            }
            Logger.alwaysWarn("VMillet 热重载：已卸载 $removed 个旧 Hook，但没有可复用的类加载器，需重启设备恢复")
            return
        }

        role = savedRole
        roleClassLoader = savedLoader
        ModernHookInstaller.beginHotReloadSession()
        try {
            if (savedRole == ROLE_PEM) {
                VivoPemHooks.restoreContext(saved?.getOrNull(2) as? Context)
                bootstrapPem(savedLoader, "热重载")
            } else {
                VivoKeepAliveSync.restoreProjected(carriedKeepAlive)
                val servicesReady = SystemState.reacquireFrameworkServices(savedLoader)
                Logger.alwaysWarn(
                    "VMillet 热重载：freezer=${SystemState.freezerManager != null}, " +
                        "doze=${SystemState.deviceIdleController != null}"
                )
                if (!servicesReady) {
                    Logger.alwaysWarn("VMillet 热重载：未能重新获取 vivo FreezerManager，闸门将保持放行，请重启设备")
                }
                BroadcastAndDozeHooks.restoreProjectedMessageDozePackages(carriedProjectedDoze)
                PostFreezeCompactor.restoreHostHandle(carriedCompactHandle)
                bootstrapSystemServer(savedLoader, "热重载")
                val reseeded = try { SystemState.reseedProcessCacheFromAms() } catch (_: Throwable) { 0 }
                if (reseeded > 0) {
                    Logger.alwaysWarn("VMillet 热重载：已回填 $reseeded 个在跑进程缓存")
                }
                try { OomRetentionController.onHotReloaded(PrefReader.systemPrefs) } catch (_: Throwable) {}
                try { SystemBinderService.restoreRegistrationSnapshot(carriedSnapshot) } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            Logger.error("VMillet 热重载重装失败（$savedRole）: ${t.message}", t)
        } finally {
            val staleRemoved = ModernHookInstaller.finishHotReloadSession(param.oldHookHandles)
            Logger.alwaysWarn(
                "VMillet 热重载：按 $savedRole 无空窗重装完成（旧句柄 ${param.oldHookHandles.size} 个，清理过时句柄 $staleRemoved 个）"
            )
        }
    }

    /** system_server 侧装配：Binder 通道 → 配置快照 → 日志轮转 → 全部 Hook。 */
    private fun bootstrapSystemServer(classLoader: ClassLoader, scene: String) {
        ModernBridge.xposedModule = this
        try {
            // 1. 注册 system_server 侧跨进程 Binder 服务端实例
            SystemBinderService.registerToChannel(VivoIpcContract.BINDER_KEY_SYSTEM)

            // 2. 初始化并加载 system_server 侧配置快照，冷启动轮转本地日志文件并恢复墓碑统计
            PrefReader.initSystemPrefs(this)
            Logger.initSystemLogRotation(rotateExisting = scene != "热重载")
            FreezeStatsRecorder.init()

            // 3. 输出装配启动标志日志
            Logger.alwaysWarn("开始 VMillet Modern Hook [$scene]")
            logPrefsSelfCheck("system_server")

            // 4. 安装 system_server 侧全部安装点
            SystemHooks.installAllModern(this, classLoader)

            // 5. 热重载时进程已启动完成，允许立即执行启动期副作用；冷启动等待 boot phase 1000 钩子。
            VivoFreezeHooks.onFrameworkReadyMaybe(alreadyBootCompleted = scene == "热重载")
        } catch (t: Throwable) {
            Logger.error("Modern Hook bootstrapSystemServer Failure [$scene]: ${t.message}", t)
        }
    }

    private fun logPrefsSelfCheck(scene: String) {
        try {
            val prefs = PrefReader.activePrefs()
            Logger.alwaysWarn(
                "配置自检[$scene]: isLog=${prefs.isLog}, simplifyLog=${prefs.simplifyLog}, " +
                    "disableKill=${prefs.disableKill}, disableCharge=${prefs.disableCharge}, " +
                    "freezeStats=${prefs.freezeStats}, enableDoze=${prefs.enableDoze}, " +
                    "messageAppSet=${prefs.messageAppSet.size}, whiteAppSet=${prefs.whiteAppSet.size}, " +
                    "ignoreNetworkWake=${prefs.ignoreNetworkWakeSet.size}"
            )
        } catch (t: Throwable) {
            Logger.error("配置自检失败[$scene]: ${t.message}")
        }
    }

    /** com.vivo.pem 侧装配：配置快照 → PEM 云名单 Hook → 回连 system_server。 */
    private fun bootstrapPem(classLoader: ClassLoader, scene: String) {
        ModernBridge.xposedModule = this
        try {
            PrefReader.initPemPrefs(this)
            Logger.alwaysWarn("开始 VMillet Modern Hook [$scene:pem]")
            logPrefsSelfCheck("pem")
            VivoPemHooks.installAllModern(this, classLoader)
            VivoPemHooks.ensureBinderLinkFromCurrentApplication()
        } catch (t: Throwable) {
            Logger.error("Modern Hook bootstrapPem Failure [$scene]: ${t.message}", t)
        }
    }

    companion object {
        const val SCOPE_ANDROID = "android"
        const val SCOPE_SYSTEM = "system"
        const val SCOPE_PEM = "com.vivo.pem"

        private const val ROLE_SYSTEM_SERVER = "system_server"
        private const val ROLE_PACKAGE_SYSTEM = "package_system"
        private const val ROLE_PEM = "pem"
        private const val ROLE_IGNORED = "ignored"

        @Volatile
        private var role: String? = null

        @Volatile
        private var roleClassLoader: ClassLoader? = null

        @Volatile
        private var loadedProcessName: String? = null

        @Volatile
        private var isSystemServerProcess: Boolean = false

        private fun resolveCurrentProcessName(): String? =
            runCatching { Application.getProcessName() }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
