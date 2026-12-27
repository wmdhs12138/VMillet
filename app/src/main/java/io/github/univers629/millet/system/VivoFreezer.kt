package io.github.univers629.millet.system

import android.util.SparseArray
import io.github.univers629.millet.core.AppUidUtils
import io.github.univers629.millet.core.Logger
import io.github.univers629.millet.core.ProcessFreezeReader
import io.github.univers629.millet.core.RootHelper
import io.github.univers629.millet.core.XReflect
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * vivo OriginOS 后台冻结栈（com.vivo.services.freezer）适配层。
 *
 * OriginOS 的冻结总入口在 system_server 内的 vivo-services.jar：
 * - [com.vivo.services.freezer.FreezerManager] 单例：freeze/forceFreeze/thaw/forceThaw/freezeProcess/thawProcess
 * - [com.vivo.services.freezer.FreezeRecord]：按 (uid, pkgName) 记账，isFrozen/frozenPids/thawReason 等字段
 * - [com.vivo.services.freezer.FreezerHandle]：按 Owner（SUPERVISOR/TEST/FAST/PEM/RMS/SCENE）调用 Manager
 * - [com.vivo.services.rms.appmng.AppManager]：进程级 ProcessInfo（mUid/mPkgName/mPid、isVisible()/hasFgService()）
 *
 * 本对象只做「只读状态 + 有限管理调用（解冻/强制冻结）」，不替换官方冻结实现。
 */
object VivoFreezer {
    private const val CLS_MANAGER = "com.vivo.services.freezer.FreezerManager"
    private const val CLS_OWNER = "com.vivo.services.freezer.FreezerHandle\$Owner"
    private const val CLS_PARAMS = "com.vivo.services.freezer.FreezerHandle\$Params"
    private const val CLS_PROCESS_INFO = "com.vivo.services.rms.appmng.ProcessInfo"
    private const val CLS_APP_MANAGER = "com.vivo.services.rms.appmng.AppManager"

    @Volatile
    var manager: Any? = null
        private set

    @Volatile
    var managerClassLoader: ClassLoader? = null
        private set

    @Volatile
    var ready: Boolean = false
        private set

    @Volatile
    private var ownerSupervisor: Any? = null

    @Volatile
    private var ownerTest: Any? = null

    @Volatile
    private var paramsCtor: Constructor<*>? = null

    @Volatile
    private var forceThawMethod: Method? = null

    @Volatile
    private var forceFreezeMethod: Method? = null

    @Volatile
    private var isPackageFrozenMethod: Method? = null

    @Volatile
    private var thawProcessMethod: Method? = null

    /** 模块主动解冻（解冻全部 / 白名单 / 兜底）不让自己的解冻闸门反拦。 */
    private val internalThawBypass = ThreadLocal<Boolean>()

    fun isInternalThawBypass(): Boolean = internalThawBypass.get() == true

    fun <T> withInternalThaw(block: () -> T): T {
        val previous = internalThawBypass.get()
        internalThawBypass.set(true)
        try {
            return block()
        } finally {
            if (previous == null) internalThawBypass.remove() else internalThawBypass.set(previous)
        }
    }

    @Volatile
    private var appManager: Any? = null

    @Volatile
    private var appManagerResolved: Boolean = false

    @Volatile
    private var getProcessListForUidMethod: Method? = null

    @Volatile
    private var getProcessListForPkgNameMethod: Method? = null

    @Volatile
    private var infoHasFgServiceMethod: Method? = null

    @Volatile
    private var infoIsVisibleMethod: Method? = null

    @Volatile
    private var infoIsFgActivityMethod: Method? = null

    /** pid -> uid：最近一次 Process.setProcessFrozen 的冻结状态（用于 FAST 无记录路径）。 */
    private val frozenPids = ConcurrentHashMap<Int, Int>()
    private val frozenUidCounts = ConcurrentHashMap<Int, Int>()
    private val pidLock = Any()

