package io.github.wmdhs12138.millet.ipc

import android.annotation.SuppressLint
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import io.github.wmdhs12138.millet.core.AppFreezeDiagnosisCodec
import io.github.wmdhs12138.millet.core.AppFreezeDiagnosisReport
import io.github.wmdhs12138.millet.core.FreezeStatsCodec
import io.github.wmdhs12138.millet.core.FreezeStatsSnapshotData
import io.github.wmdhs12138.millet.core.HookInstallRegistry
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.DozeDiagnostics
import io.github.wmdhs12138.millet.core.DozeLiveState
import io.github.wmdhs12138.millet.core.RomCapabilities
import io.github.wmdhs12138.millet.core.StatsWindow
import io.github.wmdhs12138.millet.core.VivoCloudListCodec
import io.github.wmdhs12138.millet.core.VivoCloudLists
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * App 侧访问 system_server 内 [SystemBinderService] 的跨进程 Binder 客户端与粘性广播握手器。
 *
 * 握手原理：
 * 调用 `context.registerReceiver(dummyReceiver, IntentFilter(ACTION_VMILLET_BINDER))` 时，
 * `system_server` 侧的 S1（`ActivityManagerService#registerReceiverWithFeature`）会拦截该请求，
 * 并将 `SystemBinderService` 塞进返回的粘性 `Intent` extras（key = `"system"`）。
 */
object VivoBinderClient {

    /**
     * system_server 实时运行状态快照（供 VMillet 主页实时看板展示）。
     */
    data class RuntimeStatusSnapshot(
        val binderAlive: Boolean = false,
        /** vivo FreezerManager（fast_freezer）是否已就绪且闸门已武装 */
        val freezerReady: Boolean = false,
        /** vivo FreezeStateSupervisor（同步 Binder 自动解冻监管）是否可用 */
        val supervisorReady: Boolean = false,
        /** AOSP DeviceIdleController 句柄是否已捕获 */
        val dozeReady: Boolean = false,
        val frozenUids: List<Int> = emptyList(),
        val frameworkApiVersion: Int = 102,
        /** system_server 侧 Hook 覆盖情况；未上报时为 [HookCoverage.EMPTY] */
        val hookCoverage: HookCoverage = HookCoverage.EMPTY,
        /** 最近一次主动进入深睡的结果；模块未上报时为 null */
        val dozeDiagnostics: DozeDiagnostics.Snapshot? = null,
        /** Doze 状态机此刻的快照（状态 + 阻塞约束）；模块未上报时为 null */
        val liveDoze: DozeLiveState? = null,
    ) {
        /** 已安装 Hook 数；模块未上报时为 -1（界面须显示「未知」而不是 0） */
        val installedHooks: Int get() = if (hookCoverage.hasData) hookCoverage.installedCount else -1

        /** Hook 规格总数；模块未上报时为 -1 */
        val totalHooks: Int get() = if (hookCoverage.hasData) hookCoverage.totalCount else -1
    }

    @Volatile
    private var remoteSystemBinder: IBinder? = null

    @Volatile
    private var appCallbackStub: ClientCallbackStub? = null

    @Volatile
    private var appProcessContext: Context? = null

    /** App 进程侧异步建连互斥锁，避免 onCreate 与首轮状态刷新并发重复握手。 */
    private val appBindLock = Any()

    /** 系统服务 Binder 是否已拿到；未就绪时 [notifyPrefChanged] 会静默丢弃。 */
    val isSystemServiceReady: Boolean get() = remoteSystemBinder != null

    /**
     * Binder 就绪回调。
     *
     * 应用刚启动时 `XposedPrefsBridge` 就会推送配置，那时通常还没绑定系统服务，
     * 通知会静默失败；拿到 Binder 后必须再补一次，Hook 侧才会整表重读。
     */
    @Volatile
    var onSystemBinderReady: (() -> Unit)? = null

    /** 上一次 `queryRuntimeStatus` 的失败摘要，用于抑制重复日志 */
    @Volatile
    private var lastStatusFailure: String? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val _appUpdateNoticeFlow = MutableStateFlow(false)
    val appUpdateNoticeFlow: StateFlow<Boolean> = _appUpdateNoticeFlow.asStateFlow()

    /** App 侧收到版本更新提示时的 UI 回调 */
    @Volatile
    var onAppUpdateNoticeReceived: (() -> Unit)? = null

    fun consumeAppUpdateNotice() {
        _appUpdateNoticeFlow.value = false
    }

