package io.github.wmdhs12138.millet.system

import io.github.wmdhs12138.millet.core.ActiveImeTracker
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.PrefsKeys
import io.github.wmdhs12138.millet.core.ServiceRoleProtection
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 让「强制冻结（forceFreezeSet）」在 vivo 上真正生效。
 *
 * OriginOS 的冻结入口由 `FreezerManager` / `FreezerHandle` 统一执行；
 * 本桥使用 `FreezerHandle.Owner.TEST`（`checkForceFreezePermission` 允许）向
 * `FreezerManager.forceFreeze` 下发强制冻结，绕过 vivo 的软拦截但走官方 cgroup 流程。
 * 只在 `SystemState.isFreezerReady` 后执行，所有调用都在后台线程。
 */
object ForceFreezeBridge {

    private const val FORCE_FREEZE_REASON = "VMillet force freeze"

    /** 已完成下发裁决的名单；前台暂缓与原生拒绝不记为完成。 */
    @Volatile
    private var lastApplied: Set<String> = emptySet()

    @Volatile
    private var hotReloading: Boolean = false

    private val applying = AtomicBoolean(false)
    private val dualScreenOffRunning = AtomicBoolean(false)
    private val workerLock = Any()
    private val activeWorkers = LinkedHashSet<Thread>()

    fun onHotReloading() {
        hotReloading = true
        val workers = synchronized(workerLock) {
            activeWorkers.toList()
        }
        val current = Thread.currentThread()
        for (worker in workers) {
            if (worker !== current) {
                try { worker.interrupt() } catch (_: Throwable) {}
            }
        }
        for (worker in workers) {
            if (worker !== current) {
                try { worker.join(150L) } catch (_: Throwable) {}
            }
        }
        synchronized(workerLock) {
            activeWorkers.clear()
        }
        lastApplied = emptySet()
    }

    private fun startTrackedDaemonWorker(name: String, block: () -> Unit): Boolean {
        val worker = Thread({
            val self = Thread.currentThread()
            try {
                if (!hotReloading) {
                    block()
                }
            } finally {
                synchronized(workerLock) {
                    activeWorkers.remove(self)
                }
            }
        }, name).apply {
            isDaemon = true
        }
        synchronized(workerLock) {
            if (hotReloading) return false
            activeWorkers.add(worker)
        }
        worker.start()
        return true
    }

    /** 名单变化、冻结器就绪或息屏兜底时触发一次异步下发。 */
    fun applyAsync(force: Boolean = false, checkAudioGps: Boolean = false) {
        if (hotReloading || !SystemState.isFreezerReady || !VivoFreezeHooks.isBootCompleted()) return
        val snapshot = PrefReader.systemPrefs.forceFreezeSet
        if (snapshot.isEmpty()) {
            lastApplied = emptySet()
            return
        }
        if (!force && snapshot == lastApplied) return
        if (!applying.compareAndSet(false, true)) return

        val started = startTrackedDaemonWorker("VMillet-ForceFreeze") {
            try {
                while (!hotReloading) {
                    val target = PrefReader.systemPrefs.forceFreezeSet
                    if (target.isEmpty()) {
                        lastApplied = emptySet()
                        break
                    }
                    if (applyNow(target)) {
                        lastApplied = target
                    }
                    // 执行期间名单再次变化则追赶一轮，避免丢最后一次更新
                    if (hotReloading || PrefReader.systemPrefs.forceFreezeSet == target) break
                }
            } catch (t: Throwable) {
                if (!hotReloading) Logger.error("强制冻结下发异常", t)
            } finally {
                applying.set(false)
            }
        }
        if (!started) {
            applying.set(false)
        }
    }

