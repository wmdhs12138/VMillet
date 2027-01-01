package io.github.wmdhs12138.millet.core

import android.content.Context
import io.github.wmdhs12138.millet.ipc.HookCoverage
import java.util.concurrent.ConcurrentHashMap

/**
 * vivo OriginOS 宿主能力探测层。
 *
 * vivo 冻结栈位于 `vivo-services.jar`（system_server 内）：
 * - `com.vivo.services.freezer.FreezerManager`：冻结总入口
 * - `com.vivo.services.freezer.FreezeRecord`：按 uid/pkg 记账与 doFreeze/doThaw
 * - `com.vivo.services.freezer.FreezerHandle`：Owner 句柄入口
 * - `com.vivo.services.freezer.FreezeStateSupervisor`：同步 Binder 自动解冻监管
 * - `com.vivo.services.rms.RmsKillingSkipServer`：RMS 查杀跳过闸门
 *
 * 模块在加载 Hook 前统一走这里探测：类/方法不存在时跳过该点位而不是抛异常，
 * 反射探测结果按类名与成员名缓存，热路径零额外开销。
 */
object RomCapabilities {

    /** vivo 电源与性能管理包（PowerEffectManager） */
    const val VIVO_PEM_PACKAGE = "com.vivo.pem"

    private val classCache = ConcurrentHashMap<String, Boolean>()
    private val fieldCache = ConcurrentHashMap<String, Boolean>()
    private val methodCache = ConcurrentHashMap<String, Boolean>()

    /** 目标类是否存在。 */
    fun hasClass(className: String, loader: ClassLoader?): Boolean =
        classCache.getOrPut(className) {
            XReflect.findClassIfExists(className, loader) != null
        }

    /** 目标类（含父类链）是否存在指定字段。 */
    fun hasField(className: String, fieldName: String, loader: ClassLoader?): Boolean =
        fieldCache.getOrPut("$className#$fieldName") {
            val clazz = XReflect.findClassIfExists(className, loader) ?: return@getOrPut false
            var current: Class<*>? = clazz
            var found = false
            while (current != null && current != Any::class.java) {
                if (current.declaredFields.any { it.name == fieldName }) {
                    found = true
                    break
                }
                current = current.superclass
            }
            found
        }

    fun hasField(clazz: Class<*>?, fieldName: String): Boolean {
        if (clazz == null) return false
        return hasField(clazz.name, fieldName, clazz.classLoader)
    }

    /** 目标类（含父类链）是否存在指定方法（不校验重载签名）。 */
    fun hasMethod(className: String, methodName: String, loader: ClassLoader?): Boolean =
        methodCache.getOrPut("$className#$methodName") {
            val clazz = XReflect.findClassIfExists(className, loader) ?: return@getOrPut false
            var current: Class<*>? = clazz
            var found = false
            while (current != null && current != Any::class.java) {
                if (current.declaredMethods.any { it.name == methodName }) {
                    found = true
                    break
                }
                current = current.superclass
            }
            found
        }

    fun hasMethod(clazz: Class<*>?, methodName: String): Boolean {
        if (clazz == null) return false
        return hasMethod(clazz.name, methodName, clazz.classLoader)
    }