    /** 绑定 v4 Hook 捕获到的 FreezerManager 实例。可重复调用。 */
    fun attach(mgr: Any?) {
        if (mgr == null) return
        if (manager === mgr && ready) return
        manager = mgr
        managerClassLoader = mgr.javaClass.classLoader
        val loader = managerClassLoader
        try {
            val ownerCls = XReflect.findClassIfExists(CLS_OWNER, loader)
            if (ownerCls != null) {
                val constants = ownerCls.enumConstants
                ownerSupervisor = constants?.firstOrNull { (it as? Enum<*>)?.name == "SUPERVISOR" }
                ownerTest = constants?.firstOrNull { (it as? Enum<*>)?.name == "TEST" }
                forceThawMethod = runCatching {
                    XReflect.findMethodExact(
                        mgr.javaClass,
                        "forceThaw",
                        ownerCls,
                        Int::class.javaPrimitiveType!!,
                        String::class.java,
                        String::class.java,
                    )
                }.getOrNull()
                val paramsCls = XReflect.findClassIfExists(CLS_PARAMS, loader)
                if (paramsCls != null) {
                    paramsCtor = runCatching {
                        paramsCls.getDeclaredConstructor().apply { isAccessible = true }
                    }.getOrNull()
                    forceFreezeMethod = runCatching {
                        XReflect.findMethodExact(
                            mgr.javaClass,
                            "forceFreeze",
                            ownerCls,
                            paramsCls,
                            Int::class.javaPrimitiveType!!,
                            String::class.java,
                            Long::class.javaPrimitiveType!!,
                        )
                    }.getOrNull()
                }
            }
            isPackageFrozenMethod = runCatching {
                XReflect.findMethodExact(
                    mgr.javaClass,
                    "isPackageFrozen",
                    Int::class.javaPrimitiveType!!,
                    String::class.java,
                )
            }.getOrNull()
            thawProcessMethod = runCatching {
                val infoCls = XReflect.findClassIfExists(CLS_PROCESS_INFO, loader)
                XReflect.findMethodExact(mgr.javaClass, "thawProcess", infoCls!!)
            }.getOrNull()
        } catch (t: Throwable) {
            Logger.warn("VivoFreezer attach 反射失败: ${t.javaClass.simpleName}: ${t.message}")
        }
        ready = true
    }

    /** 尝试在 system_server 早期拿到 FreezerManager 单例（会触发类初始化）。 */
    fun acquire(loader: ClassLoader? = null): Any? {
        manager?.let { return it }
        synchronized(this) {
            manager?.let { return it }
            val cl = loader ?: managerClassLoader ?: VivoFreezer::class.java.classLoader ?: return null
            val mgr = runCatching {
                val clazz = Class.forName(CLS_MANAGER, false, cl)
                clazz.getMethod("getInstance").invoke(null)
            }.getOrNull()
            if (mgr != null) attach(mgr)
            return mgr
        }
    }

    fun isFreezerManager(obj: Any?): Boolean = obj != null && obj.javaClass.name == CLS_MANAGER

    // ==================== 状态读取 ====================

    private fun recordListForUid(uid: Int): List<*>? {
        val mgr = manager ?: return null
        return runCatching {
            val list = XReflect.getObjectField(mgr, "mFrozenList") ?: return@runCatching null
            val sparse = XReflect.getObjectField(list, "mList") as? SparseArray<*> ?: return@runCatching null
            sparse.get(uid) as? List<*>
        }.getOrNull()
    }

    /** 该 uid 的任一 FreezeRecord 是否处于冻结态（官方记录路径）。 */
    fun isRecordFrozen(uid: Int): Boolean {
        val records = recordListForUid(uid) ?: return false
        for (record in records) {
            if (record == null) continue
            val frozen = runCatching { XReflect.getObjectField(record, "isFrozen") as? Boolean }.getOrNull()
            if (frozen == true) return true
        }
        return false
    }

    /** 综合判断：官方记录 + Process.setProcessFrozen 追踪（FAST 路径）。 */
    fun isUidFrozen(uid: Int): Boolean {
        if (uid < 10000) return false
        if ((frozenUidCounts[uid] ?: 0) > 0) return true
        return isRecordFrozen(uid)
    }

    fun isPackageFrozen(uid: Int, pkgName: String?): Boolean {
        if (uid < 10000 || pkgName.isNullOrEmpty()) return false
        val method = isPackageFrozenMethod
        val mgr = manager
        if (method != null && mgr != null) {
            val ok = runCatching { method.invoke(mgr, uid, pkgName) as? Boolean }.getOrNull()
            if (ok == true) return true
        }
        return isUidFrozen(uid)
    }

