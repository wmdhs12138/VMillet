package io.github.wmdhs12138.millet.ipc

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import io.github.wmdhs12138.millet.core.AppFreezeDiagnosisCodec
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.DozeDiagnostics
import io.github.wmdhs12138.millet.core.FreezeStatsCodec
import io.github.wmdhs12138.millet.core.HookInstallRegistry
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.ModernBridge
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.PrefsKeys
import io.github.wmdhs12138.millet.core.RomCapabilities
import io.github.wmdhs12138.millet.core.StatsWindow
import io.github.wmdhs12138.millet.core.VivoCloudListCodec
import io.github.wmdhs12138.millet.core.VivoFreezerCorePolicy
import io.github.wmdhs12138.millet.system.AppFreezeDiagnoser
import io.github.wmdhs12138.millet.system.BatteryPolicyApplier
import io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks
import io.github.wmdhs12138.millet.system.FreezeStatsRecorder
import io.github.wmdhs12138.millet.system.KernelFreezerDetector
import io.github.wmdhs12138.millet.system.ModuleCleanupManager
import io.github.wmdhs12138.millet.system.ProcessSnapshotProvider
import io.github.wmdhs12138.millet.system.SystemState
import io.github.wmdhs12138.millet.system.VivoPowerPolicyReader
import io.github.wmdhs12138.millet.system.VivoPowerPolicyWriter
import io.github.wmdhs12138.millet.system.VivoCloudRuntimeStore
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 侧跨进程 Binder 服务端实现。
 *
 * 职责：
 * 1. 通过 S1（ActivityManagerService#registerReceiverWithFeature）向 VMillet App 派发本 Binder 句柄。
 * 2. 维护已注册 App 回调 Binder 及 DeathRecipient。
 * 3. 处理配置热更新、实时运行状态、进程快照、墓碑统计与 vivo 冻结诊断等事务。
 */
class SystemBinderService : Binder() {

    init {
        attachInterface(null, VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
        activeService = this
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            return true
        }

        return try {
            when (code) {
                VivoIpcContract.TX_REGISTER_CLIENT -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val callbackBinder = data.readStrongBinder()
                    val clientName = data.readString()
                    registerClient(callbackBinder, clientName)
                    reply?.writeNoException()
                    true
                }

                VivoIpcContract.TX_UNREGISTER_CLIENT -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val clientName = data.readString()
                    unregisterClient(clientName)
                    reply?.writeNoException()
                    true
                }

                VivoIpcContract.TX_REPORT_AUX_HOOK_COVERAGE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val clientName = data.readString().orEmpty()
                    val wire = data.readString().orEmpty()
                    if (!isAuthorizedAuxReporter(clientName)) {
                        Logger.alwaysWarn(
                            "拒绝未授权的辅助 Hook 账本上报: client=$clientName uid=${Binder.getCallingUid()}"
                        )
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    if (wire.isNotEmpty()) {
                        pemHookWire = wire
                    }
                    reply?.writeNoException()
                    reply?.writeInt(1)
                    true
                }

                VivoIpcContract.TX_PING_ALIVE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    reply?.writeNoException()
                    reply?.writeInt(1)
                    true
                }

                VivoIpcContract.TX_NOTIFY_PREF_CHANGED -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (!isAuthorizedModuleCaller()) {
                        Logger.alwaysWarn("拒绝未授权进程调用 TX_NOTIFY_PREF_CHANGED: uid=${Binder.getCallingUid()}")
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    val changedKey = data.readString()
                    if (!changedKey.isNullOrEmpty()) {
                        handlePrefChanged(changedKey)
                    }
                    reply?.writeNoException()
                    true
                }

