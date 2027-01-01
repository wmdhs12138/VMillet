package io.github.wmdhs12138.millet.system

import android.os.Process
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import io.github.wmdhs12138.millet.core.ActiveImeTracker
import io.github.wmdhs12138.millet.core.AppGateContext
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.FreezeReasonClassifier
import io.github.wmdhs12138.millet.core.GateDecision
import io.github.wmdhs12138.millet.core.GateReason
import io.github.wmdhs12138.millet.core.HookMode
import io.github.wmdhs12138.millet.core.HookSpec
import io.github.wmdhs12138.millet.core.InterceptRule
import io.github.wmdhs12138.millet.core.KillProtectionPolicy
import io.github.wmdhs12138.millet.core.KillProtectionTier
import io.github.wmdhs12138.millet.core.LogThrottle
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.ProcessNeverFreezePolicy
import io.github.wmdhs12138.millet.core.ServiceRoleProtection
import io.github.wmdhs12138.millet.core.ThawGateVerdict
import io.github.wmdhs12138.millet.core.UnifiedHookParam
import io.github.wmdhs12138.millet.core.VersionGate
import io.github.wmdhs12138.millet.core.XReflect
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * vivo OriginOS 冻结栈（fast_freezer）闸门与统计 Hook。
 *
 * 覆盖调用链：
 * - `FreezerManager.freeze` / `forceFreeze`（记录路径，按 uid+pkg）
 * - `FreezerManager.freezeProcess`（FAST 路径，按 ProcessInfo，不产生 FreezeRecord）
 * - `FreezerManager.thaw` / `forceThaw` / `thawProcess`
 * - `FreezeRecord.doFreeze` / `doThaw`（兜底）
 * - `Process.setProcessFrozen`（最底层，所有路径最终都落到 cgroup 冻结 / 解冻）
 *
 * 策略：`GateDecision` 纯函数裁决，Hook 回调只读内存快照；
 * 解冻拦截默认保守（沿用配置开关），统计在 `Process.setProcessFrozen` 成功后统一记账。
 */
object VivoFreezeHooks {

    private const val CLS_MANAGER = "com.vivo.services.freezer.FreezerManager"
    private const val CLS_OWNER = "com.vivo.services.freezer.FreezerHandle\$Owner"
    private const val CLS_PARAMS = "com.vivo.services.freezer.FreezerHandle\$Params"
    private const val CLS_RECORD = "com.vivo.services.freezer.FreezeRecord"
    private const val CLS_REQUEST = "com.vivo.services.freezer.FreezeRequest"
    private const val CLS_PROCESS_INFO = "com.vivo.services.rms.appmng.ProcessInfo"
    private const val CLS_PROCESS = "android.os.Process"
    private const val CLS_RMS_KILL_SKIP = "com.vivo.services.rms.RmsKillingSkipServer"
    private const val CLS_VIVO_AMS_IMPL = "com.android.server.am.VivoAmsImpl"
    private const val CLS_SYSTEM_SERVICE_MANAGER = "com.android.server.SystemServiceManager"
    private const val CLASS_AMS = "com.android.server.am.ActivityManagerService"

    private const val INT = "int"
    private const val LONG = "long"
    private const val BOOL = "boolean"

    private val sideEffectsDone = AtomicBoolean(false)
    private val sideEffectsScheduled = AtomicBoolean(false)
    @Volatile private var bootCompleted = false
    @Volatile private var gateArmed = false

    // ==================== Hook 规格 ====================

    /** V2: FreezerManager.freeze(Owner, Params, uid, pkg, duration, resFlags) */
    fun buildFreezeHook(): HookSpec = HookSpec(
        id = "V2",
        name = "FreezerManager#freeze",
        targetClass = CLS_MANAGER,
        methodName = "freeze",
        paramTypes = listOf(
            CLS_OWNER, CLS_PARAMS,
            Int::class.javaPrimitiveType!!, String::class.java,
            Long::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val uid = param.args.getOrNull(2) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(3) as? String
            if (blockedFreeze(uid, pkg, "owner:${ownerName(param.args.getOrNull(0))}") != null) {
                param.result = false
            }
        },
        after = { param ->
            if (param.throwable == null && param.result == true) {
                val uid = param.args.getOrNull(2) as? Int ?: return@HookSpec
                onUidFrozen(uid)
            }
        },
    )

    /** V3: FreezerManager.forceFreeze(Owner, Params, uid, pkg, duration) */
    fun buildForceFreezeHook(): HookSpec = HookSpec(
        id = "V3",
        name = "FreezerManager#forceFreeze",
        targetClass = CLS_MANAGER,
        methodName = "forceFreeze",
        paramTypes = listOf(
            CLS_OWNER, CLS_PARAMS,
            Int::class.javaPrimitiveType!!, String::class.java,
            Long::class.javaPrimitiveType!!,
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val uid = param.args.getOrNull(2) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(3) as? String
            if (blockedFreeze(uid, pkg, "force:${ownerName(param.args.getOrNull(0))}") != null) {
                param.result = false
            }
        },
        after = { param ->
            if (param.throwable == null && param.result == true) {
                val uid = param.args.getOrNull(2) as? Int ?: return@HookSpec
                onUidFrozen(uid)
            }
        },
    )