    /** 当前所有冻结记录（export 快照，含 uid/pkgName/isFrozen/frozenFlag/curOwnerFlag 等字段）。 */
    fun frozenRecords(): List<Any> {
        val mgr = manager ?: return emptyList()
        val out = ArrayList<Any>()
        runCatching {
            val list = XReflect.getObjectField(mgr, "mFrozenList") ?: return@runCatching
            val sparse = XReflect.getObjectField(list, "mList") as? SparseArray<*> ?: return@runCatching
            for (i in 0 until sparse.size()) {
                val records = sparse.valueAt(i) as? List<*> ?: continue
                for (record in records) {
                    if (record == null) continue
                    val frozen = XReflect.getObjectField(record, "isFrozen") as? Boolean
                    if (frozen == true) out.add(record)
                }
            }
        }
        return out
    }

    fun getFrozenUidsArray(): IntArray {
        val set = LinkedHashSet<Int>()
        for ((uid, count) in frozenUidCounts) {
            if (count > 0) set.add(uid)
        }
        for (record in frozenRecords()) {
            val uid = XReflect.getIntFieldOr(record, "uid", default = -1)
            if (uid > 0) set.add(uid)
        }
        return set.toIntArray()
    }

    /** 仅为统计/UI 的冻结列表补充 FAST 路径的 PID 级冻结（无记录）。 */
    fun getFrozenUidsArrayOrNull(): IntArray? {
        if (!ready || manager == null) return null
        return getFrozenUidsArray()
    }

    // ==================== 进程级冻结事件追踪 ====================

    /** 由 Process.setProcessFrozen Hook 回调，保持 uid/pid 冻结状态缓存。 */
    fun onProcessFrozen(pid: Int, uid: Int, frozen: Boolean) {
        if (pid <= 0 || uid < 10000) return
        synchronized(pidLock) {
            if (frozen) {
                val prev = frozenPids.put(pid, uid)
                if (prev == null) {
                    bumpUidCount(uid, 1)
                } else if (prev != uid) {
                    bumpUidCount(prev, -1)
                    bumpUidCount(uid, 1)
                }
            } else {
                val prev = frozenPids.remove(pid)
                if (prev != null) bumpUidCount(prev, -1)
            }
        }
    }

    fun onProcessDied(pid: Int) {
        if (pid <= 0) return
        synchronized(pidLock) {
            val prev = frozenPids.remove(pid)
            if (prev != null) bumpUidCount(prev, -1)
        }
    }

    private fun bumpUidCount(uid: Int, delta: Int) {
        frozenUidCounts.compute(uid) { _, old ->
            val next = (old ?: 0) + delta
            if (next <= 0) null else next
        }
    }