                VivoIpcContract.TX_CHECK_APP_UPDATE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    checkModuleUpdateTime()
                    reply?.writeNoException()
                    true
                }

                VivoIpcContract.TX_TRIGGER_INIT_CHECK -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    postReloadTask {
                        BroadcastAndDozeHooks.applyStartupSync()
                    }
                    reply?.writeNoException()
                    true
                }

                VivoIpcContract.TX_IS_FREEZER_READY -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    reply?.writeNoException()
                    reply?.writeInt(if (SystemState.isFreezerReady) 1 else 0)
                    true
                }

                VivoIpcContract.TX_GET_RUNTIME_STATUS -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val freezerOk = SystemState.isFreezerReady && SystemState.freezerManager != null
                    val supervisorOk = isFreezeSupervisorAvailable()
                    val dozeOk = SystemState.deviceIdleController != null
                    val frozenUids = SystemState.getFrozenUidsArray()
                    val frameworkApiVersion = ModernBridge.frameworkApiVersion
                    reply?.writeNoException()
                    reply?.writeInt(if (freezerOk) 1 else 0)
                    reply?.writeInt(if (supervisorOk) 1 else 0)
                    reply?.writeInt(if (dozeOk) 1 else 0)
                    reply?.writeIntArray(frozenUids)
                    reply?.writeInt(frameworkApiVersion)
                    reply?.writeString(buildHookCoverage().encode())
                    reply?.writeString(DozeDiagnostics.encode())
                    reply?.writeString(BroadcastAndDozeHooks.describeLiveDoze())
                    true
                }

                VivoIpcContract.TX_THAW_ALL_FROZEN -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (!isAuthorizedModuleCaller()) {
                        Logger.alwaysWarn("拒绝未授权进程调用 TX_THAW_ALL_FROZEN: uid=${Binder.getCallingUid()}")
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    val thawedCount = SystemState.thawAllFrozenUids()
                    reply?.writeNoException()
                    reply?.writeInt(thawedCount)
                    true
                }

                VivoIpcContract.TX_APPLY_BATTERY_POLICY -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (!isAuthorizedModuleCaller()) {
                        Logger.alwaysWarn("拒绝未授权进程调用 TX_APPLY_BATTERY_POLICY: uid=${Binder.getCallingUid()}")
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    val pkg = data.readString()
                    val noRestrict = data.readInt() == 1
                    val applied = if (pkg.isNullOrEmpty()) {
                        false
                    } else {
                        BatteryPolicyApplier.apply(pkg, noRestrict)
                    }
                    reply?.writeNoException()
                    reply?.writeInt(if (applied) 1 else 0)
                    true
                }
                VivoIpcContract.TX_GET_PROCESS_SNAPSHOT -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    // 由 system_server 直接读 /proc 与运行中服务：App 侧不再需要 root shell。
                    reply?.writeNoException()
                    reply?.writeString(ProcessSnapshotProvider.snapshot())
                    true
                }
                VivoIpcContract.TX_GET_KERNEL_FREEZER -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    // /sys/fs/cgroup 与 /proc/<pid>/wchan 在 App 侧被 SELinux 挡住，改由这里判定。
                    val report = KernelFreezerDetector.detectEvidence()
                    reply?.writeNoException()
                    reply?.writeString(report.mode)
                    reply?.writeString(report.evidence)
                    true
                }

                VivoIpcContract.TX_GET_FREEZE_STATS -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val windowName = data.readString()
                    val window = StatsWindow.entries.firstOrNull { it.name == windowName } ?: StatsWindow.TODAY
                    val snapshot = FreezeStatsRecorder.buildSnapshot(window)
                    reply?.writeNoException()
                    reply?.writeString(FreezeStatsCodec.encode(snapshot))
                    true
                }

                VivoIpcContract.TX_RESET_FREEZE_STATS -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (!isAuthorizedModuleCaller()) {
                        Logger.alwaysWarn("拒绝未授权进程调用 TX_RESET_FREEZE_STATS: uid=${Binder.getCallingUid()}")
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    val resetOk = FreezeStatsRecorder.reset()
                    reply?.writeNoException()
                    reply?.writeInt(if (resetOk) 1 else 0)
                    true
                }

                VivoIpcContract.TX_GET_DUAL_APPS -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    reply?.writeNoException()
                    reply?.writeString(SystemState.queryDualAppsSnapshot())
                    true
                }

                VivoIpcContract.TX_QUERY_UID_PACKAGES -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (reply == null || data.dataAvail() < 4) return false
                    val count = data.readInt()
                    if (count !in 0..VivoIpcContract.MAX_UID_PACKAGES_QUERY || data.dataAvail() < count * 4) {
                        return false
                    }
                    val uids = LinkedHashSet<Int>(count)
                    repeat(count) { uids.add(data.readInt()) }
                    val packages = queryUidPackages(uids) ?: return false
                    reply.writeNoException()
                    reply.writeInt(packages.size)
                    for ((uid, members) in packages) {
                        reply.writeInt(uid)
                        reply.writeStringList(members)
                    }
                    true
                }

                VivoIpcContract.TX_CLEANUP_RESIDUE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (!isAuthorizedModuleCaller()) {
                        Logger.alwaysWarn("拒绝未授权进程调用 TX_CLEANUP_RESIDUE: uid=${Binder.getCallingUid()}")
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    val revertCount = data.readInt().coerceIn(0, VivoIpcContract.MAX_CLEANUP_BATTERY_REVERTS)
                    val reverts = LinkedHashMap<String, Boolean>(revertCount)
                    repeat(revertCount) {
                        val pkg = data.readString()
                        val targetNoRestrict = data.readInt() != 0
                        if (!pkg.isNullOrBlank() && AppUidUtils.validPolicyTarget(pkg) && '#' !in pkg) {
                            reverts[pkg] = targetNoRestrict
                        }
                    }
                    val deleteDataDir = if (data.dataAvail() >= 4) data.readInt() != 0 else true
                    val pausePersistence = if (data.dataAvail() >= 4) data.readInt() != 0 else false
                    val report = ModuleCleanupManager.performManualCleanup(
                        context = SystemState.systemContext,
                        batteryReverts = reverts,
                        deleteDataDir = deleteDataDir,
                        pausePersistence = pausePersistence,
                    )
                    reply?.writeNoException()
                    reply?.writeInt(if (report.ok) 1 else 0)
                    reply?.writeInt(report.revertedBatteryCount)
                    reply?.writeInt(report.deletedFilesCount)
                    reply?.writeInt(if (report.dozeReleased) 1 else 0)
                    true
                }

                VivoIpcContract.TX_DIAGNOSE_APP_FREEZE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val uid = data.readInt()
                    val pkg = data.readString().orEmpty()
                    val report = AppFreezeDiagnoser.diagnose(uid, pkg)
                    reply?.writeNoException()
                    reply?.writeString(AppFreezeDiagnosisCodec.encode(report))
                    true
                }

                VivoIpcContract.TX_QUERY_VIVO_POWER_MODE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val pkg = data.readString().orEmpty()
                    val mode = VivoPowerPolicyReader.query(pkg)
                    reply?.writeNoException()
                    reply?.writeInt(mode)
                    true
                }

                VivoIpcContract.TX_SET_VIVO_POWER_MODE -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    if (!isAuthorizedModuleCaller()) {
                        Logger.alwaysWarn(
                            "拒绝未授权进程调用 TX_SET_VIVO_POWER_MODE: uid=${Binder.getCallingUid()}"
                        )
                        reply?.writeException(SecurityException("Unauthorized caller"))
                        return true
                    }
                    val pkg = data.readString().orEmpty()
                    val mode = data.readInt()
                    val ok = VivoPowerPolicyWriter.setMode(pkg, mode)
                    reply?.writeNoException()
                    reply?.writeInt(if (ok) 1 else 0)
                    true
                }

                VivoIpcContract.TX_GET_CLOUD_LISTS -> {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
                    val force = if (data.dataAvail() >= 4) data.readInt() != 0 else false
                    val snapshot = VivoCloudRuntimeStore.snapshot(forceConfigRead = force)
                    reply?.writeNoException()
                    reply?.writeString(VivoCloudListCodec.encode(snapshot))
                    true
                }

                else -> super.onTransact(code, data, reply, flags)
            }
        } catch (t: Throwable) {
            Logger.error("SystemBinderService onTransact(code=$code) failed", t)
            false
        }
    }

    /** vivo FreezeStateSupervisor 是否为当前宿主可用的同步 Binder 解冻监管。 */
    private fun isFreezeSupervisorAvailable(): Boolean = runCatching {
        Class.forName(
            "com.vivo.services.freezer.FreezeStateSupervisor",
            false,
            SystemState.freezerManager?.javaClass?.classLoader ?: SystemState::class.java.classLoader,
        )
    }.isSuccess

    private fun isAuthorizedModuleCaller(): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) return true
        if (AppUidUtils.userIdOf(callingUid) != AppUidUtils.PRIMARY_USER_ID) return false
        val token = Binder.clearCallingIdentity()
        return try {
            val pm = SystemState.systemContext?.packageManager ?: return false
            pm.getPackagesForUid(callingUid)?.contains(PrefsKeys.MODULE_PACKAGE) == true
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun isAuthorizedAuxReporter(clientName: String): Boolean {
        if (clientName != VivoIpcContract.CLIENT_VIVO_PEM) return false
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.ROOT_UID) return true
        val token = Binder.clearCallingIdentity()
        return try {
            val pm = SystemState.systemContext?.packageManager ?: return false
            pm.getPackagesForUid(callingUid)?.contains("com.vivo.pem") == true
        } catch (_: Throwable) {
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun queryUidPackages(uids: Collection<Int>): Map<Int, List<String>>? {
        val token = Binder.clearCallingIdentity()
        return try {
            val manager = SystemState.systemContext?.packageManager ?: return null
            val packages = LinkedHashMap<Int, List<String>>(uids.size)
            for (uid in uids) {
                try {
                    packages[uid] = manager.getPackagesForUid(uid)?.distinct().orEmpty()
                } catch (_: Throwable) {
                    // 缺少该 UID 的映射表示查询失败，不等同于成功的空成员列表。
                }
            }
            packages
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun registerClient(
        callbackBinder: IBinder?,
        clientName: String?,
    ) {
        if (callbackBinder == null || clientName.isNullOrEmpty()) return
        if (clientName != VivoIpcContract.CLIENT_VMILLET_APP &&
            clientName != VivoIpcContract.CLIENT_VIVO_PEM
        ) return

        lateinit var entry: ClientRegistration
        val deathRecipient = IBinder.DeathRecipient {
            invalidateClientEntry(clientName, entry)
        }
        entry = ClientRegistration(callbackBinder, deathRecipient)

        val previous = clientCallbacks.put(clientName, entry)
        if (previous != null) {
            try { previous.binder.unlinkToDeath(previous.deathRecipient, 0) } catch (_: Throwable) {}
        }
        try {
            callbackBinder.linkToDeath(deathRecipient, 0)
        } catch (t: Throwable) {
            invalidateClientEntry(clientName, entry)
            Logger.error("注册 $clientName 的 DeathRecipient 失败", t)
        }
    }

    /** 汇总 system_server 自己的 Hook 覆盖与宿主能力位。 */
    private fun buildHookCoverage(): HookCoverage {
        val wire = HookInstallRegistry.decodeWireFormat(HookInstallRegistry.toWireFormat())
        val installed = HookInstallRegistry.snapshot()
            .filter { it.state == HookInstallRegistry.State.INSTALLED }
            .map { it.id }.toSet()
        val freezerCoreReady = VivoFreezerCorePolicy.isCoreReady(installed)
        val caps = RomCapabilities.capabilityMap(SystemState.freezerManager?.javaClass?.classLoader) + mapOf(
            HookCoverage.CAP_FREEZER_CORE to freezerCoreReady,
            HookCoverage.CAP_DOZE_OBS to installed.containsAll(RomCapabilities.DOZE_OBSERVATION_HOOKS),
        )
        return HookCoverage(
            system = wire,
            pem = HookInstallRegistry.decodeWireFormat(pemHookWire),
            capabilities = caps,
        )
    }

    private fun unregisterClient(clientName: String?) {
        if (clientName.isNullOrEmpty()) return
        if (clientName == VivoIpcContract.CLIENT_VIVO_PEM) pemHookWire = null
        val removed = clientCallbacks.remove(clientName) ?: return
        try { removed.binder.unlinkToDeath(removed.deathRecipient, 0) } catch (_: Throwable) {}
    }

    private fun handlePrefChanged(changedKey: String) {
        sendToClient(VivoIpcContract.CLIENT_VIVO_PEM, changedKey)
        postReloadTask(200L) {
            PrefReader.reloadSystemByKey(changedKey)
        }
    }

    private fun checkModuleUpdateTime() {
        val ctx = SystemState.systemContext ?: return
        try {
            @Suppress("DEPRECATION")
            val pkgInfo = ctx.packageManager.getPackageInfo(PrefsKeys.MODULE_PACKAGE, 0)
            val currentUpdateTime = pkgInfo.lastUpdateTime
            if (SystemState.moduleLastUpdateTime == -1L || SystemState.moduleLastUpdateTime != currentUpdateTime) {
                sendToClient(VivoIpcContract.CLIENT_VMILLET_APP, VivoIpcContract.MSG_IS_UPDATE)
            }
        } catch (t: Throwable) {
            Logger.error("获取 VMillet 更新时间异常", t)
        }
    }

    companion object {
        /** 当前进程里创建出来的服务实例，供热重载跨代搬运注册信息用。 */
        @Volatile
        private var activeService: SystemBinderService? = null

        /** com.vivo.pem 模块回调是否在线（VP1/VP2 已装配并完成握手）。 */
        fun isPemClientConnected(): Boolean =
            clientCallbacks[VivoIpcContract.CLIENT_VIVO_PEM]?.binder?.let { binder ->
                runCatching { binder.isBinderAlive }.getOrDefault(false)
            } == true

        /** 导出已连接的 App 回调，供热重载时跨代传递。 */
        fun exportRegistrationSnapshot(): Array<Any?>? {
            val appCallback = clientCallbacks[VivoIpcContract.CLIENT_VMILLET_APP]?.binder
            val pemCallback = clientCallbacks[VivoIpcContract.CLIENT_VIVO_PEM]?.binder
            if (appCallback == null && pemCallback == null) return null
            return arrayOf(appCallback, pemCallback)
        }

        /** 把上一代导出的 App 回调装回新一代，并通知它重新通过 S1 握手绑定新 Binder。 */
        fun restoreRegistrationSnapshot(snapshot: Array<*>?) {
            if (snapshot == null) return
            val service = activeService ?: return
            val appCallback = snapshot.getOrNull(0) as? IBinder
            val pemCallback = snapshot.getOrNull(1) as? IBinder
            if (appCallback != null &&
                !clientCallbacks.containsKey(VivoIpcContract.CLIENT_VMILLET_APP) &&
                runCatching { appCallback.isBinderAlive }.getOrDefault(false)
            ) {
                service.registerClient(appCallback, VivoIpcContract.CLIENT_VMILLET_APP)
                sendToClient(VivoIpcContract.CLIENT_VMILLET_APP, VivoIpcContract.MSG_REBIND_SYSTEM_BINDER)
            }
            if (pemCallback != null &&
                !clientCallbacks.containsKey(VivoIpcContract.CLIENT_VIVO_PEM) &&
                runCatching { pemCallback.isBinderAlive }.getOrDefault(false)
            ) {
                service.registerClient(pemCallback, VivoIpcContract.CLIENT_VIVO_PEM)
                sendToClient(VivoIpcContract.CLIENT_VIVO_PEM, VivoIpcContract.MSG_REBIND_SYSTEM_BINDER)
            }
        }

        /**
         * 热重载卸载前解除全部客户端 DeathRecipient 绑定、清空频道映射并退出后台线程。
         */
        fun onHotReloading() {
            isShuttingDown = true
            activeService = null
            pemHookWire = null
            binderMap.clear()
            for (key in clientCallbacks.keys.toList()) {
                val removed = clientCallbacks.remove(key) ?: continue
                try { removed.binder.unlinkToDeath(removed.deathRecipient, 0) } catch (_: Throwable) {}
            }
            val thread: HandlerThread?
            synchronized(reloadThreadLock) {
                reloadHandlerInstance?.removeCallbacksAndMessages(null)
                reloadHandlerInstance = null
                thread = reloadThread
                reloadThread = null
            }
            thread?.quitSafely()
        }

        /** 存放 system_server 暴露给外部进程的 Binder 表（由 S1 塞入返回 Intent 的 extras） */
        val binderMap: ConcurrentHashMap<String, IBinder> = ConcurrentHashMap()

        private class ClientRegistration(
            val binder: IBinder,
            val deathRecipient: IBinder.DeathRecipient
        )

        /** 已连接的客户端回调 Binder 表（仅 VMillet App） */
        private val clientCallbacks: ConcurrentHashMap<String, ClientRegistration> = ConcurrentHashMap()

        @Volatile
        private var pemHookWire: String? = null

        private fun invalidateClientEntry(clientName: String, entry: ClientRegistration) {
            if (clientCallbacks.remove(clientName, entry)) {
                if (clientName == VivoIpcContract.CLIENT_VIVO_PEM) pemHookWire = null
                try { entry.binder.unlinkToDeath(entry.deathRecipient, 0) } catch (_: Throwable) {}
            }
        }

        private val reloadThreadLock = Any()

        @Volatile
        private var reloadThread: HandlerThread? = null

        @Volatile
        private var reloadHandlerInstance: Handler? = null

        @Volatile
        private var isShuttingDown: Boolean = false

        private fun ensureReloadHandler(): Handler? {
            if (isShuttingDown) return null
            reloadHandlerInstance?.let { return it }
            synchronized(reloadThreadLock) {
                if (isShuttingDown) return null
                reloadHandlerInstance?.let { return it }
                val thread = HandlerThread("VMillet-PrefReload", Process.THREAD_PRIORITY_BACKGROUND)
                thread.start()
                val handler = Handler(thread.looper)
                reloadThread = thread
                reloadHandlerInstance = handler
                return handler
            }
        }

        private fun postReloadTask(delayMs: Long = 0L, block: () -> Unit) {
            val handler = ensureReloadHandler() ?: return
            if (delayMs > 0L) {
                handler.postDelayed(block, delayMs)
            } else {
                handler.post(block)
            }
        }

        /**
         * 在 system_server 入口注册主服务实例。
         */
        fun registerToChannel(key: String = VivoIpcContract.BINDER_KEY_SYSTEM): SystemBinderService {
            val service = SystemBinderService()
            binderMap[key] = service
            return service
        }

        /**
         * 向指定客户端发送单向回调消息（调用 INativeService#mo498）。
         */
        fun sendToClient(clientName: String, message: String) {
            val entry = clientCallbacks[clientName]
            if (entry == null) {
                Logger.debug("${clientName}未连接(忽略消息: $message)")
                return
            }
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_CLIENT_CALLBACK)
                data.writeString(message)
                entry.binder.transact(VivoIpcContract.TX_ON_CLIENT_MESSAGE, data, null, IBinder.FLAG_ONEWAY)
            } catch (e: RemoteException) {
                invalidateClientEntry(clientName, entry)
                Logger.error("发送消息给客户端[$clientName]出现 RemoteException", e)
            } catch (t: Throwable) {
                Logger.error("发送消息给客户端[$clientName]出现异常", t)
            } finally {
                data.recycle()
            }
        }
    }
}
