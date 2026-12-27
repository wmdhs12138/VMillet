package io.github.wmdhs12138.millet.system

import android.os.Bundle
import io.github.wmdhs12138.millet.core.PrefsSnapshot
import io.github.wmdhs12138.millet.core.HookMode
import io.github.wmdhs12138.millet.core.HookSpec
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.LogThrottle
import io.github.wmdhs12138.millet.core.PrefReader
import io.github.wmdhs12138.millet.core.VivoCloudPolicy
import io.github.wmdhs12138.millet.core.XReflect

/**
 * vivo 官方云名单在 system_server 侧的捕获与可选屏蔽。
 *
 * V13: `FrozenConfig.updateNonFreezableList(String[], String, int)`
 *   - 捕获 ABE allow_list（`abe_allowed`）与配置免冻名单（`config_file`）等来源；
 *   - `blockCloudFrozenWhitelist` 开启时跳过云来源的写入，由模块本地策略接管。
 *
 * V14: `DeviceIdleController$LocalService.updateVivoPowerSaveWhitelist(String, Bundle)`
 *   - `pem_doze*` 类型由 PEM 的 Doze 插件下发，Bundle 的 `exempt_list` 是 Doze 豁免名单；
 *   - `blockCloudDozeWhitelist` 开启时跳过应用。
 *
 * 两条路径都先记录再拦截，因此界面仍然能看到「官方本来想下发什么」。
 */
object VivoCloudHooks {

    private const val CLS_FROZEN_CONFIG = "com.android.server.am.frozen.FrozenConfig"
    private const val CLS_DEVICE_IDLE_LOCAL = "com.android.server.DeviceIdleController\$LocalService"
    private const val CLS_BACKGROUND_ACTIVITY = "com.android.server.am.firewall.VivoBackgroundActivityController"
    private const val DOZE_EXEMPT_LIST_TYPE = "pem_doze_exempt_list"
    private const val BG_WHITE = "BackgroundActivityWhite"
    private const val BG_BLACK = "BackgroundActivityBlack"
    private val PACKAGE_LIKE = Regex("""^[A-Za-z0-9_.*]+$""")

    /** 模块自己回写系统名单时跳过 Hook 回调，避免再次被拦截。 */
    private val selfCall = ThreadLocal<Boolean>()

    fun buildNonFreezableListHook(): HookSpec = HookSpec(
        id = "V13",
        name = "FrozenConfig#updateNonFreezableList",
        targetClass = CLS_FROZEN_CONFIG,
        methodName = "updateNonFreezableList",
        paramTypes = listOf("[Ljava.lang.String;", String::class.java, Int::class.javaPrimitiveType!!),
        mode = HookMode.BEFORE,
        before = { param ->
            if (selfCall.get() == true) return@HookSpec
            val type = param.args.getOrNull(1) as? String ?: return@HookSpec
            val packages = (param.args.getOrNull(0) as? Array<*>)
                ?.mapNotNull { it as? String }
                ?: emptyList()
            VivoCloudRuntimeStore.recordNonFreezable(type, packages)

            val prefs = PrefReader.systemPrefs
            if (VivoCloudPolicy.shouldBlockNonFreezable(type, prefs)) {
                if (prefs.isLog) {
                    val merged = LogThrottle.acquire("vmillet-cloud-block|$type")
                    if (merged >= 0) {
                        Logger.warn(
                            "屏蔽云端免冻名单[$type]: ${packages.size} 个包" +
                                LogThrottle.suffix(merged)
                        )
                    }
                }
                param.returnEarly(null)
            }
        },
    )

    fun buildDozeWhitelistHook(): HookSpec = HookSpec(
        id = "V14",
        name = "DeviceIdleController\$LocalService#updateVivoPowerSaveWhitelist",
        targetClass = CLS_DEVICE_IDLE_LOCAL,
        methodName = "updateVivoPowerSaveWhitelist",
        paramTypes = listOf(String::class.java, Bundle::class.java),
        mode = HookMode.BEFORE,
        before = { param ->
            if (selfCall.get() == true) return@HookSpec
            val type = param.args.getOrNull(0) as? String ?: return@HookSpec
            if (!type.startsWith(VivoCloudPolicy.DOZE_LIST_TYPE_PREFIX)) return@HookSpec
            val bundle = param.args.getOrNull(1) as? Bundle ?: return@HookSpec
            @Suppress("DEPRECATION")
            val packages = bundle.getStringArrayList("exempt_list")
                ?: bundle.getStringArrayList("list")
                ?: emptyList()
            VivoCloudRuntimeStore.recordDozeExempt(packages)

            val prefs = PrefReader.systemPrefs
            if (VivoCloudPolicy.shouldBlockDozeList(type, prefs)) {
                if (prefs.isLog) {
                    val merged = LogThrottle.acquire("vmillet-cloud-dozeblock|$type")
                    if (merged >= 0) {
                        Logger.warn(
                            "屏蔽云 Doze 白名单[$type]: ${packages.size} 个包" +
                                LogThrottle.suffix(merged)
                        )
                    }
                }
                param.returnEarly(null)
            }
        },
    )

