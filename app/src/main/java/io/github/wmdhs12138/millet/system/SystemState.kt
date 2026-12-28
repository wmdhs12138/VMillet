package io.github.wmdhs12138.millet.system

import android.content.Context
import android.content.pm.ApplicationInfo
import io.github.wmdhs12138.millet.core.UidPackageCache
import io.github.wmdhs12138.millet.core.ActiveImeTracker
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.XReflect
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.LogThrottle
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.PrefsSnapshot
import io.github.wmdhs12138.millet.core.RomCapabilities
import io.github.wmdhs12138.millet.core.VersionGate
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * system_server 作用域全局状态、vivo 服务句柄池与进程快照缓存。
 *
 * 句柄池：`freezerManager`（com.vivo.services.freezer.FreezerManager）、
 * `amsInstance`（ActivityManagerService）、`deviceIdleController`（DeviceIdleController）。
 */
object SystemState {

    /** 只查询 ServiceManager，不经过 ContextImpl 的 service 缓存，避免过早初始化系统服务客户端。 */
    private fun isSystemServicePublished(name: String): Boolean = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val getService = sm.getDeclaredMethod("getService", String::class.java)
        getService.invoke(null, name) != null
    }.getOrDefault(false)

    /** 全局初始化总闸门：vivo FreezerManager 就绪且启动期副作用完成后置为 true */
    @Volatile
    var isFreezerReady: Boolean = false

    /** 模块 APK 最近一次更新时间戳（用于检测覆盖更新） */
    @Volatile
    var moduleLastUpdateTime: Long = -1L

    /** vivo FreezerManager 单例（com.vivo.services.freezer.FreezerManager） */
    @Volatile
    var freezerManager: Any? = null

    /** S11 捕获的 com.android.server.am.ActivityManagerService 实例（供获取系统 Context） */
    @Volatile
    var amsInstance: Any? = null

    /** S12 捕获的 com.android.server.DeviceIdleController 实例（供 Doze 状态机与省电白名单调用） */
    @Volatile
    var deviceIdleController: Any? = null

    /**
     * 绑定 vivo FreezerManager 单例：复用 freezerManager 槽位保存句柄。
     * isFreezerReady 只在系统启动完成（boot phase 1000）后才允许置 true，
     * 避免各模块在系统服务发布前提前访问 Context/系统服务。
     */
    fun onVivoFreezerManager(mgr: Any?) {
        if (mgr == null) return
        val changed = freezerManager !== mgr
        VivoFreezer.attach(mgr)
        freezerManager = mgr
        if (changed) {
            Logger.alwaysWarn("vivo FreezerManager 已捕获: ${mgr.javaClass.name}")
        }
    }

    private val lastToFrontPackageRef = AtomicReference("")

    /** S20 记录最近一次因 toFront/Activity Start 解冻的应用包名（用于配合 screen on 例外放行） */
    var lastToFrontPackage: String
        get() = lastToFrontPackageRef.get()
        set(value) {
            lastToFrontPackageRef.set(value)
        }

    /**
     * 系统推送 handoff 有效期。
     *
     * 应用热态（进程仍在、只是被冻结）时，vivo 推送会把消息转交给在线应用而不再自己投递通知；
     * 若此时解冻闸门仍按「禁止后台解冻」拒绝该广播解冻，消息与通知会同时落空。
     * 因此 S24 识别到「验证过的系统推送广播」时给收件 UID 打一个短标记，
     * 解冻闸门对该标记窗口内的广播解冻放行一次，应用弹完通知后照常回冻。
     */
    private const val PUSH_HANDOFF_TTL_MS = 3000L

    private val pushHandoffUids = ConcurrentHashMap<Int, Long>()

    /** 标记该 UID 刚收到「验证过的系统推送广播」，供解冻闸门在窗口内放行。 */
    fun markPushHandoff(uid: Int) {
        if (uid < 0) return
        val now = android.os.SystemClock.elapsedRealtime()
        pushHandoffUids.keys.removeIf { now - (pushHandoffUids[it] ?: 0L) > PUSH_HANDOFF_TTL_MS }
        pushHandoffUids[uid] = now
    }

    /** 该 UID 是否处于系统推送 handoff 窗口内（窗口内多次解冻裁决都放行，避免被后续闸门二次拦截）。 */
    fun isPushHandoffActive(uid: Int): Boolean {
        val at = pushHandoffUids[uid] ?: return false
        return android.os.SystemClock.elapsedRealtime() - at <= PUSH_HANDOFF_TTL_MS
    }

    /**
     * 推送唤醒后的运行宽限窗口。
     *
     * vivo 冻结器在解冻后固定按 5 秒延迟重新冻结，而 FCM 应用拿到唤醒后
     * 还要重建连接、拉取消息、构建通知，5 秒往往不够，导致推送反复重试或通知延迟。
     * 这里给被验证推送唤醒的应用一个更长的免冻窗口，窗口结束后照常回冻。
     */
    private const val PUSH_WAKE_GRACE_MS = 20_000L
    private const val PUSH_WAKE_GRACE_MAX = 64

    private val pushWakeGraceUntil = ConcurrentHashMap<Int, Long>()

    /** 标记该 UID 刚被验证过的系统推送唤醒，宽限窗口内冻结闸门不执行冻结。 */
    fun markPushWakeGrace(uid: Int) {
        if (uid < 0) return
        val now = android.os.SystemClock.elapsedRealtime()
        pushWakeGraceUntil.keys.removeIf { (pushWakeGraceUntil[it] ?: 0L) <= now }
        if (pushWakeGraceUntil.size >= PUSH_WAKE_GRACE_MAX && !pushWakeGraceUntil.containsKey(uid)) {
            pushWakeGraceUntil.entries.minByOrNull { it.value }?.let { pushWakeGraceUntil.remove(it.key) }
        }
        pushWakeGraceUntil[uid] = now + PUSH_WAKE_GRACE_MS
    }

    /** 该 UID 是否仍在推送唤醒宽限窗口内。 */
    fun isPushWakeGraceActive(uid: Int): Boolean =
        (pushWakeGraceUntil[uid] ?: return false) > android.os.SystemClock.elapsedRealtime()

    /**
     * 「系统推送由推送服务代发通知」的应用记录。
     *
     * vivo 推送在目标冻结时会由推送进程自己渲染通知，随后系统仍会给应用投递一次唤醒广播；
     * 这类应用再被广播唤醒只会让通知栏重复同一条消息。因此只要观察到一次代发通知，
     * 就在 [PushProxyNotifyStore.TTL_MS] 内持续拦截它自身的广播唤醒。
     *
     * 记录持久化在 `/data/system/VMillet/push_proxy.v1`（上限 [PushProxyNotifyStore.MAX_ENTRIES] 条），
     * 重启与热重载后仍有效——否则重启后到下一次代发通知之前会漏拦。
     */
    fun markProxyNotifyCovered(uid: Int, action: String?) {
        if (uid < 0) return
        PushProxyNotifyStore.mark(uid, action)
    }

    /** 该 UID 的推送是否由推送服务代发通知（是则其自身广播唤醒应持续拦截）。 */
    fun isProxyNotifyCovered(uid: Int): Boolean = PushProxyNotifyStore.isCovered(uid)

    /** 热重载时清除推送 handoff 与推送唤醒宽限标记，避免旧代实例的残留状态；代发记录按设计保留。 */
    fun clearPushState() {
        pushHandoffUids.clear()
        pushWakeGraceUntil.clear()
    }

    /**
     * 判断包名当前是否处于系统前台或用户可见状态（如分屏/小窗/顶层 Activity）。
     *
     * 先匹配 [lastToFrontPackage]；否则读 [ForegroundState] 的异步快照。快照缺失时按「可能在前台」
     * 放行，避免钩子线程为了判定去等待平台锁（曾因此在 WMS 锁内等 AMS 锁，触发 watchdog 重启）。
     * 该保守策略专用于「冻结前防误冻」路径。
     */
    fun isPackageCurrentlyForeground(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        if (ForegroundState.isScreenOff) return false
        if (lastToFrontPackage == packageName) return true
        // 快照不可用时按「可能在前台」放行：钩子线程不能为了判定去等待平台锁。
        return ForegroundState.isForeground(packageName) ?: true
    }

    /**
     * 解冻/广播放行闸门专用的严格前台判断：
     * - 熄屏直接返回 false；
     * - 快照过期（> 8s）时仍异步触发刷新，但不按「可能在前台」放行，
     *   避免已冻结的后台应用在快照过期窗口被误判为前台而绕过 `blockThawSet` / `ignoreNetworkWakeSet`
     *   （或导致 `thawUid` 放行后中途刷新完成、多进程出现部分进程解冻而部分仍冻结的半解冻状态）；
     * - 真正的用户切前台/点通知解冻已在 `GateDecision.decideThaw` 顶部按 reason 无条件放行，
     *   并叠加 [isUidForegroundForThaw] 无锁实时字段兜底。
     */
    fun isPackageCurrentlyForegroundForThaw(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        if (ForegroundState.isScreenOff) return false
        if (lastToFrontPackage == packageName) return true
        return ForegroundState.isForeground(packageName) == true
    }

    /** 应用实际冻结后若仍记录在 [lastToFrontPackage]，原子清空以防切回桌面后残留过期前台标记。 */
    fun clearLastToFrontIfMatches(uids: Collection<Int>) {
        val current = lastToFrontPackageRef.get()
        if (current.isEmpty()) return
        for (uid in uids) {
            if (uid < 10000) continue
            if (current in resolvePackagesForUid(uid)) {
                lastToFrontPackageRef.compareAndSet(current, "")
                return
            }
        }
    }

    /**
     * 解冻热路径专用实时前台兜底：亮屏状态下无锁读取 `vivo FreezerManager` 的
     * `mTopAppUid` 与 `mLaunchingAppUid`，避免切回前台或通知跳转瞬间受快照缓存延迟误拦。
     * 熄屏时返回 false，仅用于解冻放行，不影响冻结判定。
     */
    fun isUidForegroundForThaw(uid: Int): Boolean {
        if (uid < 10000) return false
        if (ForegroundState.isScreenOff) return false
        if (VivoFreezer.isUidForeground(uid)) return true
        val packages = getPackagesForUid(uid)
        return packages.any { ForegroundState.isForeground(it) == true }
    }

    /** S2 构造器直接传入的系统 Context 备份 */
    @Volatile
    var vivoContext: Context? = null

    /**
     * 多源兜底获取 system_server Context（对应原模块 AbstractC0207.getSystemContext）：
     * 1. S11 捕获的 ActivityManagerService.mContext
     * 2. S2 捕获的 vivo FreezerManager 构造参数 Context
     * 3. ActivityThread.currentActivityThread().mSystemContext / ActivityManagerService.self().mContext
     */
    val systemContext: Context?
        get() {
            val ams = amsInstance
            if (ams != null) {
                try {
                    val ctx = XReflect.getObjectField(ams, "mContext") as? Context
                    if (ctx != null) return ctx
                } catch (_: Throwable) {
                }
            }
            vivoContext?.let { return it }
            try {
                val atClass = Class.forName("android.app.ActivityThread")
                val currentAt = XReflect.callStaticMethod(atClass, "currentActivityThread")
                if (currentAt != null) {
                    val sysCtx = XReflect.getObjectField(currentAt, "mSystemContext") as? Context
                    if (sysCtx != null) return sysCtx
                }
            } catch (_: Throwable) {
            }
            return try {
                val amsClass = Class.forName("com.android.server.am.ActivityManagerService")
                val selfAms = XReflect.callStaticMethod(amsClass, "self")
                if (selfAms != null) {
                    amsInstance = selfAms
                    XReflect.getObjectField(selfAms, "mContext") as? Context
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
        }

    // ==================== 1. vivo FreezerManager 反射方法封装 ====================

    /**
     * 查询指定 uid 当前是否处于冻结态。
     * 真机声明：`com.vivo.services.freezer.FreezerManager#isPackageFrozen(int, String) : boolean`
     * 热路径优先走 LibXposed API 102 `Invoker.Type.ORIGIN` 缓存调用器。
     */
    fun isUidFrozen(uid: Int): Boolean {
        return VivoFreezer.isUidFrozen(uid)
    }

    /**
     * 获取当前所有已冻结的 uid 原始整型数组。
     */
    fun getFrozenUidsArray(): IntArray {
        return VivoFreezer.getFrozenUidsArray()
    }

    /** 查询失败或返回类型不兼容时返回 null，成功时保留合法空数组。 */
    fun getFrozenUidsArrayOrNull(): IntArray? {
        if (!isFreezerReady || VivoFreezer.manager == null) return null
        return VivoFreezer.getFrozenUidsArray()
    }

    /**
     * 一键解冻当前所有已冻结的 UID（供 VMillet 主页快捷操作调用）。
     * @return 触发解冻的 UID 数量
     */
    fun thawAllFrozenUids(): Int {
        if (!isFreezerReady || VivoFreezer.manager == null) return 0
        val uids = getFrozenUidsArray()
        if (uids.isEmpty()) return 0
        return FreezeStatsRecorder.withModuleBatch(uids.toList()) { accepted ->
            var count = 0
            for (uid in uids) {
                try {
                    val pkg = getPackagesForUidBlocking(uid).firstOrNull()
                        ?: getPackageNameForUid(uid) ?: continue
                    if (VivoFreezer.thawUid(uid, pkg, "toFrontActivity")) {
                        accepted.add(uid)
                        count++
                    }
                } catch (_: Throwable) {
                }
            }
            count
        }
    }

    /**
     * 解冻当前仍处于冻结态的免冻白名单 UID（覆盖主用户与双开实例）。
     *
     * 若应用处于冻结态时被加入「免冻结白名单」，仅更新名单只会拦截后续冻结，
     * 已停留在 cgroup freezer 中的进程（含同 cgroup 子进程）不会自动解冻；在此主动补解冻。
     */
    fun thawWhitelistedFrozenUids(whiteAppSet: Set<String>): Int {
        if (!isFreezerReady || whiteAppSet.isEmpty() || VivoFreezer.manager == null) return 0
        val frozenUids = getFrozenUidsArray()
        if (frozenUids.isEmpty()) return 0
        val targets = ArrayList<Int>()
        for (uid in frozenUids) {
            if (!AppUidUtils.isManagedAppUid(uid)) continue
            val pkgs = getPackagesForUidBlocking(uid)
            if (AppUidUtils.containsAnyPolicyTarget(whiteAppSet, pkgs, uid)) {
                targets.add(uid)
            }
        }
        if (targets.isEmpty()) return 0
        val thawed = FreezeStatsRecorder.withModuleBatch(targets) { accepted ->
            var count = 0
            for (uid in targets) {
                try {
                    val pkg = getPackagesForUidBlocking(uid).firstOrNull()
                        ?: getPackageNameForUid(uid) ?: continue
                    if (VivoFreezer.thawUid(uid, pkg, "VMillet white list")) {
                        accepted.add(uid)
                        count++
                    }
                } catch (_: Throwable) {
                }
            }
            count
        }
        if (thawed > 0) {
            Logger.alwaysInfo("免冻白名单变更已主动解冻 $thawed 个冻结中 UID: $targets")
        }
        return thawed
    }

    /**
     * 获取当前所有已冻结的 uid 列表，并格式化为 `应用名@uid` 集合。
     * 真机声明：`com.vivo.services.freezer.FreezerManager#mFrozenList`
     */
    fun getFrozenUidLabels(): Set<String> {
        val uids = getFrozenUidsArray()
        if (uids.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>()
        for (uid in uids) {
            result.add(formatAppLabelAndUid(uid))
        }
        return result
    }

    /**
     * 获取当前所有已冻结的 uid 对应的应用名称集合（用于墓碑日志）。
     */
    fun getFrozenAppNames(): Set<String> {
        val uids = getFrozenUidsArray()
        if (uids.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>()
        for (uid in uids) {
            result.add(formatAppLabelOnly(uid))
        }
        return result
    }

    /** 查询指定 uid 是否拥有活跃的前台服务（FGS），由 vivo AppManager ProcessInfo 聚合判定。 */
    fun checkAppFgService(uid: Int): Boolean {
        return VivoFreezer.hasForegroundService(uid)
    }

    /** vivo 冻结器不暴露前台 Binder 关联查询；保守返回 false（不因未知而放行）。 */
    fun isForegroundBinderBound(uid: Int): Boolean = false

    /**
     * 由模块主动解冻单个 UID（使用 vivo FreezerManager 的 SUPERVISOR forceThaw 权限）。
     * 只能在非冻结器持锁的路径（后台线程 / IPC）调用。
     */
    fun thawFrozenUid(uid: Int, reason: String, pkgHint: String? = null): Boolean {
        if (!isFreezerReady || VivoFreezer.manager == null) return false
        val pkg = pkgHint?.takeIf { it.isNotEmpty() }
            ?: getPackagesForUidBlocking(uid).firstOrNull()
            ?: getPackageNameForUid(uid)
            ?: return false
        return VivoFreezer.thawUid(uid, pkg, reason)
    }

    private const val LIVE_WALLPAPER_CACHE_TTL_MS = 60_000L

    @Volatile
    private var cachedLiveWallpaperPackages: Set<String> = emptySet()

    @Volatile
    private var lastLiveWallpaperRefreshMs: Long = 0L

    private val liveWallpaperRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val wallpaperExecutorLock = Any()

    @Volatile
    private var wallpaperRefreshExecutor: java.util.concurrent.ExecutorService? = null

    @Volatile
    private var hotReloading: Boolean = false

    private fun ensureWallpaperRefreshExecutor(): java.util.concurrent.ExecutorService? {
        if (hotReloading) return null
        wallpaperRefreshExecutor?.let { return it }
        synchronized(wallpaperExecutorLock) {
            if (hotReloading) return null
            wallpaperRefreshExecutor?.let { return it }
            val created = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
                Thread(task, "VMillet-WallpaperRefresh").apply { isDaemon = true }
            }
            wallpaperRefreshExecutor = created
            return created
        }
    }

    /** 后台刷新当前生效的动态壁纸包名集合（桌面与锁屏），避免在钩子线程做跨服务查询。 */
    fun refreshLiveWallpaperCacheAsync(force: Boolean = false) {
        if (hotReloading) return
        // 软重启时 servicemanager 可能短暂残留旧 system_server 的 wallpaper 注册，
        // 仅凭 getService("wallpaper") 非空不可靠；必须等本次 system_server 启动完成。
        if (!VivoFreezeHooks.isBootCompleted()) return
        // 必须在 WallpaperManagerService 发布后再访问 WallpaperManager：它会将
        // IWallpaperManager 缓存进 WallpaperManager.Globals，过早初始化为 null 会让
        // NotificationManagerService 在 phase 600 抛 NPE 并导致 system_server 反复崩溃。
        if (!isSystemServicePublished("wallpaper")) return
        val ctx = systemContext ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (!force && lastLiveWallpaperRefreshMs > 0L && now - lastLiveWallpaperRefreshMs in 0..LIVE_WALLPAPER_CACHE_TTL_MS) {
            return
        }
        val executor = ensureWallpaperRefreshExecutor() ?: return
        if (!liveWallpaperRefreshInFlight.compareAndSet(false, true)) return
        runCatching {
            executor.execute {
                val token = android.os.Binder.clearCallingIdentity()
                try {
                    val wm = ctx.getSystemService(android.app.WallpaperManager::class.java)
                        ?: android.app.WallpaperManager.getInstance(ctx)
                    val pkgs = LinkedHashSet<String>()
                    wm?.wallpaperInfo?.packageName?.takeIf { it.isNotEmpty() }?.let(pkgs::add)
                    if (wm != null && VersionGate.isSdkAfter33) {
                        for (which in intArrayOf(1, 2)) {
                            val info = runCatching {
                                XReflect.callMethod(wm, "getWallpaperInfo", which) as? android.app.WallpaperInfo
                            }.getOrNull()
                            info?.packageName?.takeIf { it.isNotEmpty() }?.let(pkgs::add)
                        }
                    }
                    cachedLiveWallpaperPackages = pkgs
                    lastLiveWallpaperRefreshMs = android.os.SystemClock.uptimeMillis()
                } catch (_: Throwable) {
                } finally {
                    android.os.Binder.restoreCallingIdentity(token)
                    liveWallpaperRefreshInFlight.set(false)
                }
            }
        }.onFailure {
            liveWallpaperRefreshInFlight.set(false)
        }
    }

    /** 当前生效的动态壁纸包名集合（WallpaperManager 异步快照）。 */
    fun getActiveLiveWallpaperPackages(): Set<String> {
        if (!VivoFreezeHooks.isBootCompleted()) return emptySet()
        refreshLiveWallpaperCacheAsync()
        return cachedLiveWallpaperPackages
    }

    /** 判断指定应用是否为当前生效的桌面/锁屏动态壁纸。 */
    fun isActiveLiveWallpaper(uid: Int, packageName: String?): Boolean {
        if (!VivoFreezeHooks.isBootCompleted()) return false
        if (!AppUidUtils.isManagedAppUid(uid) || packageName.isNullOrEmpty()) return false
        refreshLiveWallpaperCacheAsync()
        return packageName in cachedLiveWallpaperPackages
    }

    private data class WidgetCacheEntry(val bound: Boolean, val refreshedAtMs: Long)

    private const val WIDGET_CACHE_TTL_MS = 30_000L
    private val widgetBoundCache = ConcurrentHashMap<String, WidgetCacheEntry>()

    /**
     * 判断指定应用当前是否已绑定桌面小组件。
     *
     * 通过 `AppWidgetManager#isBoundWidgetPackage(String, int)` 查询；
     * 服务端要求 `Binder.getCallingUid() == SYSTEM_UID`，调用前清除调用身份并做短时缓存。
     */
    fun isWidgetApp(uid: Int, packageName: String?): Boolean {
        if (!VivoFreezeHooks.isBootCompleted()) return false
        if (!AppUidUtils.isManagedAppUid(uid) || packageName.isNullOrEmpty()) return false
        if (!isSystemServicePublished("appwidget")) return false
        val userId = AppUidUtils.userIdOf(uid)
        val key = "$userId:$packageName"
        val now = android.os.SystemClock.uptimeMillis()
        widgetBoundCache[key]?.takeIf { now - it.refreshedAtMs in 0..WIDGET_CACHE_TTL_MS }?.let {
            return it.bound
        }
        val ctx = systemContext ?: return false
        val token = android.os.Binder.clearCallingIdentity()
        val bound = try {
            val awm = ctx.getSystemService(android.appwidget.AppWidgetManager::class.java)
                ?: android.appwidget.AppWidgetManager.getInstance(ctx)
            if (awm != null) {
                (XReflect.callMethod(awm, "isBoundWidgetPackage", packageName, userId) as? Boolean) ?: false
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            android.os.Binder.restoreCallingIdentity(token)
        }
        if (widgetBoundCache.size >= 256) widgetBoundCache.clear()
        widgetBoundCache[key] = WidgetCacheEntry(bound, now)
        return bound
    }

    // ==================== 3. 包名 / UID / /proc 工具方法 ====================

    /**
     * 根据 UID 反查主包名（失败时返回 null）。
     */
    fun getPackageNameForUid(uid: Int): String? {
        if (uid <= 0) return null
        // 钩子线程可能持有平台锁，这里只读缓存；未命中时投递后台解析（见 UidPackageCache）。
        UidPackageCache.lookup(uid)?.let { return it }
        UidPackageCache.requestResolve(uid, systemContext)
        return null
    }

    /**
     * 根据 UID 反查其全部共享包名（无锁仅读缓存；未命中时投递后台解析并返回空列表）。
     */
    fun getPackagesForUid(uid: Int): List<String> {
        if (uid <= 0) return emptyList()
        UidPackageCache.lookupAll(uid)?.let { return it }
        if (!VivoFreezeHooks.isBootCompleted()) return emptyList()
        UidPackageCache.requestResolve(uid, systemContext)
        return emptyList()
    }

    /**
     * 合并宿主传入的已知包名与缓存中该 UID 的全部共享包名（无锁，热路径零 PMS 调用）。
     */
    fun resolvePackagesForUid(uid: Int, knownPackage: String? = null): List<String> {
        val cached = getPackagesForUid(uid)
        if (knownPackage.isNullOrBlank()) return cached
        if (cached.isEmpty()) return listOf(knownPackage)
        if (knownPackage in cached) return cached
        return buildList(cached.size + 1) {
            add(knownPackage)
            addAll(cached)
        }
    }

    /**
     * 同步获取该 UID 的全部共享包名（仅允许在未持有平台锁的配置同步/IPC/解冻路径调用）。
     */
    fun getPackagesForUidBlocking(uid: Int): List<String> {
        if (uid <= 0) return emptyList()
        UidPackageCache.lookupAll(uid)?.takeIf { it.isNotEmpty() }?.let { return it }
        if (!VivoFreezeHooks.isBootCompleted()) return emptyList()
        return UidPackageCache.resolveAllBlocking(systemContext, uid)
    }

    /** 统计仅归属到完整 UID 的唯一包名；共享 UID、查询失败或未知归属返回 null。 */
    fun getUniquePackageNameForStatsUid(uid: Int): String? {
        if (uid <= 0) return null
        if (!VivoFreezeHooks.isBootCompleted()) return null
        val ctx = systemContext ?: return null
        val token = android.os.Binder.clearCallingIdentity()
        return try {
            ctx.packageManager.getPackagesForUid(uid)?.singleOrNull()?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        } finally {
            android.os.Binder.restoreCallingIdentity(token)
        }
    }

    /**
     * 根据包名查询 UID（失败时返回 -1）。
     */
    fun getPackageUid(packageName: String): Int {
        if (!VivoFreezeHooks.isBootCompleted()) return -1
        val ctx = systemContext ?: return -1
        return try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getApplicationInfo(packageName, 0).uid
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * 判断指定 UID 是否为系统应用（FLAG_SYSTEM，对应原模块误命名的 isUidForeground）。
     */
    fun isSystemAppUid(uid: Int): Boolean {
        if (uid < 10000) return true
        if (!VivoFreezeHooks.isBootCompleted()) return false
        val ctx = systemContext ?: return false
        return try {
            val packages = ctx.packageManager.getPackagesForUid(uid) ?: return false
            for (pkg in packages) {
                if (io.github.wmdhs12138.millet.core.SystemPackageRules.isVendorSystemPackage(pkg)) {
                    return true
                }
                @Suppress("DEPRECATION")
                val appInfo = ctx.packageManager.getApplicationInfo(pkg, 0)
                if (io.github.wmdhs12138.millet.core.SystemPackageRules.isSystemLike(
                        pkg, appInfo.flags, appInfo.sourceDir
                    )
                ) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 格式化纯应用名（uid == 99000 特判为 Android System WebView，对应原模块 AbstractC0207.getAppLabel）。
     */
    fun formatAppLabelOnly(uid: Int): String {
        if (uid == 99000) return "Android System WebView"
        return resolveAppLabelCached(uid) ?: "uid:$uid"
    }

    /** uid -> (应用名, 写入时间)。墓碑日志每次冻结/解冻都会对整张冻结表取名，避免反复查询 PMS。 */
    private val appLabelCache = ConcurrentHashMap<Int, Pair<String, Long>>()

    /** 缓存有效期：应用改名/更新后最多 10 分钟内刷新，无需监听包变更广播。 */
    private const val APP_LABEL_CACHE_TTL_MS = 10 * 60 * 1000L
    private const val APP_LABEL_CACHE_MAX = 512

    private fun resolveAppLabelCached(uid: Int): String? {
        val now = android.os.SystemClock.uptimeMillis()
        appLabelCache[uid]?.let { (label, ts) ->
            if (now - ts < APP_LABEL_CACHE_TTL_MS) return label
        }
        if (!VivoFreezeHooks.isBootCompleted()) return null
        val ctx = systemContext ?: return null
        val token = android.os.Binder.clearCallingIdentity()
        val label = try {
            val pm = ctx.packageManager
            val pkg = pm.getPackagesForUid(uid)?.firstOrNull() ?: return null
            @Suppress("DEPRECATION")
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Throwable) {
            return null
        } finally {
            android.os.Binder.restoreCallingIdentity(token)
        }
        if (appLabelCache.size >= APP_LABEL_CACHE_MAX) appLabelCache.clear()
        appLabelCache[uid] = label to now
        return label
    }

    /** 供包变更场景主动失效（可选调用）。 */
    fun invalidateAppLabel(uid: Int) {
        appLabelCache.remove(uid)
    }

    /**
     * 格式化 `应用名@uid`（用于 S6 freezeUids 日志）。
     */
    fun formatAppLabelAndUid(uid: Int): String {
        val label = resolveAppLabelCached(uid) ?: return "uid@$uid"
        return "$label@$uid"
    }

    /**
     * 从 `/proc/<pid>/status` 反查进程真实 UID（专用于 S18 thawProcess，所有异常判空兜底返回 -1）。
     */
    fun readUidFromProcStatus(pid: Int): Int {
        if (pid <= 0) return -1
        return try {
            val statusFile = File("/proc/$pid/status")
            if (!statusFile.exists() || !statusFile.canRead()) return -1
            statusFile.useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("Uid:")) {
                        val parts = line.substringAfter("Uid:").trim().split(Regex("\\s+"))
                        val uid = parts.firstOrNull()?.toIntOrNull()
                        if (uid != null) return uid
                    }
                }
            }
            -1
        } catch (_: Throwable) {
            -1
        }
    }

    // ==================== 4. ProcessRecord 缓存表（供 S4/S5/S9/S10/S15/S19 使用） ====================

    data class CachedProcessState(
        val processRecord: Any,
        val processName: String,
        val packageName: String,
        val uid: Int,
        val runningUid: Int,
        val userId: Int,
        val isSystemApp: Boolean,
        val isIsolated: Boolean,
        val lock: ReentrantLock = ReentrantLock()
    )

    /** processName -> (uid -> CachedProcessState) */
    private val processCacheByName = ConcurrentHashMap<String, ConcurrentHashMap<Int, CachedProcessState>>()

    /**
     * 从 AOSP ProcessRecord 反射提取进程快照（失败返回 null）。
     */
    fun extractProcessStateOrNull(processRecord: Any?): CachedProcessState? {
        if (processRecord == null) return null
        return try {
            val appInfo = XReflect.getObjectField(processRecord, "info") as? ApplicationInfo
                ?: return null
            val pkgName = appInfo.packageName ?: return null
            val appUid = appInfo.uid
            val runningUid = XReflect.getIntFieldOr(processRecord, "uid", default = appUid)
            val userId = XReflect.getIntFieldOr(processRecord, "userId", default = 0)
            val procName = (XReflect.getObjectField(processRecord, "processName") as? String)
                ?: pkgName
            val isSys = pkgName == "android" ||
                appUid < 10000 ||
                (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

            CachedProcessState(
                processRecord = processRecord,
                processName = procName,
                packageName = pkgName,
                uid = appUid,
                runningUid = runningUid,
                userId = userId,
                isSystemApp = isSys,
                isIsolated = runningUid != appUid
            )
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * S4：缓存新增进程。
     */
    fun cacheProcessRecord(state: CachedProcessState) {
        val byUid = processCacheByName.getOrPut(state.processName) { ConcurrentHashMap() }
        byUid[state.uid] = state
    }

    /**
     * S15：移除已退出的进程缓存。
     */
    fun removeCachedProcessRecord(processName: String?, uid: Int): CachedProcessState? {
        if (processName.isNullOrEmpty()) return null
        val byUid = processCacheByName[processName] ?: return null
        val removed = byUid.remove(uid)
        if (byUid.isEmpty()) {
            processCacheByName.remove(processName)
        }
        return removed
    }

    /**
     * S5 / S19：根据 ProcessRecord 查找已缓存的进程状态；
     * 若缓存未命中（例如热重载间隙），按与 S4 相同的策略即时提取并回填，避免漏掉在跑进程的 ANR 屏蔽。
     */
    fun findCachedProcess(processRecord: Any?): CachedProcessState? {
        if (processRecord == null) return null
        return try {
            val procName = XReflect.getObjectField(processRecord, "processName") as? String
                ?: return null
            val appInfo = XReflect.getObjectField(processRecord, "info") as? ApplicationInfo
                ?: return null
            processCacheByName[procName]?.get(appInfo.uid) ?: run {
                val state = extractProcessStateOrNull(processRecord) ?: return@run null
                val forceFreezeSet = io.github.wmdhs12138.millet.core.PrefReader.systemPrefs.forceFreezeSet
                if (!state.isSystemApp ||
                    io.github.wmdhs12138.millet.core.AppUidUtils.containsAnyPolicyTarget(
                        forceFreezeSet,
                        listOf(state.packageName),
                        state.uid,
                    )
                ) {
                    cacheProcessRecord(state)
                    state
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 热重载后从 `ActivityManagerService.mProcessList.mLruProcesses` 回填所有在跑受管进程快照，
     * 使 ANR 屏蔽（S5/S19）、冻结态 OOM 护命（S47）与冻结后压缩（S48）对热重载前已启动的应用即刻生效。
     */
    fun reseedProcessCacheFromAms(): Int {
        val ams = amsInstance ?: return 0
        val processList = runCatching { XReflect.getObjectField(ams, "mProcessList") }.getOrNull() ?: return 0
        val lru = runCatching { XReflect.getObjectField(processList, "mLruProcesses") as? List<*> }.getOrNull()
            ?: return 0
        val procLock = runCatching { XReflect.getObjectField(ams, "mProcLock") }.getOrNull() ?: ams
        val snapshot: Array<Any?> = try {
            synchronized(procLock) {
                lru.toTypedArray()
            }
        } catch (_: Throwable) {
            return 0
        }
        val forceFreezeSet = io.github.wmdhs12138.millet.core.PrefReader.systemPrefs.forceFreezeSet
        var count = 0
        for (record in snapshot) {
            val state = extractProcessStateOrNull(record) ?: continue
            if (!state.isSystemApp ||
                io.github.wmdhs12138.millet.core.AppUidUtils.containsAnyPolicyTarget(
                    forceFreezeSet,
                    listOf(state.packageName),
                    state.uid,
                )
            ) {
                cacheProcessRecord(state)
                count++
            }
        }
        return count
    }

    /**
     * 获取指定 UID 当前已缓存的全部存活进程快照（用于冻结态 OOM 护命与冻结后内存压缩，零 AMS 锁竞争）。
     */
    fun getCachedProcessesForUid(uid: Int): List<CachedProcessState> {
        if (uid <= 0 || processCacheByName.isEmpty()) return emptyList()
        val result = ArrayList<CachedProcessState>(2)
        for (byUid in processCacheByName.values) {
            val state = byUid[uid]
            if (state != null) {
                result.add(state)
            }
        }
        return result
    }

    /**
     * 按 PID 反查已缓存的进程快照（用于 S23 进程级冻结后精准定位 ProcessRecord）。
     */
    fun findCachedProcessByPid(pid: Int): CachedProcessState? {
        if (pid <= 0 || processCacheByName.isEmpty()) return null
        for (byUid in processCacheByName.values) {
            for (state in byUid.values) {
                val recordPid = XReflect.getIntFieldOr(state.processRecord, "mPid", "pid")
                if (recordPid == pid) return state
            }
        }
        return null
    }

    // ==================== 5. PID 冻结状态记账表（供 S16/S17/S18 simplifyLog 使用） ====================

    data class UidPidFreezeRecord(
        @Volatile var lastReason: String = "",
        @Volatile var allFrozen: Boolean = false,
        val pidFrozenMap: ConcurrentHashMap<Int, Boolean> = ConcurrentHashMap()
    )

    private val pidFreezeLock = ReentrantLock()
    private val uidPidFreezeTable = ConcurrentHashMap<Int, UidPidFreezeRecord>()
    private val recentTombstoneReasons = CopyOnWriteArrayList<String>()

    fun isPidTracked(uid: Int, pid: Int): Boolean {
        pidFreezeLock.lock()
        try {
            return uidPidFreezeTable[uid]?.pidFrozenMap?.containsKey(pid) == true
        } finally {
            pidFreezeLock.unlock()
        }
    }

    fun recordPidFreezeState(uid: Int, pid: Int, frozen: Boolean, reason: String): UidPidFreezeRecord {
        var emitThawTombstone = false
        var emitFreezeTombstone = false
        var effectiveReason = reason
        val record: UidPidFreezeRecord

        pidFreezeLock.lock()
        try {
            record = uidPidFreezeTable.getOrPut(uid) { UidPidFreezeRecord() }
            record.lastReason = reason
            record.pidFrozenMap[pid] = frozen
            val nowAllFrozen = record.pidFrozenMap.isNotEmpty() && record.pidFrozenMap.values.all { it }
            val wasAllFrozen = record.allFrozen

            if (wasAllFrozen && !nowAllFrozen) {
                record.allFrozen = false
                if (isFreezerReady && PrefReader.systemPrefs.simplifyLog) {
                    emitThawTombstone = true
                    effectiveReason = record.lastReason
                }
            } else if (!wasAllFrozen && nowAllFrozen) {
                record.allFrozen = true
                if (isFreezerReady && PrefReader.systemPrefs.simplifyLog) {
                    if (recentTombstoneReasons.size >= 2) {
                        recentTombstoneReasons.removeAt(0)
                    }
                    recentTombstoneReasons.add(record.lastReason)
                    emitFreezeTombstone = true
                    effectiveReason = record.lastReason
                }
            }
        } finally {
            pidFreezeLock.unlock()
        }

        if (emitThawTombstone || emitFreezeTombstone) {
            // 同一 UID 的墓碑状态可能被检查/解冻/再冻结反复翻转，同方向同原因在窗口内只输出一条。
            val merged = LogThrottle.acquire("tombstone|$emitThawTombstone|$uid|$effectiveReason")
            if (merged >= 0) {
                // 完整冻结列表仅在详细日志(isLog)下输出；默认只输出数量，避免每次冻结/解冻遍历整张冻结表取应用名。
                val frozenSummary = if (PrefReader.systemPrefs.isLog) {
                    "冻结列表:${getFrozenAppNames()}"
                } else {
                    "冻结数:${getFrozenUidsArray().size}"
                }
                val tag = if (emitThawTombstone) "墓碑日志(T)" else "墓碑日志(F)"
                val action = if (emitThawTombstone) "解冻应用" else "冻结应用"
                Logger.alwaysWarn(
                    "$tag:由于[$effectiveReason],$action[${formatAppLabelOnly(uid)}]," +
                        "$frozenSummary${LogThrottle.suffix(merged)}"
                )
            }
        }
        return record
    }

    fun removePidFromFreezeTable(uid: Int, pid: Int) {
        pidFreezeLock.lock()
        try {
            val record = uidPidFreezeTable[uid] ?: return
            record.pidFrozenMap.remove(pid)
            if (record.pidFrozenMap.isEmpty()) {
                uidPidFreezeTable.remove(uid)
            }
        } finally {
            pidFreezeLock.unlock()
        }
    }

    fun getUidFreezeSummary(uid: Int): Triple<Int, Int, Map<Int, Boolean>> {
        pidFreezeLock.lock()
        try {
            val record = uidPidFreezeTable[uid] ?: return Triple(0, 0, emptyMap())
            val snapshot = LinkedHashMap(record.pidFrozenMap)
            val frozenCount = snapshot.values.count { it }
            return Triple(frozenCount, snapshot.size, snapshot)
        } finally {
            pidFreezeLock.unlock()
        }
    }

    /**
     * 热重载后重新拿回框架服务句柄。
     *
     * 热重载会让新一代代码的静态缓存全部为空，而这些句柄原本只在开机时的构造器
     * Hook（S2 / S3 / S11 / S12）里被捕获。不重新获取的话，新一代的所有闸门都会因为
     * `isFreezerReady == false` 直接放行 —— Hook 已安装但不生效。
     *
     * - `deviceidle` 在 ServiceManager 里注册过，
     *   `deviceidle`），系统进程内 `getService(name)` 拿到的就是服务实现本身；
     * - `vivo AppManager` 不是独立 binder，从 freezerManager 实例的字段/无参方法里找。
     *
     * @return true 表示至少拿回了 freezerManager 句柄
     */
    fun reacquireFrameworkServices(loader: ClassLoader? = null): Boolean {
        if (amsInstance == null) {
            amsInstance = resolveSystemService("activity")
                ?: runCatching {
                    Class.forName("com.android.server.am.ActivityManagerService")
                        .getMethod("self")
                        .invoke(null)
                }.getOrNull()
        }
        if (deviceIdleController == null) {
            deviceIdleController = unwrapServiceImplementation(
                resolveSystemService("deviceidle") ?: resolveSystemService("device_idle"),
                CLASS_DEVICE_IDLE_CONTROLLER,
            )
        }
        val mgr = VivoFreezer.manager ?: VivoFreezer.acquire(
            loader ?: freezerManager?.javaClass?.classLoader ?: VivoFreezer.managerClassLoader
        )
        if (mgr == null) {
            isFreezerReady = false
            return false
        }
        onVivoFreezerManager(mgr)
        ForegroundState.start(systemContext)
        return true
    }

    fun getDualPackageUid(packageName: String): Int {
        val ctx = systemContext ?: return 0
        val primaryUid = getPackageUid(packageName)
        val dualUid = io.github.wmdhs12138.millet.core.AppUidUtils.dualUidOf(primaryUid)
        if (dualUid <= 0) return 0
        return try {
            val pkgs = ctx.packageManager.getPackagesForUid(dualUid)
            if (pkgs != null && packageName in pkgs) dualUid else 0
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * 免 Root 枚举双开空间（userId = 999）已安装的受管应用清单，编码为 `packageName|uid|flags` 行文本。
     */
    @Suppress("UNCHECKED_CAST", "DEPRECATION")
    fun queryDualAppsSnapshot(): String {
        val ctx = systemContext ?: return ""
        val token = android.os.Binder.clearCallingIdentity()
        return try {
            val pm = ctx.packageManager
            val dualApps: List<ApplicationInfo> = runCatching {
                XReflect.callMethod(
                    pm,
                    "getInstalledApplicationsAsUser",
                    0,
                    io.github.wmdhs12138.millet.core.AppUidUtils.DUAL_APP_USER_ID
                ) as? List<ApplicationInfo>
            }.getOrNull() ?: run {
                val primaryList = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
                primaryList.filter { info ->
                    val pkg = info.packageName ?: return@filter false
                    val dualUid = io.github.wmdhs12138.millet.core.AppUidUtils.dualUidOf(info.uid)
                    if (dualUid <= 0) return@filter false
                    val pkgs = runCatching { pm.getPackagesForUid(dualUid) }.getOrNull()
                    pkgs != null && pkg in pkgs
                }
            }
            val lines = ArrayList<String>(dualApps.size)
            for (info in dualApps) {
                val pkg = info.packageName?.takeIf { it.isNotEmpty() } ?: continue
                val dualUid = if (io.github.wmdhs12138.millet.core.AppUidUtils.isDualAppUid(info.uid)) {
                    info.uid
                } else {
                    io.github.wmdhs12138.millet.core.AppUidUtils.dualUidOf(info.uid)
                }
                if (!io.github.wmdhs12138.millet.core.AppUidUtils.isDualAppUid(dualUid)) continue
                lines.add("$pkg|$dualUid|${info.flags}")
            }
            lines.joinToString("\n")
        } catch (t: Throwable) {
            Logger.warn("queryDualAppsSnapshot failed: ${t.javaClass.simpleName}: ${t.message}")
            ""
        } finally {
            android.os.Binder.restoreCallingIdentity(token)
        }
    }

    private const val CLASS_DEVICE_IDLE_CONTROLLER = "com.android.server.DeviceIdleController"

    /**
     * `ServiceManager.getService("deviceidle")` 返回的是 `DeviceIdleController$BinderService`，
     * 而 Doze 状态机字段（mForceIdle / mState / mScreenOn）都在外层 `DeviceIdleController` 上。
     * 找到持有目标类型的合成外指字段时解一层，避免句柄类型错位让 Doze 控制整体失效。
     */
    private fun unwrapServiceImplementation(service: Any?, expectedTypeName: String): Any? {
        if (service == null) return null
        if (service.javaClass.name == expectedTypeName) return service
        val expectedType = runCatching {
            Class.forName(expectedTypeName, false, service.javaClass.classLoader)
        }.getOrNull() ?: return service
        for (field in service.javaClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            if (!expectedType.isAssignableFrom(field.type)) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(service)
            }.getOrNull()
            if (value != null) return value
        }
        return service
    }

    private fun resolveSystemService(name: String): Any? = try {
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name)
    } catch (_: Throwable) {
        null
    }

    /** 在 [owner] 的字段或零参方法里找类型为 [typeName] 的实例。 */
    private fun findInstanceOfType(owner: Any, typeName: String): Any? {
        val type = runCatching {
            Class.forName(typeName, false, owner.javaClass.classLoader)
        }.getOrNull() ?: return null
        for (field in owner.javaClass.declaredFields) {
            if (!type.isAssignableFrom(field.type)) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(owner)
            }.getOrNull()
            if (value != null) return value
        }
        for (method in owner.javaClass.methods) {
            if (method.parameterCount != 0 || !type.isAssignableFrom(method.returnType)) continue
            val value = runCatching { method.invoke(owner) }.getOrNull()
            if (value != null) return value
        }
        return null
    }

    fun clearAllPidFreezeRecords() {
        pidFreezeLock.lock()
        try {
            uidPidFreezeTable.clear()
            recentTombstoneReasons.clear()
            Logger.info("清除冻结记录")
        } finally {
            pidFreezeLock.unlock()
        }
    }

    /**
     * 热重载卸载前关闭动态壁纸刷新线程并清空运行期缓存，避免旧代线程与 ClassLoader 驻留。
     */
    fun onHotReloading() {
        val executorToShutdown: java.util.concurrent.ExecutorService?
        synchronized(wallpaperExecutorLock) {
            hotReloading = true
            executorToShutdown = wallpaperRefreshExecutor
            wallpaperRefreshExecutor = null
        }
        try { executorToShutdown?.shutdownNow() } catch (_: Throwable) {}
        cachedLiveWallpaperPackages = emptySet()
        lastLiveWallpaperRefreshMs = 0L
        liveWallpaperRefreshInFlight.set(false)
        clearPushState()
        widgetBoundCache.clear()
        appLabelCache.clear()
        processCacheByName.clear()
        lastToFrontPackage = ""
        pidFreezeLock.lock()
        try {
            uidPidFreezeTable.clear()
            recentTombstoneReasons.clear()
        } finally {
            pidFreezeLock.unlock()
        }
    }
}