    /** 热重载/重启后用 /proc 的 cgroup 证据回填 FAST 路径冻结状态。 */
    fun reseedFromProc(maxPids: Int = 4096): Int {
        val mounts = runCatching {
            ProcessFreezeReader.mounts(File("/proc/self/mountinfo").readText())
        }.getOrDefault(emptyList())
        val entries = File("/proc").listFiles() ?: return 0
        var count = 0
        var scanned = 0
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid <= 0) continue
            if (++scanned > maxPids) break
            val uid = readUid(pid) ?: continue
            if (!AppUidUtils.isManagedAppUid(uid)) continue
            val cgroup = readText("/proc/$pid/cgroup") ?: continue
            val evidence = runCatching {
                ProcessFreezeReader.inspect(cgroup, "", "", mounts, ::readText)
            }.getOrNull() ?: continue
            if (evidence.state == RootHelper.FreezeState.FROZEN) {
                onProcessFrozen(pid, uid, true)
                count++
            }
        }
        return count
    }

    fun reseedFromProcAsync() {
        BackgroundMemoryExecutor.post {
            val before = frozenPids.size
            val added = runCatching { reseedFromProc() }.getOrDefault(0)
            if (added > 0) Logger.info("VivoFreezer 从 /proc 回填冻结进程: added=$added, before=$before")
        }
    }

    // ==================== 冻结器实例字段读取 ====================

    fun currentFreezeRecord(): Any? {
        val mgr = manager ?: return null
        return runCatching { XReflect.getObjectField(mgr, "mFreezingOrThawingRecord") }.getOrNull()
    }

    fun currentThawReason(): String? {
        val record = currentFreezeRecord() ?: return null
        val reason = runCatching { XReflect.getObjectField(record, "thawReason") as? String }.getOrNull()
        return reason?.takeIf { it.isNotBlank() && it != "unknown reason" }
    }

    /** 当前正在执行的冻结请求 Owner 名（如 pem_freezer / rms_freezer / fast_freezer）。 */
    fun currentOwnerName(): String? {
        val record = currentFreezeRecord() ?: return null
        val flag = runCatching { XReflect.getIntFieldOr(record, "curOwnerFlag", default = 0) }.getOrDefault(0)
        return when (flag) {
            1 -> "supervisor"
            2 -> "test"
            4 -> "quick"
            8 -> "fast_freezer"
            16 -> "pem_freezer"
            32 -> "rms_freezer"
            64 -> "scene_freezer"
            else -> null
        }
    }

    // ==================== ProcessInfo 字段与进程状态 ====================

    fun uidOfInfo(info: Any?): Int = XReflect.getIntFieldOr(info, "mUid", default = -1)

    fun pidOfInfo(info: Any?): Int = XReflect.getIntFieldOr(info, "mPid", default = -1)

    fun pkgOfInfo(info: Any?): String? =
        runCatching { XReflect.getObjectField(info, "mPkgName") as? String }.getOrNull()
            ?.takeIf { it.isNotEmpty() }

    fun procNameOfInfo(info: Any?): String? =
        runCatching { XReflect.getObjectField(info, "mProcName") as? String }.getOrNull()
            ?.takeIf { it.isNotEmpty() }

    private fun ensureAppManager(): Boolean {
        if (appManagerResolved) return appManager != null
        synchronized(this) {
            if (appManagerResolved) return appManager != null
            val loader = managerClassLoader ?: VivoFreezer::class.java.classLoader
            runCatching {
                val clazz = XReflect.findClassIfExists(CLS_APP_MANAGER, loader) ?: return@runCatching
                appManager = clazz.getMethod("getInstance").invoke(null)
                getProcessListForUidMethod = XReflect.findMethodExact(
                    clazz,
                    "getProcessInfoListForUid",
                    Int::class.javaPrimitiveType!!,
                )
                getProcessListForPkgNameMethod = runCatching {
                    XReflect.findMethodExact(clazz, "getProcessInfoListForPkgName", String::class.java)
                }.getOrNull()
                val infoCls = XReflect.findClassIfExists(CLS_PROCESS_INFO, loader)
                if (infoCls != null) {
                    infoHasFgServiceMethod = runCatching {
                        XReflect.findMethodExact(infoCls, "hasFgService")
                    }.getOrNull()
                    infoIsVisibleMethod = runCatching {
                        XReflect.findMethodExact(infoCls, "isVisible")
                    }.getOrNull()
                    infoIsFgActivityMethod = runCatching {
                        XReflect.findMethodExact(infoCls, "isFgActivity")
                    }.getOrNull()
                }
            }
            appManagerResolved = true
            return appManager != null
        }
    }

    private fun processesForUid(uid: Int): List<*> {
        if (uid < 10000 || !ensureAppManager()) return emptyList<Any>()
        val list: List<*>? = runCatching {
            getProcessListForUidMethod?.invoke(appManager, uid) as? List<*>
        }.getOrNull()
        return list ?: emptyList<Any>()
    }

    /** vivo 的 ProcessInfo.hasFgService() 聚合判定。 */
    fun hasForegroundService(uid: Int): Boolean {
        val method = infoHasFgServiceMethod ?: if (ensureAppManager()) infoHasFgServiceMethod else null
        if (method == null) return false
        for (proc in processesForUid(uid)) {
            if (proc == null) continue
            if (runCatching { method.invoke(proc) as? Boolean }.getOrNull() == true) return true
        }
        return false
    }

    /** 实时前台（isVisible 或 isFgActivity），用于解冻放行兜底。 */
    fun isUidForeground(uid: Int): Boolean {
        if (uid < 10000 || !ensureAppManager()) return false
        val visible = infoIsVisibleMethod
        val fgActivity = infoIsFgActivityMethod
        for (proc in processesForUid(uid)) {
            if (proc == null) continue
            if (visible != null && runCatching { visible.invoke(proc) as? Boolean }.getOrNull() == true) return true
            if (fgActivity != null && runCatching { fgActivity.invoke(proc) as? Boolean }.getOrNull() == true) return true
        }
        return false
    }

    /**
     * 通过 AppManager 的进程表反查包名 UID（纯 system_server 内存，避免在 RMS 查杀线程里走 PMS）。
     * 查不到返回 -1。
     */
    fun uidOfPackage(pkgName: String?): Int {
        if (pkgName.isNullOrEmpty() || !ensureAppManager()) return -1
        val method = getProcessListForPkgNameMethod ?: return -1
        val list: List<*>? = runCatching {
            method.invoke(appManager, pkgName) as? List<*>
        }.getOrNull()
        if (list != null) {
            for (info in list) {
                val uid = uidOfInfo(info)
                if (uid > 0) return uid
            }
        }
        // 进程不存在时再从冻结记录里找（冻结态应用可能没有 ProcessInfo 缓存）
        val mgr = manager ?: return -1
        val records = runCatching { XReflect.getObjectField(mgr, "mFrozenList") }.getOrNull() ?: return -1
        val sparse = runCatching { XReflect.getObjectField(records, "mList") as? SparseArray<*> }.getOrNull()
            ?: return -1
        for (i in 0 until sparse.size()) {
            val listForUid = sparse.valueAt(i) as? List<*> ?: continue
            for (record in listForUid) {
                if (record == null) continue
                val pkg = runCatching { XReflect.getObjectField(record, "pkgName") as? String }.getOrNull()
                if (pkg == pkgName) {
                    return XReflect.getIntFieldOr(record, "uid", default = -1)
                }
            }
        }
        return -1
    }

    // ==================== 主动操作（解冻/强制冻结） ====================

    /**
     * 主动解冻单个应用（使用 SUPERVISOR owner 的 forceThaw 权限）。
     * 只在 system_server 内、非冻结器持锁的路径调用（IPC/后台线程）。
     */
    fun thawUid(uid: Int, pkgName: String?, reason: String): Boolean {
        val mgr = manager ?: return false
        val owner = ownerSupervisor ?: return false
        val method = forceThawMethod ?: return false
        if (pkgName.isNullOrEmpty()) return false
        return withInternalThaw {
            val recordOk = runCatching {
                method.invoke(mgr, owner, uid, pkgName, reason) as? Boolean ?: false
            }.getOrElse {
                Logger.warn("VivoFreezer forceThaw 失败: uid=$uid pkg=$pkgName ${it.javaClass.simpleName}: ${it.message}")
                false
            }
            if (recordOk) return@withInternalThaw true
            // FAST 路径（FreezerManager.freezeProcess）不创建 FreezeRecord，
            // forceThaw 查不到记录时回退到按 ProcessInfo 逐个 thawProcess。
            thawProcessesForUid(uid)
        }
    }

    private fun thawProcessesForUid(uid: Int): Boolean {
        val mgr = manager ?: return false
        val method = thawProcessMethod ?: return false
        var touched = false
        for (info in processesForUid(uid)) {
            if (info == null) continue
            val ok = runCatching { method.invoke(mgr, info) }
            if (ok.isSuccess) touched = true
        }
        return touched
    }

    /** 主动强制冻结（TEST owner），用于模块的强制冻结名单。 */
    fun forceFreezeUid(uid: Int, pkgName: String?, reason: String): Boolean {
        val mgr = manager ?: return false
        val owner = ownerTest ?: return false
        val method = forceFreezeMethod ?: return false
        val params = paramsCtor?.let { runCatching { it.newInstance() }.getOrNull() } ?: return false
        if (pkgName.isNullOrEmpty()) return false
        return runCatching {
            method.invoke(mgr, owner, params, uid, pkgName, -1L) as? Boolean ?: false
        }.getOrElse {
            Logger.warn("VivoFreezer forceFreeze 失败: uid=$uid pkg=$pkgName ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    fun processInfo(pid: Int): Any? {
        if (pid <= 0 || !ensureAppManager()) return null
        return runCatching {
            val clazz = appManager?.javaClass ?: return@runCatching null
            XReflect.findMethodExact(clazz, "getProcessInfo", Int::class.javaPrimitiveType!!).invoke(appManager, pid)
        }.getOrNull()
    }

    private fun readUid(pid: Int): Int? = readText("/proc/$pid/status")
        ?.lineSequence()
        ?.firstOrNull { it.startsWith("Uid:") }
        ?.substringAfter("Uid:")
        ?.trim()
        ?.split(Regex("\\s+"))
        ?.firstOrNull()
        ?.toIntOrNull()

    private fun readText(path: String): String? = runCatching { File(path).readText() }.getOrNull()
}
