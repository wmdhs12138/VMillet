package io.github.wmdhs12138.millet.system

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.wmdhs12138.millet.core.HookMode
import io.github.wmdhs12138.millet.core.HookSpec
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.VivoKeepAlivePolicy
import io.github.wmdhs12138.millet.core.XReflect
import java.util.ArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把模块的 `messageAppSet` 投影到 vivo 原生的保活名单。
 *
 * `FrozenConfig.mConfigList["alarm_app"]` 由 `FreezeStateHelperImpl.isInAlarmAppList`
 * 和 `FreezeResourceManager` 读取，是小米 `mAurogonAlarmAllowList` 在 vivo 上的对应物。
 * 同时投影 `job_app`（冻结态 Job 代理）与 `FrozenImApp` 的 IM 推送名单。
 * 写入必须保留原生项，并且只回滚本模块曾经新增的包。
 */
object VivoKeepAliveSync {

    private const val CLS_FROZEN_CONFIG = "com.android.server.am.frozen.FrozenConfig"
    private const val CLS_FROZEN_IM_APP = "com.android.server.am.frozen.policy.FrozenImApp"
    private const val LIST_ALARM_APP = "alarm_app"
    private const val LIST_JOB_APP = "job_app"
    private const val LIST_IM_PUSH = "im_push"
    private const val LIST_NATIVE_PERSISTENT = "type_request_dpms_persistent"
    private val SYNC_TYPES = listOf(LIST_ALARM_APP, LIST_JOB_APP)

    private val stateLock = Any()
    private val projectedByType: MutableMap<String, Set<String>> =
        SYNC_TYPES.associateWithTo(LinkedHashMap()) { emptySet() }
    private var projectedImAdded: Set<String> = emptySet()
    private val selfApply = ThreadLocal<Boolean>()
    private val pending = AtomicBoolean(false)
    @Volatile
    private var hostClassLoader: ClassLoader? = null
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** system_server 装配时注入宿主 ClassLoader；热重载后由新装配再次刷新。 */
    fun init(classLoader: ClassLoader) {
        hostClassLoader = classLoader
    }

    /** 只读查询：应用是否已在 vivo 原生 persistent（电池策略无限制）名单中。 */
    fun isInNativePersistentList(packageName: String): Boolean? {
        val config = frozenConfig() ?: return null
        return packageName in currentList(config, LIST_NATIVE_PERSISTENT)
    }

    /** V18/V19：PEM 刷新云名单或 IM 列表后，把模块的消息应用重新投影回去。 */
    fun buildSpecs(): List<HookSpec> = listOf(
        HookSpec(
            id = "V18",
            name = "FrozenConfig#setPackageList",
            targetClass = CLS_FROZEN_CONFIG,
            methodName = "setPackageList",
            paramTypes = listOf(String::class.java, Bundle::class.java),
            mode = HookMode.AFTER,
            after = { param ->
                val type = param.args.getOrNull(0) as? String ?: return@HookSpec
                onExternalSetPackageList(type)
            },
        ),
        HookSpec(
            id = "V19",
            name = "FrozenImApp#updateImFrozenPushList",
            targetClass = CLS_FROZEN_IM_APP,
            methodName = "updateImFrozenPushList",
            paramTypes = listOf(ArrayList::class.java),
            mode = HookMode.AFTER,
            after = { onExternalImListChanged() },
        ),
    )

    /** 热重载时把本模块的投影账本一起带到新 ClassLoader。 */
    fun exportProjected(): Array<String> = synchronized(stateLock) {
        buildList {
            for ((type, packages) in projectedByType) {
                for (pkg in packages) add("$type|$pkg")
            }
            for (pkg in projectedImAdded) add("$LIST_IM_PUSH|$pkg")
        }.toTypedArray()
    }

    fun restoreProjected(values: Array<*>?) {
        val restored = SYNC_TYPES.associateWithTo(LinkedHashMap<String, Set<String>>()) { emptySet() }
        var restoredIm = emptySet<String>()
        values?.forEach { value ->
            val raw = value as? String ?: return@forEach
            val sep = raw.indexOf('|')
            val type: String
            val pkg: String
            if (sep > 0) {
                type = raw.substring(0, sep)
                pkg = raw.substring(sep + 1)
            } else {
                // 兼容上一版仅导出 alarm 包名的热重载数据。
                type = LIST_ALARM_APP
                pkg = raw
            }
            if (pkg.isBlank()) return@forEach
            if (type == LIST_IM_PUSH) {
                restoredIm = restoredIm + pkg
            } else if (type in SYNC_TYPES) {
                val old = restored[type].orEmpty()
                restored[type] = old + pkg
            }
        }
        synchronized(stateLock) {
            for (type in SYNC_TYPES) {
                projectedByType[type] = restored[type].orEmpty()
            }
            projectedImAdded = restoredIm
        }
    }