    /** V4: FreezerManager.freezeProcess(ProcessInfo) —— FAST 路径（无 FreezeRecord）。 */
    fun buildFreezeProcessHook(): HookSpec = HookSpec(
        id = "V4",
        name = "FreezerManager#freezeProcess",
        targetClass = CLS_MANAGER,
        methodName = "freezeProcess",
        paramTypes = listOf(CLS_PROCESS_INFO),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val info = param.args.getOrNull(0) ?: return@HookSpec
            val uid = VivoFreezer.uidOfInfo(info)
            val pkg = VivoFreezer.pkgOfInfo(info)
            if (blockedFreeze(uid, pkg, "fast_freeze") != null) {
                param.returnEarly(null)
                return@HookSpec
            }
            val pid = VivoFreezer.pidOfInfo(info)
            val processName = VivoFreezer.procNameOfInfo(info) ?: resolveProcessNameByPid(pid)
            if (blockedProcessFreeze(uid, pkg, processName, "fast_freeze")) {
                param.returnEarly(null)
            }
        },
        after = { param ->
            if (param.throwable == null) {
                val info = param.args.getOrNull(0) ?: return@HookSpec
                val uid = VivoFreezer.uidOfInfo(info)
                if (uid > 0) onUidFrozen(uid)
            }
        },
    )

    /** V5: FreezerManager.thaw(Owner, uid, pkg, thawReason) */
    fun buildThawWithReasonHook(): HookSpec = HookSpec(
        id = "V5",
        name = "FreezerManager#thaw(reason)",
        targetClass = CLS_MANAGER,
        methodName = "thaw",
        paramTypes = listOf(
            CLS_OWNER, Int::class.javaPrimitiveType!!, String::class.java, String::class.java,
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(2) as? String
            val reason = (param.args.getOrNull(3) as? String)?.takeIf { it.isNotBlank() } ?: "unknown"
            if (blockedThaw(uid, pkg, reason) != null) {
                param.result = false
            }
        },
        after = { param ->
            if (param.throwable == null && param.result == true) {
                val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
                if (!VivoFreezer.isUidFrozen(uid)) onUidThawed(uid)
            }
        },
    )

    /** V6: FreezerManager.thaw(Owner, uid, pkg) —— 无 reason 重载。 */
    fun buildThawNoReasonHook(): HookSpec = HookSpec(
        id = "V6",
        name = "FreezerManager#thaw",
        targetClass = CLS_MANAGER,
        methodName = "thaw",
        paramTypes = listOf(CLS_OWNER, Int::class.javaPrimitiveType!!, String::class.java),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(2) as? String
            if (blockedThaw(uid, pkg, "unknown") != null) {
                param.result = false
            }
        },
        after = { param ->
            if (param.throwable == null && param.result == true) {
                val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
                if (!VivoFreezer.isUidFrozen(uid)) onUidThawed(uid)
            }
        },
    )

    /** V7: FreezerManager.forceThaw(Owner, uid, pkg, thawReason) */
    fun buildForceThawHook(): HookSpec = HookSpec(
        id = "V7",
        name = "FreezerManager#forceThaw",
        targetClass = CLS_MANAGER,
        methodName = "forceThaw",
        paramTypes = listOf(
            CLS_OWNER, Int::class.javaPrimitiveType!!, String::class.java, String::class.java,
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
            val pkg = param.args.getOrNull(2) as? String
            val reason = (param.args.getOrNull(3) as? String)?.takeIf { it.isNotBlank() } ?: "unknown"
            if (blockedThaw(uid, pkg, reason) != null) {
                param.result = false
            }
        },
        after = { param ->
            if (param.throwable == null && param.result == true) {
                val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
                if (!VivoFreezer.isUidFrozen(uid)) onUidThawed(uid)
            }
        },
    )

    /** V8: FreezerManager.thawProcess(ProcessInfo) */
    fun buildThawProcessHook(): HookSpec = HookSpec(
        id = "V8",
        name = "FreezerManager#thawProcess",
        targetClass = CLS_MANAGER,
        methodName = "thawProcess",
        paramTypes = listOf(CLS_PROCESS_INFO),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val info = param.args.getOrNull(0) ?: return@HookSpec
            if (blockedThaw(VivoFreezer.uidOfInfo(info), VivoFreezer.pkgOfInfo(info), "thaw_process") != null) {
                param.returnEarly(null)
            }
        },
        after = { param ->
            if (param.throwable == null) {
                val info = param.args.getOrNull(0) ?: return@HookSpec
                val uid = VivoFreezer.uidOfInfo(info)
                if (uid > 0 && !VivoFreezer.isUidFrozen(uid)) onUidThawed(uid)
            }
        },
    )

    /** V9: android.os.Process.setProcessFrozen(pid, uid, frozen) —— 最终落点与统计源。 */
    fun buildProcessSetFrozenHook(): HookSpec = HookSpec(
        id = "V9",
        name = "Process#setProcessFrozen",
        targetClass = CLS_PROCESS,
        methodName = "setProcessFrozen",
        paramTypes = listOf(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            Boolean::class.javaPrimitiveType!!,
        ),
        mode = HookMode.BEFORE_AND_AFTER,
        before = { param ->
            val pid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
            val frozen = param.args.getOrNull(2) as? Boolean ?: return@HookSpec
            if (!frozen || uid < 10000) return@HookSpec
            val processName = resolveProcessNameByPid(pid)
            val pkg = processName?.substringBefore(':')?.takeIf { it.isNotBlank() }
                ?: SystemState.getPackageNameForUid(uid)
            if (blockedFreeze(uid, pkg, "set_process_frozen") != null) {
                param.returnEarly(null)
                return@HookSpec
            }
            if (blockedProcessFreeze(uid, pkg, processName, "set_process_frozen")) {
                param.returnEarly(null)
            }
        },
        after = { param ->
            if (param.throwable != null) return@HookSpec
            val pid = param.args.getOrNull(0) as? Int ?: return@HookSpec
            val uid = param.args.getOrNull(1) as? Int ?: return@HookSpec
            val frozen = param.args.getOrNull(2) as? Boolean ?: return@HookSpec
            VivoFreezer.onProcessFrozen(pid, uid, frozen)
            if (uid < 10000) return@HookSpec
            if (!isOperationalReady()) return@HookSpec
            val pkg = resolvePkgByPid(pid) ?: SystemState.getPackageNameForUid(uid)
            val reason = VivoFreezer.currentThawReason()
                ?: if (frozen) (VivoFreezer.currentOwnerName() ?: "vivo_freeze") else "vivo_thaw"
            if (frozen) {
                FreezeStatsRecorder.recordFreeze(uid, reason, pkg, onlyIfNotFrozen = true)
            } else {
                FreezeStatsRecorder.recordThaw(uid, reason, pkg)
            }
        },
    )

    /** V10: FreezeRecord.doFreeze(FreezeRequest, boolean) —— 记录级兜底闸门。 */
    fun buildRecordDoFreezeHook(): HookSpec = HookSpec(
        id = "V10",
        name = "FreezeRecord#doFreeze",
        targetClass = CLS_RECORD,
        methodName = "doFreeze",
        paramTypes = listOf(CLS_REQUEST, Boolean::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        before = { param ->
            val record = param.thisObject ?: return@HookSpec
            val uid = XReflect.getIntFieldOr(record, "uid", default = -1)
            val pkg = runCatching { XReflect.getObjectField(record, "pkgName") as? String }.getOrNull()
            val reason = "record:${VivoFreezer.currentOwnerName() ?: "vivo"}"
            if (blockedFreeze(uid, pkg, reason) != null) {
                param.result = false
            }
        },
    )

    /** V11: FreezeRecord.doThaw(Owner, boolean) —— 记录级解冻兜底闸门。 */
    fun buildRecordDoThawHook(): HookSpec = HookSpec(
        id = "V11",
        name = "FreezeRecord#doThaw",
        targetClass = CLS_RECORD,
        methodName = "doThaw",
        paramTypes = listOf(CLS_OWNER, Boolean::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        before = { param ->
            val record = param.thisObject ?: return@HookSpec
            val uid = XReflect.getIntFieldOr(record, "uid", default = -1)
            val pkg = runCatching { XReflect.getObjectField(record, "pkgName") as? String }.getOrNull()
            val reason = runCatching { XReflect.getObjectField(record, "thawReason") as? String }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "unknown reason" } ?: "unknown"
            if (blockedThaw(uid, pkg, reason) != null) {
                param.result = false
            }
        },
    )

    /** V12: vivo RMS 查杀跳过入口。 */
    fun buildRmsKillSkipHook(): HookSpec = HookSpec(
        id = "V12",
        name = "RmsKillingSkipServer#isPkgCanBeKilledForRms",
        targetClass = CLS_RMS_KILL_SKIP,
        methodName = "isPkgCanBeKilledForRms",
        paramTypes = listOf(String::class.java, Int::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        before = { param ->
            if (!isOperationalReady()) return@HookSpec
            val pkg = param.args.getOrNull(0) as? String ?: return@HookSpec
            val uid = VivoFreezer.uidOfPackage(pkg)
            if (uid < 10000) return@HookSpec
            val prefs = PrefReader.systemPrefs
            val tier = killProtectionTier(prefs, uid, pkg)
            if (tier == KillProtectionTier.NONE) return@HookSpec
            if (tier == KillProtectionTier.SOFT &&
                !SoftKillProtectionGuard.shouldBlockSoft(SystemClock.elapsedRealtime())
            ) return@HookSpec
            if (prefs.freezeStats) FreezeStatsRecorder.recordKillBlocked(uid, "RmsKillingSkipServer", pkg)
            if (prefs.isLog) Logger.debug("阻止 RMS 查杀受保护应用: $pkg($uid)")
            param.result = false
        },
    )

    /**
     * V16: vivo RMS 的包级强制停止执行入口。
     *
     * V12 只覆盖 `RmsKillingSkipServer.isPkgCanBeKilledForRms` 这一策略判定；
     * 一键清理/异常清理若直接调用 `VivoAmsImpl.forceStopPackageByRms`，需要这里兜底。
     * 保护范围与 V12 一致：whiteAppSet 硬保护；forceFreezeSet 中已冻结应用的软保护。
     */
    fun buildVivoForceStopByRmsHook(): HookSpec = HookSpec(
        id = "V16",
        name = "VivoAmsImpl#forceStopPackageByRms",
        targetClass = CLS_VIVO_AMS_IMPL,
        methodName = "forceStopPackageByRms",
        paramTypes = listOf(
            String::class.java,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Boolean::class.javaPrimitiveType!!,
        ),
        mode = HookMode.BEFORE,
        before = { param ->
            if (!isOperationalReady()) return@HookSpec
            val pkg = param.args.getOrNull(0) as? String ?: return@HookSpec
            val uid = VivoFreezer.uidOfPackage(pkg)
            if (uid < 10000) return@HookSpec
            val prefs = PrefReader.systemPrefs
            val tier = killProtectionTier(prefs, uid, pkg)
            if (tier == KillProtectionTier.NONE) return@HookSpec
            if (tier == KillProtectionTier.SOFT &&
                !SoftKillProtectionGuard.shouldBlockSoft(SystemClock.elapsedRealtime())
            ) return@HookSpec
            if (prefs.freezeStats) {
                FreezeStatsRecorder.recordKillBlocked(uid, "VivoAmsImpl.forceStopPackageByRms", pkg)
            }
            if (prefs.isLog) Logger.debug("阻止 RMS 包级强杀受保护应用: $pkg($uid)")
            param.blockSafely()
        },
    )

    /**
     * V17: vivo RMS 的批量 PID 强杀执行入口。
     *
     * V12 只拦策略判定、V16 只拦包级强杀；RMS 也会把一批 pid 交给
     * `killProcessByRms` 直接执行。这里按 uid 过滤掉受保护的应用进程（含系统应用），其余进程继续交给原生，
     * 避免为了一个白名单进程阻断整批清理。
     */
    fun buildVivoKillProcessByRmsHook(): HookSpec = HookSpec(
        id = "V17",
        name = "VivoAmsImpl#killProcessByRms",
        targetClass = CLS_VIVO_AMS_IMPL,
        methodName = "killProcessByRms",
        paramTypes = listOf(
            IntArray::class.java,
            IntArray::class.java,
            String::class.java,
            Boolean::class.javaPrimitiveType!!,
        ),
        mode = HookMode.BEFORE,
        before = { param ->
            if (!isOperationalReady()) return@HookSpec
            val pids = param.args.getOrNull(0) as? IntArray ?: return@HookSpec
            val adjs = param.args.getOrNull(1) as? IntArray ?: return@HookSpec
            if (pids.isEmpty() || pids.size != adjs.size) return@HookSpec
            val prefs = PrefReader.systemPrefs
            val keptPids = ArrayList<Int>(pids.size)
            val keptAdjs = ArrayList<Int>(adjs.size)
            var changed = false
            for (i in pids.indices) {
                val pid = pids[i]
                val uid = uidForPid(pid)
                val tier = if (uid >= 10000) killProtectionTier(prefs, uid, null) else KillProtectionTier.NONE
                val block = tier == KillProtectionTier.HARD ||
                    (tier == KillProtectionTier.SOFT &&
                        SoftKillProtectionGuard.shouldBlockSoft(SystemClock.elapsedRealtime()))
                if (block) {
                    changed = true
                    val packages = SystemState.getPackagesForUid(uid).joinToString(",")
                    if (prefs.freezeStats) {
                        FreezeStatsRecorder.recordKillBlocked(
                            uid,
                            "VivoAmsImpl.killProcessByRms",
                            packages,
                        )
                    }
                    if (prefs.isLog) Logger.debug("阻止 RMS 进程强杀受保护应用: $packages($uid)")
                    continue
                }
                keptPids.add(pid)
                keptAdjs.add(adjs[i])
            }
            if (!changed) return@HookSpec
            if (keptPids.isEmpty()) {
                param.result = false
                return@HookSpec
            }
            param.args[0] = keptPids.toIntArray()
            param.args[1] = keptAdjs.toIntArray()
        },
    )

    private val getUidForPidMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            Class.forName("android.os.Process")
                .getDeclaredMethod("getUidForPid", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private fun uidForPid(pid: Int): Int {
        if (pid <= 0) return -1
        val viaProcess = runCatching {
            (getUidForPidMethod?.invoke(null, pid) as? Int) ?: -1
        }.getOrDefault(-1)
        if (viaProcess > 0) return viaProcess
        return runCatching {
            File("/proc/$pid/status").readLines()
                .firstOrNull { it.startsWith("Uid:") }
                ?.substringAfter("Uid:")
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.firstOrNull()
                ?.toIntOrNull()
                ?: -1
        }.getOrDefault(-1)
    }

    /**
     * 查杀保护分级：whiteAppSet 硬保护；forceFreezeSet 中已冻结的应用软保护。
     */
    private fun killProtectionTier(
        prefs: io.github.wmdhs12138.millet.core.PrefsSnapshot,
        uid: Int,
        pkg: String?,
    ): KillProtectionTier {
        if (uid < 10000) return KillProtectionTier.NONE
        val packages = SystemState.resolvePackagesForUid(uid, pkg)
        if (packages.isEmpty()) return KillProtectionTier.NONE
        val inWhite = AppUidUtils.containsAnyPolicyTarget(prefs.whiteAppSet, packages, uid)
        val inForceFreeze = AppUidUtils.containsAnyPolicyTarget(prefs.forceFreezeSet, packages, uid)
        val frozen = inForceFreeze && SystemState.isUidFrozen(uid)
        return KillProtectionPolicy.resolve(uid, inWhite, inForceFreeze, frozen)
    }


    /** S21_WAKELOCK: 冻结应用不得持有新 WakeLock（AOSP 通用）。 */
    fun buildWakeLockHook(): HookSpec = HookSpec(
        id = "S21_WAKELOCK",
        name = "PowerManagerService#acquireWakeLockInternal",
        targetClass = "com.android.server.power.PowerManagerService",
        methodName = "acquireWakeLockInternal",
        paramTypes = listOf(
            android.os.IBinder::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            String::class.java,
            android.os.WorkSource::class.java,
            String::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            "android.os.IWakeLockCallback",
        ),
        mode = HookMode.BEFORE,
        before = { param ->
            if ((param.method as? java.lang.reflect.Method)?.returnType != Void.TYPE) return@HookSpec
            if (!isOperationalReady()) return@HookSpec
            val uid = param.args.getOrNull(7) as? Int ?: return@HookSpec
            if (uid > 10000 && SystemState.isUidFrozen(uid)) {
                param.result = null
                if (PrefReader.systemPrefs.isLog) {
                    Logger.debug("阻止已冻结应用申请 WakeLock: UID=$uid")
                }
            }
        },
    )

    /**
     * S71：SystemServiceManager#startBootPhase 达到 PHASE_BOOT_COMPLETED(1000) 时
     * 才执行启动期副作用。onSystemServerStarting 阶段所有系统服务尚未注册，
     * 早期访问 WallpaperManager / PowerManager 等会污染进程级 service cache。
     */
    fun buildBootPhaseHook(): HookSpec = HookSpec(
        id = "S71_BOOT_PHASE",
        name = "SystemServiceManager#startBootPhase",
        targetClass = CLS_SYSTEM_SERVICE_MANAGER,
        methodName = "startBootPhase",
        paramTypes = emptyList(),
        paramResolver = { _, clazz ->
            clazz.declaredMethods
                .filter { it.name == "startBootPhase" }
                .maxByOrNull { it.parameterCount }
                ?.parameterTypes
                ?.toList()
        },
        mode = HookMode.AFTER,
        successLog = "系统启动完成阶段观测点注册成功",
        after = { param ->
            val phase = param.args.lastOrNull() as? Int ?: return@HookSpec
            if (phase == 1000) onBootCompleted()
        },
    )

    /** S72：finishBooting 兜底触发启动期副作用（若 S71 因 ROM 改动未命中）。 */
    fun buildFinishBootingHook(): HookSpec = HookSpec(
        id = "S72_FINISH_BOOTING",
        name = "ActivityManagerService#finishBooting",
        targetClass = CLASS_AMS,
        methodName = "finishBooting",
        paramTypes = emptyList(),
        mode = HookMode.AFTER,
        successLog = "系统启动完成兜底观测点注册成功",
        after = { onBootCompleted() },
    )

    fun buildSpecs(): List<HookSpec> = listOf(
        buildFreezeHook(),
        buildForceFreezeHook(),
        buildFreezeProcessHook(),
        buildThawWithReasonHook(),
        buildThawNoReasonHook(),
        buildForceThawHook(),
        buildThawProcessHook(),
        buildProcessSetFrozenHook(),
        buildRecordDoFreezeHook(),
        buildRecordDoThawHook(),
        buildRmsKillSkipHook(),
        buildVivoForceStopByRmsHook(),
        buildVivoKillProcessByRmsHook(),
        buildWakeLockHook(),
        buildBootPhaseHook(),
        buildFinishBootingHook(),
    ) + VivoCloudHooks.buildSpecs() + VivoKeepAliveSync.buildSpecs()

    // ==================== 就绪副作用 ====================

    /**
     * FreezerManager 就绪且 systemContext 可用时执行一次启动期副作用：
     * 注册亮灭屏/统计接收器、回填 /proc 冻结状态、刷新策略快照等。
     * 可能被 V1 与 S11（AMS setSystemProcess）多次触发，内部用标志保证只执行一次。
     */
    fun onFrameworkReadyMaybe(alreadyBootCompleted: Boolean = false) {
        if (VivoFreezer.manager == null) return
        // 冷启动必须等 startBootPhase(1000)；热重载场景由 ModernHookEntry 显式传入 true。
        // 注意：sys.boot_completed 在软重启时不会清零，不能用来判断本次 system_server 是否已启动完成。
        if (alreadyBootCompleted) {
            bootCompleted = true
        }
        if (!bootCompleted) return
        if (!SystemState.isFreezerReady) {
            SystemState.isFreezerReady = true
        }
        scheduleSideEffects()
    }

    private fun onBootCompleted() {
        if (!bootCompleted) {
            bootCompleted = true
            Logger.alwaysWarn("系统启动完成阶段命中，安排 vivo 冻结器副作用")
        }
        if (VivoFreezer.manager != null && !SystemState.isFreezerReady) {
            SystemState.isFreezerReady = true
        }
        scheduleSideEffects()
    }

    /** 仅 boot phase 1000 之后、且 FreezerManager 已就绪时安排启动期副作用。 */
    private fun scheduleSideEffects() {
        if (!SystemState.isFreezerReady) return
        if (!bootCompleted) return
        if (sideEffectsDone.get()) return
        if (!sideEffectsScheduled.compareAndSet(false, true)) return
        val action = Runnable {
            sideEffectsScheduled.set(false)
            runSideEffectsNow()
        }
        val looper = Looper.getMainLooper()
        // 主 Looper 尚未创建时不能另开线程立即执行（那会在系统服务全部发布前跑副作用，
        // 曾导致 WallpaperManager.Globals 被过早初始化而 system_server 启动崩溃）。
        if (looper == null) {
            sideEffectsScheduled.set(false)
            return
        }
        Handler(looper).post(action)
    }

    private fun runSideEffectsNow() {
        if (!SystemState.isFreezerReady || !bootCompleted) return
        val ctx = SystemState.systemContext ?: return
        if (!sideEffectsDone.compareAndSet(false, true)) return
        runCatching { BroadcastAndDozeHooks.registerScreenStatusReceiver(ctx) }
        runCatching {
            BroadcastAndDozeHooks.updateBatteryObservation(
                PrefReader.systemPrefs.isLog || PrefReader.systemPrefs.batteryChangeObserve
            )
        }
        runCatching { FreezeStatsRecorder.registerScreenReceiver(ctx) }
        runCatching { ModuleCleanupManager.registerUninstallReceiver(ctx) }
        runCatching { ForegroundState.start(ctx) }
        runCatching {
            if (SystemState.moduleLastUpdateTime == -1L) {
                @Suppress("DEPRECATION")
                SystemState.moduleLastUpdateTime =
                    ctx.packageManager.getPackageInfo(io.github.wmdhs12138.millet.core.PrefsKeys.MODULE_PACKAGE, 0).lastUpdateTime
            }
        }
        runCatching { ActiveImeTracker.warmUpAsync(ctx) }
        runCatching { SystemState.refreshLiveWallpaperCacheAsync(force = true) }
        runCatching { BroadcastAndDozeHooks.applyStartupSync() }
        runCatching { VivoCloudHooks.syncBlockingState(PrefReader.systemPrefs) }
        runCatching { BroadcastAndDozeHooks.scheduleMessageDozeSync() }
        runCatching { VivoKeepAliveSync.scheduleSync() }
        runCatching { MessageAppWakeWindow.installNetworkMonitor() }
        runCatching { ForceFreezeBridge.applyAsync(force = true) }
        runCatching { OomRetentionController.onConfigReloaded(PrefReader.systemPrefs) }
        runCatching { VivoFreezer.reseedFromProcAsync() }
        gateArmed = true
        Logger.alwaysWarn("vivo 冻结器就绪: manager=${VivoFreezer.manager?.javaClass?.name}")
    }

    fun onHotReloading() {
        sideEffectsDone.set(false)
        sideEffectsScheduled.set(false)
        gateArmed = false
        bootCompleted = false
        SoftKillProtectionGuard.onHotReloading()
    }

    /**
     * 闸门总开关：冷启动时等 boot phase 1000 且副作用跑完才启用；
     * 热重载通过 ModernHookEntry 传入 alreadyBootCompleted=true 重新武装。
     */
    fun isOperationalReady(): Boolean {
        return bootCompleted && SystemState.isFreezerReady && gateArmed
    }

    /** 是否已跨过 PHASE_BOOT_COMPLETED：给启动期副作用/广播注册做门禁。 */
    fun isBootCompleted(): Boolean = bootCompleted

    // ==================== 闸门与记账 ====================

    private fun buildSystemGateContext(
        uid: Int,
        pkg: String?,
        includeLiveForeground: Boolean = false,
    ): AppGateContext {
        val allPackages = SystemState.resolvePackagesForUid(uid, pkg)
        return AppGateContext(
            uid = uid,
            packageName = pkg ?: allPackages.firstOrNull(),
            packageNames = allPackages,
            isFreezerReady = SystemState.isFreezerReady,
            isUidFrozen = { SystemState.isUidFrozen(uid) },
            isCurrentlyForeground = {
                allPackages.any { SystemState.isPackageCurrentlyForegroundForThaw(it) } ||
                    (includeLiveForeground && VivoFreezer.isUidForeground(uid))
            },
            serviceRoleProvider = {
                var resolved = ServiceRoleProtection.NONE
                for (candidate in allPackages) {
                    val role = ActiveImeTracker.resolveServiceRoleProtection(
                        SystemState.systemContext, candidate, uid,
                    )
                    if (role.blocksFreeze) {
                        resolved = role
                        break
                    }
                }
                resolved
            },
            hasForegroundService = { SystemState.checkAppFgService(uid) },
            isActiveLiveWallpaper = { allPackages.any { SystemState.isActiveLiveWallpaper(uid, it) } },
            isActiveAutofillService = {
                allPackages.any { ActiveImeTracker.isActiveAutofillService(SystemState.systemContext, it, uid) }
            },
            isInActiveAutofillOrCredentialSession = {
                AutofillCredentialShield.isUidInActiveSession(uid, allPackages)
            },
            isActiveNetworkTransfer = {
                OnDemandDownloadShield.isActivelyTransferring(uid)
            },
            hasActiveLowLatencyCodec = {
                HardwareCodecGuard.hasActiveLowLatencyCodec(uid)
            },
            isForegroundBinderBound = { SystemState.isForegroundBinderBound(uid) },
            isWidgetApp = { allPackages.any { SystemState.isWidgetApp(uid, it) } },
            isPushWakeGrace = { SystemState.isPushWakeGraceActive(uid) },
        )
    }

    private fun blockedFreeze(uid: Int, pkg: String?, reason: String): GateReason? {
        if (!isOperationalReady() || uid < 10000) return null
        val prefs = PrefReader.systemPrefs
        val gate = try {
            GateDecision.decideFreeze(buildSystemGateContext(uid, pkg), prefs, checkFgs = true)
        } catch (t: Throwable) {
            Logger.error("VivoFreeze 冻结裁决失败 uid=$uid pkg=$pkg", t)
            return null
        }
        if (!gate.blocksFreeze) return null
        FreezeRejectionTracker.record(uid, gate.key, "ModuleGate")
        if (prefs.freezeStats && gate.recordsProtectStat) {
            FreezeStatsRecorder.recordProtect(uid, reason, pkg)
        }
        if (prefs.isLog) {
            val merged = LogThrottle.acquire("vivo-freeze-block|$uid|${gate.name}|$reason")
            if (merged >= 0) {
                Logger.warn("跳过受保护应用冻结[${gate.name}]: $pkg uid=$uid reason=$reason${LogThrottle.suffix(merged)}")
            }
        }
        return gate
    }

    /**
     * 进程解耦：仅当应用已开启进程解耦且命中名单时，阻止该进程自身被冻结；
     * 同一 UID 的其他进程仍正常冻结。
     */
    private fun blockedProcessFreeze(
        uid: Int,
        pkg: String?,
        processName: String?,
        reason: String,
    ): Boolean {
        if (!isOperationalReady() || uid < 10000 || processName.isNullOrBlank()) return false
        val prefs = PrefReader.systemPrefs
        val entries = prefs.processNeverFreezeSet
        if (entries.isEmpty()) return false
        val packages = SystemState.resolvePackagesForUid(uid, pkg)
        if (!ProcessNeverFreezePolicy.matchesDecoupledApp(
                entries = entries,
                decoupledApps = prefs.processDecoupleAppSet,
                uid = uid,
                packageNames = packages,
                processName = processName,
            )
        ) {
            return false
        }
        if (prefs.isLog) {
            val merged = LogThrottle.acquire("vivo-process-never-freeze|$uid|$processName|$reason")
            if (merged >= 0) {
                Logger.warn(
                    "跳过进程解耦冻结: $processName uid=$uid pkg=$pkg reason=$reason" +
                        LogThrottle.suffix(merged)
                )
            }
        }
        return true
    }

    /**
     * 指定 PID 是否是目标 UID 下被用户显式加入进程解耦名单的进程。
     * 同时要求应用已开启进程解耦，名单条目本身不会授予冻结/唤醒豁免。
     * 调用与目标必须是同一 UID，避免跨应用进程碰巧同名而绕过冻结闸门。
     */
    internal fun isNeverFreezeProcessPid(uid: Int, pid: Int, packageHint: String? = null): Boolean {
        if (uid < 10000 || pid <= 0) return false
        val prefs = PrefReader.systemPrefs
        val entries = prefs.processNeverFreezeSet
        if (entries.isEmpty()) return false
        if (uidForPid(pid) != uid) return false
        val processName = resolveProcessNameByPid(pid) ?: return false
        val packages = SystemState.resolvePackagesForUid(uid, packageHint)
        return ProcessNeverFreezePolicy.matchesDecoupledApp(
            entries = entries,
            decoupledApps = prefs.processDecoupleAppSet,
            uid = uid,
            packageNames = packages,
            processName = processName,
        )
    }

    /**
     * 解耦名单内的推送进程通过同步 Binder 唤醒同应用主进程时，即使应用启用了「禁止同步 Binder 解冻」，
     * 也放行这一条显式进程级唤醒路径；其他来源仍遵循应用级强冻策略。
     */
    private fun isTrustedNeverFreezeSyncBinderCaller(
        uid: Int,
        pkg: String?,
        reason: String,
    ): Boolean {
        val callerPid = FreezeReasonClassifier.syncBinderCallerPid(reason) ?: return false
        return isNeverFreezeProcessPid(uid, callerPid, pkg)
    }

    private fun blockedThaw(uid: Int, pkg: String?, reason: String): InterceptRule? {
        if (!isOperationalReady() || uid < 10000) return null
        if (VivoFreezer.isInternalThawBypass()) return null
        val prefs = PrefReader.systemPrefs
        val verdict = try {
            GateDecision.decideThaw(
                buildSystemGateContext(uid, pkg, includeLiveForeground = true),
                reason,
                prefs,
                pushHandoffActive = SystemState.isPushHandoffActive(uid),
                proxyNotifyCovered = SystemState.isProxyNotifyCovered(uid),
                trustedProcessIpc = isTrustedNeverFreezeSyncBinderCaller(uid, pkg, reason),
            )
        } catch (t: Throwable) {
            Logger.error("VivoFreeze 解冻裁决失败 uid=$uid pkg=$pkg", t)
            return null
        }
        if (verdict is ThawGateVerdict.Intercept) {
            if (prefs.freezeStats) FreezeStatsRecorder.recordIntercept(uid, verdict.rule, reason, pkg)
            if (prefs.isLog) {
                val merged = LogThrottle.acquire("vivo-thaw-block|${verdict.rule.name}|$uid|$reason")
                if (merged >= 0) {
                    Logger.warn("--系统[解冻]:${verdict.rule.name},拒绝[$reason]解冻[$pkg]uid:$uid${LogThrottle.suffix(merged)}")
                }
            }
            return verdict.rule
        }
        if (FreezeReasonClassifier.isToFrontReason(reason)) {
            if (!pkg.isNullOrEmpty()) SystemState.lastToFrontPackage = pkg
        } else if (FreezeReasonClassifier.isNotificationOpenReason(reason)) {
            SystemState.markPushHandoff(uid)
        }
        return null
    }

    private fun onUidFrozen(uid: Int) {
        if (uid < 10000 || !isOperationalReady()) return
        SystemState.clearLastToFrontIfMatches(listOf(uid))
        runCatching { OomRetentionController.onUidsFrozen(listOf(uid)) }
        runCatching { PostFreezeCompactor.onUidsFrozen(listOf(uid)) }
        runCatching { FrozenSensorController.onUidsFrozen(listOf(uid), fromVmilletBridge = true) }
    }

    private fun onUidThawed(uid: Int) {
        if (uid < 10000 || !isOperationalReady()) return
        runCatching { OomRetentionController.onUidsThawed(listOf(uid)) }
        runCatching { PostFreezeCompactor.onUidsThawed(listOf(uid)) }
        runCatching { FrozenAlarmDeferral.onUidThawed(uid) }
        runCatching { FrozenJobAndSyncDeferral.onUidThawed(uid) }
        runCatching { FrozenSensorController.onUidThawed(uid) }
    }

    private fun ownerName(owner: Any?): String {
        if (owner == null) return "unknown"
        return runCatching {
            owner.javaClass.getMethod("getOwner").invoke(owner) as? String
        }.getOrNull() ?: owner.toString()
    }

    private fun resolveProcessNameByPid(pid: Int): String? {
        if (pid <= 0) return null
        val raw = runCatching {
            File("/proc/$pid/cmdline").readText().substringBefore('\u0000')
        }.getOrNull() ?: return null
        return raw.takeIf { it.isNotBlank() }
    }

    private fun resolvePkgByPid(pid: Int): String? {
        val base = resolveProcessNameByPid(pid)?.substringBefore(':') ?: return null
        return base.takeIf { it.isNotBlank() }
    }
}