    /**
     * V15：VivoBackgroundActivityController 从 ABE 统一配置读取后台启动白/黑名单。
     * 解析出的 callerWhite / calledWhite / systemBlack 在实例字段里，组件名单在 dstList 参数里；
     * Hook 在读取后抓取两份名单，只做展示（对应小米的 launchRestrict，只读）。
     */
    fun buildBackgroundActivityCloudHook(): HookSpec = HookSpec(
        id = "V15",
        name = "VivoBackgroundActivityController#getBlackListFromUCS",
        targetClass = CLS_BACKGROUND_ACTIVITY,
        methodName = "getBlackListFromUCS",
        paramTypes = listOf(
            "android.net.Uri",
            "[Ljava.lang.String;",
            "java.util.ArrayList",
        ),
        mode = HookMode.AFTER,
        after = { param ->
            val selection = param.args.getOrNull(1) as? Array<*> ?: return@HookSpec
            val module = selection.getOrNull(0) as? String ?: return@HookSpec
            val controller = param.thisObject ?: return@HookSpec
            @Suppress("UNCHECKED_CAST")
            val extra = param.args.getOrNull(2) as? Collection<*> ?: emptyList<Any>()
            when (module) {
                BG_WHITE -> {
                    val packages = LinkedHashSet<String>()
                    addNormalized(
                        packages,
                        runCatching { XReflect.getObjectField(controller, "mCallerAppWhiteSet") }.getOrNull(),
                    )
                    addNormalized(
                        packages,
                        runCatching { XReflect.getObjectField(controller, "mCalledAppWhiteSet") }.getOrNull(),
                    )
                    addNormalized(packages, extra)
                    VivoCloudRuntimeStore.recordBackgroundWhite(packages)
                }
                BG_BLACK -> {
                    val packages = LinkedHashSet<String>()
                    addNormalized(
                        packages,
                        runCatching { XReflect.getObjectField(controller, "mSystemBlackAppSet") }.getOrNull(),
                    )
                    addNormalized(packages, extra)
                    VivoCloudRuntimeStore.recordBackgroundBlack(packages)
                }
            }
        },
    )

    fun buildSpecs(): List<HookSpec> = listOf(
        buildNonFreezableListHook(),
        buildDozeWhitelistHook(),
        buildBackgroundActivityCloudHook(),
    )

    private fun addNormalized(target: MutableSet<String>, values: Any?) {
        val collection = values as? Collection<*> ?: return
        for (value in collection) {
            val raw = (value as? String)?.trim().orEmpty()
            if (raw.isEmpty()) continue
            // 组件名取 `/` 前的包名；包名里不会出现 `#`，一并作为分隔符防脏数据。
            val pkg = raw.substringBefore('/').substringBefore('#').trim()
            if (pkg.isNotEmpty() && PACKAGE_LIKE.matches(pkg)) {
                target.add(pkg)
                if (target.size >= 4096) return
            }
        }
    }

    /**
     * 开关切换后的热同步：把已下发的云端名单按当前开关重新应用到 system_server。
     *
     * - 开屏蔽：用空名单覆盖，清除先前已应用的云端免冻 / Doze 豁免；
     * - 关屏蔽：用最近一次捕获的云端名单回填，恢复官方策略。
     */
    fun syncBlockingState(prefs: PrefsSnapshot) {
        syncNonFreezableBlocking(prefs.blockCloudFrozenWhitelist)
        syncDozeBlocking(prefs.blockCloudDozeWhitelist)
    }

    private fun syncNonFreezableBlocking(block: Boolean) {
        if (!SystemState.isFreezerReady) return
        val loader = SystemState.freezerManager?.javaClass?.classLoader
            ?: SystemState.deviceIdleController?.javaClass?.classLoader
            ?: return
        val clazz = XReflect.findClassIfExists(CLS_FROZEN_CONFIG, loader) ?: return
        val instance = runCatching { XReflect.callStaticMethod(clazz, "getInstance") }.getOrNull() ?: return
        val latest = VivoCloudRuntimeStore.latestNonFreezable()
        selfCall.set(true)
        try {
            for (type in VivoCloudPolicy.BLOCKABLE_NON_FREEZABLE_TYPES) {
                val packages = if (block) {
                    emptyArray<String>()
                } else {
                    latest[type].orEmpty().toTypedArray()
                }
                runCatching {
                    XReflect.callMethod(instance, "updateNonFreezableList", packages, type, 0)
                }.onFailure {
                    Logger.error("热同步云免冻名单失败[$type]", it)
                }
            }
        } finally {
            selfCall.remove()
        }
    }

    private fun syncDozeBlocking(block: Boolean) {
        val controller = SystemState.deviceIdleController ?: return
        val localService = runCatching {
            XReflect.getObjectField(controller, "mLocalService")
        }.getOrNull() ?: return
        val packages = if (block) {
            emptyList()
        } else {
            VivoCloudRuntimeStore.latestDozeExempt()
        }
        val bundle = Bundle().apply {
            @Suppress("DEPRECATION")
            putStringArrayList("exempt_list", ArrayList(packages))
        }
        selfCall.set(true)
        try {
            runCatching {
                XReflect.callMethod(localService, "updateVivoPowerSaveWhitelist", DOZE_EXEMPT_LIST_TYPE, bundle)
            }.onFailure {
                Logger.error("热同步云 Doze 白名单失败", it)
            }
        } finally {
            selfCall.remove()
        }
    }

    fun onHotReloading() {
        VivoCloudRuntimeStore.onHotReloading()
    }
}