    /**
     * 判断一条 [HookSpec] 在当前宿主版本上是否可安装。
     *
     * 这里必须按完整参数签名判断，而不是只看同名方法是否存在：vivo 各代 ROM 中
     * `FreezerManager` / `FreezeRecord` 等同名方法的重载可能变化，若这里只看方法名，
     * 安装阶段精确查找签名失败会被记成 FAILED，而非「本版本不支持」的 SKIPPED_UNSUPPORTED，
     * 导致覆盖账本和冻结栈核心能力被误判。
     */
    fun isInstallable(spec: HookSpec, loader: ClassLoader?): Boolean {
        val clazz = XReflect.findClassIfExists(spec.targetClass, loader) ?: return false
        val effectiveLoader = loader ?: clazz.classLoader ?: ClassLoader.getSystemClassLoader()
        val rawParams = spec.paramResolver?.let { resolver ->
            runCatching { resolver.invoke(effectiveLoader, clazz) }.getOrNull()
        } ?: spec.paramTypes
        val paramClasses = try {
            rawParams.map { resolveParamClass(it, effectiveLoader) }.toTypedArray()
        } catch (_: Throwable) {
            return false
        }
        return try {
            if (spec.methodName == null) {
                XReflect.findConstructorExact(clazz, *paramClasses)
            } else {
                XReflect.findMethodExact(clazz, spec.methodName, *paramClasses)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun resolveParamClass(raw: Any, loader: ClassLoader?): Class<*> = when (raw) {
        is Class<*> -> raw
        is String -> XReflect.findClass(raw, loader)
        else -> throw IllegalArgumentException("Unsupported param type descriptor: $raw")
    }

    /** 按能力过滤一组点位，被跳过的点位记为 SKIPPED_UNSUPPORTED / SKIPPED_GATED。 */
    fun filterInstallable(
        specs: List<HookSpec>,
        loader: ClassLoader?,
        sceneTag: String
    ): List<HookSpec> {
        val (gated, ungated) = specs.partition { !it.gate() }
        for (spec in gated) {
            HookInstallRegistry.record(spec.id, spec.name, HookInstallRegistry.State.SKIPPED_GATED)
        }
        val (ok, skipped) = ungated.partition { isInstallable(it, loader) }
        if (skipped.isNotEmpty()) {
            for (spec in skipped) {
                HookInstallRegistry.record(spec.id, spec.name, HookInstallRegistry.State.SKIPPED_UNSUPPORTED)
            }
            Logger.alwaysWarn(
                "$sceneTag 本版本不支持的 Hook 点位:" + skipped.joinToString(",") { it.id }
            )
        }
        return ok
    }

    /** 把宿主能力位编码成 `key=1,key=0` 形式，供运行状态上报。 */
    fun buildCapabilityWireFormat(loader: ClassLoader?): String {
        val installed = HookInstallRegistry.snapshot()
            .filter { it.state == HookInstallRegistry.State.INSTALLED }
            .map { it.id }.toSet()
        val capabilities = capabilityMap(loader) + mapOf(
            HookCoverage.CAP_FREEZER_CORE to VivoFreezerCorePolicy.isCoreReady(installed),
            HookCoverage.CAP_DOZE_OBS to installed.containsAll(DOZE_OBSERVATION_HOOKS),
        )
        return capabilities.entries.joinToString(",") { (key, value) ->
            "$key=${if (value) 1 else 0}"
        }
    }

    /** 本进程可见的能力位，键名与 ipc.HookCoverage 的 CAP_* 保持一致。 */
    fun capabilityMap(loader: ClassLoader?): Map<String, Boolean> = linkedMapOf(
        HookCoverage.CAP_FREEZER_MANAGER to hasClass("com.vivo.services.freezer.FreezerManager", loader),
        HookCoverage.CAP_FREEZE_RECORD to hasClass("com.vivo.services.freezer.FreezeRecord", loader),
        HookCoverage.CAP_FREEZE_SUPERVISOR to hasClass("com.vivo.services.freezer.FreezeStateSupervisor", loader),
        HookCoverage.CAP_FREEZER_HANDLE to hasClass("com.vivo.services.freezer.FreezerHandle", loader),
        HookCoverage.CAP_RMS_KILL_SKIP to hasClass("com.vivo.services.rms.RmsKillingSkipServer", loader),
    )

    /** 探测宿主的版本与关键能力，供启动日志输出。 */
    fun describeHost(context: Context?, loader: ClassLoader?): String {
        val sb = StringBuilder("宿主能力: ")
        sb.append("SDK=").append(VersionGate.sdkInt)
        val rom = VersionGate.vivoDisplayId.takeIf { it.isNotBlank() }
            ?: VersionGate.vivoOsVersionName.takeIf { it.isNotBlank() }
            ?: "unknown"
        sb.append(", ROM=").append(rom)
        if (context != null) {
            val version = runCatching {
                val info = context.packageManager.getPackageInfo(VIVO_PEM_PACKAGE, 0)
                "${info.versionName}(${info.longVersionCode})"
            }.getOrNull()
            sb.append(", PEM=").append(version ?: "unknown")
        }
        sb.append(", FreezerManager=").append(hasClass("com.vivo.services.freezer.FreezerManager", loader))
        sb.append(", FreezeRecord=").append(hasClass("com.vivo.services.freezer.FreezeRecord", loader))
        sb.append(", FreezeStateSupervisor=").append(hasClass("com.vivo.services.freezer.FreezeStateSupervisor", loader))
        return sb.toString()
    }

    /** 深度睡眠统计依赖的观测点位：任一缺失都会让会话或维护次数漏记。 */
    internal val DOZE_OBSERVATION_HOOKS = setOf(
        "S14",
        "S38_DOZE_BECOME_ACTIVE",
        "S39_DOZE_STEP_IDLE",
        "S40_DOZE_EVENT"
    )
}