    fun scheduleSync() {
        if (!pending.compareAndSet(false, true)) return
        mainHandler.post {
            pending.set(false)
            runCatching { sync() }
                .onFailure { Logger.error("vivo 保活名单同步失败", it) }
        }
    }

    fun sync() {
        val config = frozenConfig() ?: return
        val desired = VivoKeepAlivePolicy.resolveAlarmPackages(PrefReader.systemPrefs)
        synchronized(stateLock) {
            for (type in SYNC_TYPES) {
                syncListLocked(config, type, desired)
            }
            syncImLocked(desired)
        }
    }

    private fun syncListLocked(config: Any, type: String, desired: Set<String>) {
        val current = currentList(config, type)
        val previousAdded = projectedByType[type].orEmpty()
        val projection = VivoKeepAlivePolicy.project(current, previousAdded, desired)
        if (projection.target == current && projection.projectedAdded == previousAdded) return
        if (projection.target.isEmpty() && current.isEmpty()) {
            projectedByType[type] = projection.projectedAdded
            return
        }
        val nativeCount = current.size - previousAdded.size
        applyProjection(config, type, projection.target)
        projectedByType[type] = projection.projectedAdded
        Logger.alwaysInfo(
            "vivo $type 同步完成: native=$nativeCount, " +
                "message=${desired.size}, total=${projection.target.size}"
        )
    }

    private fun onExternalSetPackageList(type: String) {
        if (type !in SYNC_TYPES) return
        if (selfApply.get() == true) return
        // 外部（PEM 云配置）刚覆盖列表，回到主线程重放模块投影。
        scheduleSync()
    }

    private fun onExternalImListChanged() {
        if (selfApply.get() == true) return
        scheduleSync()
    }

    private fun syncImLocked(desired: Set<String>) {
        val app = frozenImApp() ?: return
        val support = runCatching {
            XReflect.callMethod(app, "getImFrozenSupport") as? Boolean
        }.getOrNull()
        if (support != true) return
        val current = currentImList(app)
        val projection = VivoKeepAlivePolicy.project(current, projectedImAdded, desired)
        if (projection.target == current && projection.projectedAdded == projectedImAdded) return
        if (projection.target.isEmpty() && current.isEmpty()) {
            projectedImAdded = projection.projectedAdded
            return
        }
        val nativeCount = current.size - projectedImAdded.size
        selfApply.set(true)
        try {
            XReflect.callMethod(app, "updateImFrozenPushList", ArrayList(projection.target))
        } finally {
            selfApply.remove()
        }
        projectedImAdded = projection.projectedAdded
        Logger.alwaysInfo(
            "vivo im_push 同步完成: native=$nativeCount, " +
                "message=${desired.size}, total=${projection.target.size}"
        )
    }

    private fun currentImList(app: Any): Set<String> = runCatching {
        (XReflect.getObjectField(app, "mImAppPackageSet") as? Collection<*>)
            ?.mapNotNull { it as? String }
            ?.toSet()
            ?: emptySet()
    }.getOrDefault(emptySet())

    private fun applyProjection(config: Any, type: String, target: Set<String>) {
        val bundle = Bundle().apply {
            putStringArrayList("list", ArrayList(target))
        }
        selfApply.set(true)
        try {
            XReflect.callMethod(config, "setPackageList", type, bundle)
        } finally {
            selfApply.remove()
        }
    }

    private fun currentList(config: Any, type: String): Set<String> = runCatching {
        (XReflect.callMethod(config, "getConfigListWithType", type) as? Collection<*>)
            ?.mapNotNull { it as? String }
            ?.toSet()
            ?: emptySet()
    }.getOrDefault(emptySet())

    private fun frozenConfig(): Any? {
        val clazz = findHostClass(CLS_FROZEN_CONFIG) ?: return null
        return runCatching { XReflect.callStaticMethod(clazz, "getInstance") }.getOrNull()
    }

    private fun frozenImApp(): Any? {
        val clazz = findHostClass(CLS_FROZEN_IM_APP) ?: return null
        return runCatching { XReflect.callStaticMethod(clazz, "getInstance") }.getOrNull()
    }

    private fun findHostClass(className: String): Class<*>? {
        val loaders = listOfNotNull(
            hostClassLoader,
            SystemState.freezerManager?.javaClass?.classLoader,
            VivoFreezer.managerClassLoader,
            SystemState.systemContext?.classLoader,
            Thread.currentThread().contextClassLoader,
            ClassLoader.getSystemClassLoader(),
        ).distinct()
        return loaders.firstNotNullOfOrNull { loader ->
            XReflect.findClassIfExists(className, loader)
        }
    }
}