    /**
     * 通过注册 `ACTION_VMILLET_BINDER` 广播从 system_server 取回 Binder 句柄。
     */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun acquireSystemBinder(context: Context, forceRefresh: Boolean = false): IBinder? {
        if (!forceRefresh) {
            remoteSystemBinder?.let { existing ->
                if (existing.isBinderAlive) return existing
            }
        }

        return try {
            val dummyReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) = Unit
            }
            // 只订阅本模块自己的动作，避免与其它同样 hook AMS 的模块抢同一条握手广播
            val filter = IntentFilter(VivoIpcContract.ACTION_VMILLET_BINDER)
            val stickyIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(dummyReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(dummyReceiver, filter)
            }
            try {
                context.unregisterReceiver(dummyReceiver)
            } catch (_: Throwable) {
            }

            val bundle = stickyIntent?.extras
            if (bundle == null) {
                Logger.alwaysWarn("acquireSystemBinder: stickyIntent extras 为空 (stickyIntent=$stickyIntent)")
                return null
            }
            val binder = bundle.getBinder(VivoIpcContract.BINDER_KEY_SYSTEM)
            if (binder != null && !isOurSystemBinder(binder)) {
                Logger.alwaysWarn(
                    "acquireSystemBinder: 返回的 Binder 描述符不是本模块（疑似其他模块抢答），已丢弃"
                )
                return null
            }
            if (binder != null) {
                remoteSystemBinder = binder
                Logger.alwaysInfo("App 成功连接系统服务 Binder: $binder")
                runCatching { onSystemBinderReady?.invoke() }
                    .onFailure { Logger.error("onSystemBinderReady 回调失败", it) }
            } else {
                Logger.alwaysWarn("acquireSystemBinder: 未在 bundle 中找到 system binder: ${bundle.keySet()}")
            }
            binder
        } catch (t: Throwable) {
            Logger.error("acquireSystemBinder failed", t)
            null
        }
    }

    /**
     * 校验拿到的 Binder 确实是本模块的 `SystemBinderService`。
     *
     * 设备上可能同时装着其它同样 hook AMS 的模块，它们对外派发的是自己那套事务码；
     * 描述符不一致时直接丢弃，避免后续 transact 抛异常被误判为「未激活」。
     */
    private fun isOurSystemBinder(binder: IBinder): Boolean = try {
        binder.interfaceDescriptor == VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE
    } catch (t: Throwable) {
        Logger.alwaysWarn("acquireSystemBinder: 描述符探测失败 ${t.javaClass.simpleName}")
        false
    }

    /**
     * 在模块 App（UI 进程）启动时建立双向链路并注册客户端回调。
     */
    fun bindFromApp(context: Context): Boolean = synchronized(appBindLock) {
        appProcessContext = context.applicationContext ?: context
        val existing = remoteSystemBinder
        if (existing != null && appCallbackStub != null && pingAlive(existing)) {
            return true
        }
        val binder = acquireSystemBinder(context) ?: return false
        if (!pingAlive(binder)) return false

        val callbackStub = appCallbackStub ?: ClientCallbackStub { message ->
            handleAppInboundMessage(message)
        }.also { appCallbackStub = it }
        registerClient(binder, callbackStub, VivoIpcContract.CLIENT_VMILLET_APP)
        true
    }

    @Volatile
    private var hotReloading: Boolean = false

    /**
     * 热重载卸载前清理所有待执行的重连或回调任务，并屏蔽旧代 Binder 回调，防止旧代 Handler 持有类加载器引用。
     */
    fun cancelPendingRetries() {
        hotReloading = true
        remoteSystemBinder = null
        mainHandler.removeCallbacksAndMessages(null)
    }

    private fun handleAppInboundMessage(message: String) {
        if (message == VivoIpcContract.MSG_REBIND_SYSTEM_BINDER) {
            remoteSystemBinder = null
            val ctx = appProcessContext
            if (ctx != null) {
                Thread({
                    try { bindFromApp(ctx) } catch (_: Throwable) {}
                }, "VMillet-AppRebind").start()
            }
            return
        }
        if (message == VivoIpcContract.MSG_IS_UPDATE) {
            _appUpdateNoticeFlow.value = true
            mainHandler.post { onAppUpdateNoticeReceived?.invoke() }
            return
        }
    }

    // ==================== 事务调用封装 ====================

    fun pingAlive(binder: IBinder? = remoteSystemBinder): Boolean {
        val target = binder ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            target.transact(VivoIpcContract.TX_PING_ALIVE, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** 注册 App 侧回调 Binder。 */
    /**
     * 供非 App 进程（如 com.vivo.pem）注册自己的回调 Binder。
     */
    fun registerAuxClient(
        binder: IBinder,
        callback: IBinder,
        clientName: String,
    ) {
        registerClient(binder, callback, clientName)
    }

    /** 辅助进程上报本进程内 Hook 覆盖账本（事务码 27）。 */
    fun reportAuxHookCoverage(
        binder: IBinder,
        clientName: String,
        wire: String,
    ): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeString(clientName)
            data.writeString(wire)
            if (!binder.transact(VivoIpcContract.TX_REPORT_AUX_HOOK_COVERAGE, data, reply, 0)) {
                return false
            }
            reply.readException()
            reply.dataAvail() >= 4 && reply.readInt() != 0
        } catch (t: Throwable) {
            Logger.error("reportAuxHookCoverage($clientName) failed", t)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun registerClient(
        binder: IBinder,
        callback: IBinder,
        clientName: String,
    ) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeStrongBinder(callback)
            data.writeString(clientName)
            binder.transact(VivoIpcContract.TX_REGISTER_CLIENT, data, null, IBinder.FLAG_ONEWAY)
        } catch (t: Throwable) {
            Logger.error("registerClient($clientName) failed", t)
        } finally {
            data.recycle()
        }
    }

    /**
     * 通知 system_server 某个配置键已发生更新（事务码 4）。
     */
    fun notifyPrefChanged(prefKey: String): Boolean {
        val binder = remoteSystemBinder ?: return false
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeString(prefKey)
            binder.transact(VivoIpcContract.TX_NOTIFY_PREF_CHANGED, data, null, IBinder.FLAG_ONEWAY)
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
        }
    }

    /**
     * 让 system_server 侧的模块直接应用省电策略（事务码 15）。
     *
     * @return true 已应用；false 应用失败；null 表示模块未连接（调用方应回退 Root 方案）
     */
    fun applyBatteryPolicy(packageName: String, noRestrict: Boolean): Boolean? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeString(packageName)
            data.writeInt(if (noRestrict) 1 else 0)
            binder.transact(VivoIpcContract.TX_APPLY_BATTERY_POLICY, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (t: Throwable) {
            Logger.error("applyBatteryPolicy failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 读取 system_server 侧 vivo 冻结器就绪状态（事务码 9）。
     */
    fun isFreezerReady(): Boolean {
        val binder = remoteSystemBinder ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            binder.transact(VivoIpcContract.TX_IS_FREEZER_READY, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (_: Throwable) {
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 读取 system_server 采集的应用进程快照（事务码 14）。
     *
     * system_server 有权限直接读 `/proc/<pid>/…`，所以这条路径不需要 App 起 root shell。
     * @return 快照；未连接或解析失败返回 null，合法空快照与失败分别处理。
     */
    fun queryProcessSnapshot(): io.github.wmdhs12138.millet.core.ProcessSnapshotCodec.Snapshot? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            if (!binder.transact(VivoIpcContract.TX_GET_PROCESS_SNAPSHOT, data, reply, 0)) return null
            reply.readException()
            val payload = reply.readString()
            io.github.wmdhs12138.millet.core.ProcessSnapshotCodec.decodeSnapshot(payload)
        } catch (t: Throwable) {
            Logger.error("queryProcessSnapshot failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 内核冻结器类型（cgroup v2 / v1 / 无）。
     *
     * `/sys/fs/cgroup` 与 `/proc/<pid>/wchan` 在 App 侧读不到，原来只能 root 采样；现在由模块在
     * system_server 里判定后经 Binder 回传。返回 null 表示模块未连接（调用方可退回 root 探测）。
     */
    data class KernelFreezerReport(
        val mode: io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer =
            io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.UNKNOWN,
        val evidence: String = "UNCONFIRMED",
    ) {
        val confirmed: Boolean
            get() = when (mode) {
                io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.CGROUP_V2 ->
                    evidence == "CGROUP_V2_FROZEN" || evidence == "WCHAN_V2"
                io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.CGROUP_V1 ->
                    evidence == "CGROUP_V1_FROZEN" || evidence == "WCHAN_V1"
                else -> false
            }
    }

    fun queryKernelFreezer(): io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer? =
        queryKernelFreezerReport()?.mode

    fun queryKernelFreezerReport(): KernelFreezerReport? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            if (!binder.transact(VivoIpcContract.TX_GET_KERNEL_FREEZER, data, reply, 0)) return null
            reply.readException()
            val mode = when (reply.readString()?.trim()?.uppercase()) {
                "V2" -> io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.CGROUP_V2
                "V1" -> io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.CGROUP_V1
                "NONE" -> io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.NONE
                else -> io.github.wmdhs12138.millet.core.RootHelper.KernelFreezer.UNKNOWN
            }
            val evidence = if (reply.dataAvail() > 0) reply.readString().orEmpty() else "UNCONFIRMED"
            KernelFreezerReport(mode, evidence)
        } catch (t: Throwable) {
            Logger.error("queryKernelFreezer failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 查询 system_server 侧的墓碑统计快照（事务码 17）。
     *
     * @return 统计快照；系统服务未连接或旧版本模块不支持该事务码时返回 null
     */
    fun queryFreezeStats(window: StatsWindow): FreezeStatsSnapshotData? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeString(window.name)
            val transacted = binder.transact(VivoIpcContract.TX_GET_FREEZE_STATS, data, reply, 0)
            if (!transacted || reply.dataAvail() < 4) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 4) {
                return null
            }
            val payload = reply.readString()
            FreezeStatsCodec.decode(payload)
        } catch (t: Throwable) {
            Logger.error("queryFreezeStats(${window.name}) failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 重置 system_server 侧的墓碑统计计数与历史桶（事务码 18）。
     *
     * @return true 已重置；false 服务未连接、旧版本不支持或调用失败
     */
    fun resetFreezeStats(): Boolean {
        val binder = remoteSystemBinder ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            val transacted = binder.transact(VivoIpcContract.TX_RESET_FREEZE_STATS, data, reply, 0)
            if (!transacted || reply.dataAvail() < 4) {
                return false
            }
            reply.readException()
            if (reply.dataAvail() < 4) {
                return false
            }
            reply.readInt() != 0
        } catch (t: Throwable) {
            Logger.error("resetFreezeStats failed", t)
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 按需批量查询完整 UID 的成员包名（事务码 20），由调用方在 IO 刷新中执行。
     *
     * @return 成功查询的 UID 映射；缺失键表示该 UID 未知，空列表表示成功但无成员。
     * 未连接、旧端不支持、整批失败或去重后超过 512 个 UID 时返回 null。
     */
    fun queryUidPackages(uids: Collection<Int>): Map<Int, List<String>>? {
        val requestedUids = LinkedHashSet<Int>()
        for (uid in uids) {
            requestedUids.add(uid)
            if (requestedUids.size > VivoIpcContract.MAX_UID_PACKAGES_QUERY) return null
        }
        if (requestedUids.isEmpty()) return emptyMap()
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeIntArray(requestedUids.toIntArray())
            if (!binder.transact(VivoIpcContract.TX_QUERY_UID_PACKAGES, data, reply, 0) || reply.dataAvail() < 4) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 4) return null
            val count = reply.readInt()
            if (count !in 0..requestedUids.size) return null
            val packages = LinkedHashMap<Int, List<String>>(count)
            repeat(count) {
                if (reply.dataAvail() < 8) return null
                val uid = reply.readInt()
                if (uid !in requestedUids || packages.containsKey(uid)) return null
                val members = reply.createStringArrayList() ?: return null
                if (members.any { it.isNullOrBlank() }) return null
                packages[uid] = members.distinct()
            }
            packages
        } catch (t: Throwable) {
            Logger.error("queryUidPackages failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    data class DualAppEntry(
        val packageName: String,
        val uid: Int,
        val flags: Int,
    )

    /**
     * 查询双开空间（user 999）已安装的受管应用列表（事务码 19）。
     *
     * @return null 表示系统服务未连接或旧版本模块不支持该事务码
     */
    fun queryDualApps(): List<DualAppEntry>? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            val transacted = binder.transact(VivoIpcContract.TX_GET_DUAL_APPS, data, reply, 0)
            if (!transacted) return null
            reply.readException()
            val payload = reply.readString() ?: return null
            if (payload.isEmpty()) return emptyList()
            payload.lineSequence()
                .mapNotNull { line ->
                    val parts = line.split('|')
                    if (parts.size < 3) return@mapNotNull null
                    val pkg = parts[0].trim()
                    val uid = parts[1].toIntOrNull() ?: return@mapNotNull null
                    val flags = parts[2].toIntOrNull() ?: 0
                    if (pkg.isEmpty() || !io.github.wmdhs12138.millet.core.AppUidUtils.isDualAppUid(uid)) {
                        null
                    } else {
                        DualAppEntry(packageName = pkg, uid = uid, flags = flags)
                    }
                }
                .toList()
        } catch (t: Throwable) {
            Logger.error("queryDualApps failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    data class CleanupResidueReport(
        val ok: Boolean,
        val revertedBatteryCount: Int,
        val deletedFilesCount: Int,
        val dozeReleased: Boolean,
    )

    /**
     * 触发 system_server 侧卸载前残留清理（事务码 21）。
     *
     * @return 清理报告；系统服务未连接或旧版本模块不支持该事务码时返回 null
     */
    fun cleanupResidue(
        batteryReverts: Map<String, Boolean>,
        deleteDataDir: Boolean = true,
        pausePersistence: Boolean = false,
    ): CleanupResidueReport? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            val capped = batteryReverts.entries.take(VivoIpcContract.MAX_CLEANUP_BATTERY_REVERTS)
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeInt(capped.size)
            for ((pkg, targetNoRestrict) in capped) {
                data.writeString(pkg)
                data.writeInt(if (targetNoRestrict) 1 else 0)
            }
            data.writeInt(if (deleteDataDir) 1 else 0)
            data.writeInt(if (pausePersistence) 1 else 0)
            if (!binder.transact(VivoIpcContract.TX_CLEANUP_RESIDUE, data, reply, 0) || reply.dataAvail() < 4) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 16) return null
            CleanupResidueReport(
                ok = reply.readInt() != 0,
                revertedBatteryCount = reply.readInt(),
                deletedFilesCount = reply.readInt(),
                dozeReleased = reply.readInt() != 0,
            )
        } catch (t: Throwable) {
            Logger.error("cleanupResidue failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 按需诊断指定应用当前「为什么未冻结」（事务码 23）。
     *
     * @return 诊断报告；系统服务未连接或旧版本模块不支持该事务码时返回 null
     */
    fun diagnoseAppFreeze(uid: Int, packageName: String): AppFreezeDiagnosisReport? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeInt(uid)
            data.writeString(packageName)
            if (!binder.transact(VivoIpcContract.TX_DIAGNOSE_APP_FREEZE, data, reply, 0) || reply.dataAvail() < 4) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 4) return null
            AppFreezeDiagnosisCodec.decode(reply.readString())
        } catch (t: Throwable) {
            Logger.error("diagnoseAppFreeze($packageName:$uid) failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 查询 vivo 后台耗电管理模式（事务码 24）。
     *
     * @return VivoPowerPolicy 常量；模块未连接、旧版模块不支持或读取失败返回 null
     */
    fun queryVivoPowerMode(packageName: String): Int? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeString(packageName)
            if (!binder.transact(VivoIpcContract.TX_QUERY_VIVO_POWER_MODE, data, reply, 0) ||
                reply.dataAvail() < 4
            ) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 4) return null
            reply.readInt()
        } catch (t: Throwable) {
            Logger.error("queryVivoPowerMode($packageName) failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 设置 vivo 后台耗电管理模式（事务码 26）。
     *
     * @param mode VivoPowerPolicy 常量
     * @return true 成功；false 写入失败；null 模块未连接或旧版模块不支持
     */
    fun setVivoPowerMode(packageName: String, mode: Int): Boolean? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeString(packageName)
            data.writeInt(mode)
            if (!binder.transact(VivoIpcContract.TX_SET_VIVO_POWER_MODE, data, reply, 0) ||
                reply.dataAvail() < 4
            ) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 4) return null
            reply.readInt() != 0
        } catch (t: Throwable) {
            Logger.error("setVivoPowerMode($packageName, $mode) failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 查询 vivo 官方云名单快照（事务码 25）。
     *
     * @param force 忽略 system_server 侧 15 秒配置缓存，重新读取 UEPP 配置文件
     * @return 云名单；模块未连接或旧版系统服务不支持时返回 null
     */
    fun queryCloudLists(force: Boolean = false): VivoCloudLists? {
        val binder = remoteSystemBinder ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            data.writeInt(if (force) 1 else 0)
            if (!binder.transact(VivoIpcContract.TX_GET_CLOUD_LISTS, data, reply, 0) ||
                reply.dataAvail() < 4
            ) {
                return null
            }
            reply.readException()
            if (reply.dataAvail() < 4) return null
            VivoCloudListCodec.decode(reply.readString())
        } catch (t: Throwable) {
            Logger.error("queryCloudLists(force=$force) failed", t)
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 读取 system_server 实时运行状态与当前冻结 UID 列表（事务码 10）。
     */
    fun queryRuntimeStatus(): RuntimeStatusSnapshot {
        val binder = remoteSystemBinder
        if (binder == null || !pingAlive(binder)) {
            return RuntimeStatusSnapshot(binderAlive = false)
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            binder.transact(VivoIpcContract.TX_GET_RUNTIME_STATUS, data, reply, 0)
            reply.readException()
            val freezerReady = reply.readInt() != 0
            val supervisorReady = reply.readInt() != 0
            val dozeReady = reply.readInt() != 0
            val frozenUids = reply.createIntArray()?.toList() ?: emptyList()
            val frameworkApiVersion = if (reply.dataAvail() >= 4) reply.readInt() else 102
            val coverageRaw = readOptionalString(reply)
            val hookCoverage = HookCoverage.decode(coverageRaw)
            val dozeRaw = readOptionalString(reply)
            val dozeDiagnostics = DozeDiagnostics.decode(dozeRaw)
            val liveDozeRaw = readOptionalString(reply)
            val liveDoze = DozeLiveState.decode(liveDozeRaw)
            Logger.info(
                "运行状态: binderAlive=true, freezerReady=$freezerReady, supervisorReady=$supervisorReady, " +
                    "dozeReady=$dozeReady, frozen=${frozenUids.size}, " +
                    "frameworkApiVersion=$frameworkApiVersion, hooks=${hookCoverage.ratioOrNull() ?: "未知"}, " +
                    "dozeDiag=${dozeDiagnostics?.let { if (it.lastAttemptFailed) "fail@${it.failureMillis}" else "ok@${it.successMillis}" } ?: "未知"}, " +
                    "dozeLive=${liveDoze?.let { "${it.stateName}/blocking=${it.blockingConstraints}" } ?: "未知"}"
            )
            lastStatusFailure = null
            RuntimeStatusSnapshot(
                binderAlive = true,
                freezerReady = freezerReady,
                supervisorReady = supervisorReady,
                dozeReady = dozeReady,
                frozenUids = frozenUids,
                frameworkApiVersion = frameworkApiVersion,
                hookCoverage = hookCoverage,
                dozeDiagnostics = dozeDiagnostics,
                liveDoze = liveDoze,
            )
        } catch (t: Throwable) {
            // 同一条失败只记一次，避免 3 秒轮询刷屏
            val failure = "${t.javaClass.simpleName}: ${t.message}"
            if (failure != lastStatusFailure) {
                lastStatusFailure = failure
                Logger.alwaysWarn("queryRuntimeStatus 事务失败，回退到兜底状态: $failure")
            }
            RuntimeStatusSnapshot(
                binderAlive = true,
                freezerReady = isFreezerReady()
            )
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun readOptionalString(reply: Parcel): String? =
        if (reply.dataAvail() >= 4) {
            try {
                reply.readString()
            } catch (_: Throwable) {
                null
            }
        } else null

    /**
     * 一键解冻当前所有已冻结的 UID（事务码 11）。
     */
    fun thawAllFrozenUids(): Int {
        val binder = remoteSystemBinder ?: return 0
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(VivoIpcContract.DESCRIPTOR_SYSTEM_SERVICE)
            binder.transact(VivoIpcContract.TX_THAW_ALL_FROZEN, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (_: Throwable) {
            0
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 客户端侧回调 Stub（实现 `io.github.wmdhs12138.millet.ISystemCallback`）。
     */
    private class ClientCallbackStub(
        private val onMessage: (String) -> Unit
    ) : Binder() {

        init {
            attachInterface(null, VivoIpcContract.DESCRIPTOR_CLIENT_CALLBACK)
        }

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(VivoIpcContract.DESCRIPTOR_CLIENT_CALLBACK)
                return true
            }
            if (code == VivoIpcContract.TX_ON_CLIENT_MESSAGE) {
                return try {
                    data.enforceInterface(VivoIpcContract.DESCRIPTOR_CLIENT_CALLBACK)
                    val msg = data.readString()
                    if (!msg.isNullOrEmpty()) {
                        onMessage(msg)
                    }
                    true
                } catch (t: Throwable) {
                    Logger.error("ClientCallbackStub onTransact error", t)
                    false
                }
            }
            return super.onTransact(code, data, reply, flags)
        }
    }
}