    private fun applyNow(target: Set<String>): Boolean {
        if (!SystemState.isFreezerReady || !VivoFreezeHooks.isBootCompleted()) return false
        var frozen = 0
        var skipped = 0
        var complete = true
        val prefs = PrefReader.systemPrefs
        for (policyTarget in target) {
            if (hotReloading) return false
            val (pkg, userId) = AppUidUtils.decodeQueryTarget(policyTarget)
            if (pkg == PrefsKeys.MODULE_PACKAGE) {
                skipped++
                continue
            }
            if (pkg !in AppUidUtils.policyPackagesForUser(target, userId)) {
                skipped++
                continue
            }
            if (userId == AppUidUtils.DUAL_APP_USER_ID && !prefs.freezeDualApp) {
                skipped++
                continue
            }
            val uid = if (userId == AppUidUtils.DUAL_APP_USER_ID) {
                SystemState.getDualPackageUid(pkg)
            } else {
                SystemState.getPackageUid(pkg)
            }
            if (!AppUidUtils.isManagedAppUid(uid) || AppUidUtils.userIdOf(uid) != userId) {
                complete = false
                Logger.info("强制冻结 $policyTarget 未解析到目标用户UID")
                continue
            }
            val uidPackages = SystemState.getPackagesForUidBlocking(uid).ifEmpty { listOf(pkg) }
            if (AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, uidPackages, uid) ||
                SystemState.isSystemAppUid(uid) ||
                SystemState.isUidFrozen(uid)
            ) {
                skipped++
                continue
            }
            var protection = ServiceRoleProtection.NONE
            for (candidate in uidPackages) {
                val role = ActiveImeTracker.resolveServiceRoleProtection(SystemState.systemContext, candidate, uid)
                if (role.blocksFreeze) {
                    protection = role
                    break
                }
            }
            if (protection.blocksFreeze) {
                if (protection == ServiceRoleProtection.UNKNOWN) complete = false
                skipped++
                continue
            }
            // 前台可见是唯一硬闸：冻结前台进程会导致界面无响应。解码器与灵动岛属于软保护。
            if (uidPackages.any { SystemState.isPackageCurrentlyForeground(it) }) {
                complete = false
                skipped++
                continue
            }
            val targetPkg = uidPackages.firstOrNull() ?: pkg
            val ok = VivoFreezer.forceFreezeUid(uid, targetPkg, FORCE_FREEZE_REASON)
            if (ok) {
                frozen++
                runCatching { PostFreezeCompactor.onUidsFrozen(listOf(uid)) }
            } else {
                complete = false
                Logger.info("强制冻结 $policyTarget($uid) 未被 vivo 冻结器接受")
            }
        }
        if (frozen > 0 || skipped > 0) {
            Logger.alwaysInfo("强制冻结下发: 原生确认=$frozen, 跳过=$skipped, 名单=${target.size}, 完成=$complete")
        }
        return complete
    }

    /**
     * 息屏双开冻结兜底：扫描 /proc 中处于 user 999 的进程，主动下发冻结。
     */
    fun freezeDualAppsOnScreenOffAsync() {
        if (hotReloading) return
        val prefs = PrefReader.systemPrefs
        if (!prefs.freezeDualApp || !SystemState.isFreezerReady) return
        if (!dualScreenOffRunning.compareAndSet(false, true)) return
        val started = startTrackedDaemonWorker("VMillet-DualScrOff") {
            try {
                val dualUids = collectRunningDualAppUids()
                if (dualUids.isEmpty() || hotReloading) return@startTrackedDaemonWorker
                val latestPrefs = PrefReader.systemPrefs
                if (!latestPrefs.freezeDualApp) return@startTrackedDaemonWorker
                var frozen = 0
                var skipped = 0
                for (uid in dualUids) {
                    if (hotReloading) return@startTrackedDaemonWorker
                    if (SystemState.isUidFrozen(uid)) {
                        skipped++
                        continue
                    }
                    val uidPackages = SystemState.getPackagesForUidBlocking(uid)
                    val pkg = uidPackages.firstOrNull() ?: run {
                        skipped++
                        continue
                    }
                    if (AppUidUtils.containsAnyPolicyTarget(latestPrefs.whiteAppSet, uidPackages, uid) ||
                        SystemState.isSystemAppUid(uid) ||
                        uidPackages.any {
                            ActiveImeTracker.isProtectedSystemServiceApp(
                                SystemState.systemContext, it, latestPrefs, uid,
                            ) || SystemState.isPackageCurrentlyForeground(it)
                        }
                    ) {
                        skipped++
                        continue
                    }
                    val inForce = AppUidUtils.containsAnyPolicyTarget(latestPrefs.forceFreezeSet, uidPackages, uid)
                    if (!inForce &&
                        AppUidUtils.containsAnyPolicyTarget(latestPrefs.notFreezeWhenHasFgsSet, uidPackages, uid) &&
                        SystemState.checkAppFgService(uid)
                    ) {
                        skipped++
                        continue
                    }
                    if (!inForce && HardwareCodecGuard.hasActiveLowLatencyCodec(uid)) {
                        skipped++
                        continue
                    }
                    if (VivoFreezer.forceFreezeUid(uid, pkg, "VMillet DualScrOff")) {
                        frozen++
                    } else {
                        skipped++
                    }
                }
                if (frozen > 0) {
                    Logger.alwaysInfo("息屏双开兜底冻结完成: 已冻结=$frozen, 跳过=$skipped")
                } else {
                    Logger.info("息屏双开兜底未冻结: dual=${dualUids.size}, skipped=$skipped")
                }
            } catch (t: Throwable) {
                if (!hotReloading) Logger.error("息屏双开冻结异常", t)
            } finally {
                dualScreenOffRunning.set(false)
            }
        }
        if (!started) {
            dualScreenOffRunning.set(false)
        }
    }

    private fun collectRunningDualAppUids(): Set<Int> {
        val result = LinkedHashSet<Int>()
        val procEntries = File("/proc").listFiles() ?: return result
        for (entry in procEntries) {
            val name = entry.name
            if (name.isEmpty() || !name[0].isDigit()) continue
            val pid = name.toIntOrNull() ?: continue
            val uid = SystemState.readUidFromProcStatus(pid)
            if (AppUidUtils.isDualAppUid(uid)) {
                result.add(uid)
            }
        }
        return result
    }

    /**
     * 唤醒窗口收尾用的单 UID 原生冻结（仅用于：窗口存在、策略仍命中、应用不可见、当前未冻结）。
     *
     * @return 原生是否确认冻结
     */
    internal fun freezeSingleUid(uid: Int, reason: String): Boolean {
        if (!SystemState.isFreezerReady) {
            Logger.alwaysWarn("唤醒窗口冻结 $uid 跳过: 冻结器未就绪")
            return false
        }
        val pkg = SystemState.getPackagesForUidBlocking(uid).firstOrNull()
            ?: SystemState.getPackageNameForUid(uid)
        if (pkg.isNullOrEmpty()) {
            Logger.alwaysWarn("唤醒窗口冻结 $uid 跳过: 未解析到包名")
            return false
        }
        val ok = VivoFreezer.forceFreezeUid(uid, pkg, reason)
        if (ok) {
            runCatching { PostFreezeCompactor.onUidsFrozen(listOf(uid)) }
        } else {
            Logger.alwaysWarn("唤醒窗口冻结 $uid 失败（vivo 冻结器拒绝）")
        }
        return ok
    }
}
