package io.github.wmdhs12138.millet.core

import android.content.Context
import android.content.pm.PackageManager

/** 冲突环境严重等级。 */
enum class ConflictSeverity {
    /** 会直接与 vivo 冻结栈争抢或拦截冻结/解冻的底线冲突。 */
    CRITICAL,
    /** 已确认并发运行的同类冻结模块或重叠 system_server Hook，可能造成策略冲突。 */
    WARNING,
    /** 已安装但当前未获 Root 授权无法核验启用状态的模块提示。 */
    INFO,
}

/** 冲突来源分类。 */
enum class ConflictCategory(val label: String) {
    ROOT_MODULE(Tx.of("hookcheck_conflict_cat_root_module")),
    APP_PACKAGE(Tx.of("hookcheck_conflict_cat_app_package")),
}

/** 检测页内部使用的「富文本」内联 [Tx] 片段。 */
internal object TxInline {
    const val OPEN: Char = '\u0003'
    const val CLOSE: Char = '\u0004'
    val TOKEN_REGEX: Regex = Regex("\u0003([^\u0004]*)\u0004")

    fun wrap(s: String): String = if (Tx.isEncoded(s)) "$OPEN$s$CLOSE" else s

    fun of(name: String, vararg args: Any?): String = wrap(Tx.of(name, *args))

    fun plural(name: String, count: Int, vararg args: Any?): String = wrap(Tx.plural(name, count, *args))
}

/** 单条冲突检测命中记录。 */
data class ConflictItem(
    val id: String,
    val category: ConflictCategory,
    val severity: ConflictSeverity,
    val title: String,
    val detail: String,
    val suggestion: String,
)

/** 冲突环境扫描报告（只读结果，支持在诊断面板与主页状态卡复用）。 */
data class ConflictReport(
    val items: List<ConflictItem> = emptyList(),
    val scannedRootModules: Boolean = false,
    val lsposedStateVerified: Boolean = false,
) {
    val hasCritical: Boolean get() = items.any { it.severity == ConflictSeverity.CRITICAL }
    val hasWarning: Boolean get() = items.any { it.severity == ConflictSeverity.WARNING }
    val hasInfo: Boolean get() = items.any { it.severity == ConflictSeverity.INFO }
    val isClean: Boolean get() = items.isEmpty()

    companion object {
        val EMPTY = ConflictReport()
    }
}

/** 从 `/data/adb/modules` 扫描到的已启用 Root 模块摘要（用于纯 JVM 单元测试注入）。 */
data class ScannedRootModule(
    val id: String,
    val name: String,
    val disabledPropsInScripts: List<String> = emptyList(),
)

/**
 * vivo OriginOS 冲突环境检测器。
 *
 * 收录会在 system_server 内拦截/接管 vivo fast_freezer 链路或与之争抢 cgroup 冻结权的模块：
 * 1. LSPosed 模块（FuckVivoFreeze / OriginHooks / oxidize 等）在启用且勾选 system 作用域时告警；
 * 2. 第三方独立墓碑 App（Freezeit / CFreezer / Cirno / NoActive）；
 * 3. 已启用的 Root 模块（按模块目录名识别）。
 *
 * 只读扫描，不启动后台线程或持久化写入。
 */
object ConflictEnvironmentDetector {

    private data class KnownAppRule(
        val packageName: String,
        val displayName: String,
        val severity: ConflictSeverity,
        val isLsposedModule: Boolean,
        val detail: String,
        val suggestion: String,
    )

    private data class KnownRootModuleRule(
        val idLower: String,
        val displayName: String,
        val severity: ConflictSeverity,
        val detail: String,
        val suggestion: String,
    )

    private val KNOWN_CONFLICT_APPS: List<KnownAppRule> = listOf(
        KnownAppRule(
            packageName = "com.trae.fuckvivofreeze",
            displayName = "FuckVivoFreeze",
            severity = ConflictSeverity.CRITICAL,
            isLsposedModule = true,
            detail = Tx.of("hookcheck_conflict_fuckvivofreeze_detail"),
            suggestion = Tx.of("hookcheck_conflict_fuckvivofreeze_suggestion"),
        ),
        KnownAppRule(
            packageName = "com.originhooks.app",
            displayName = "OriginHooks",
            severity = ConflictSeverity.WARNING,
            isLsposedModule = true,
            detail = Tx.of("hookcheck_conflict_originhooks_detail"),
            suggestion = Tx.of("hookcheck_conflict_originhooks_suggestion"),
        ),
        KnownAppRule(
            packageName = "com.keepnotif",
            displayName = "revivo",
            severity = ConflictSeverity.WARNING,
            isLsposedModule = true,
            detail = Tx.of("hookcheck_conflict_revivo_detail"),
            suggestion = Tx.of("hookcheck_conflict_revivo_suggestion"),
        ),
        KnownAppRule(
            packageName = "nep.timeline.cfreezer",
            displayName = "CFreezer",
            severity = ConflictSeverity.WARNING,
            isLsposedModule = true,
            detail = Tx.of("hookcheck_conflict_cfreezer_detail"),
            suggestion = Tx.of("hookcheck_conflict_cfreezer_suggestion"),
        ),
        KnownAppRule(
            packageName = "nep.timeline.cirno",
            displayName = "Cirno",
            severity = ConflictSeverity.WARNING,
            isLsposedModule = true,
            detail = Tx.of("hookcheck_conflict_cirno_detail"),
            suggestion = Tx.of("hookcheck_conflict_cirno_suggestion"),
        ),
        KnownAppRule(
            packageName = "cn.myflv.noactive",
            displayName = "NoActive",
            severity = ConflictSeverity.WARNING,
            isLsposedModule = true,
            detail = Tx.of("hookcheck_conflict_noactive_detail"),
            suggestion = Tx.of("hookcheck_conflict_noactive_suggestion"),
        ),
        KnownAppRule(
            packageName = "io.github.jark006.freezeit",
            displayName = Tx.of("hookcheck_conflict_freezeit_name"),
            severity = ConflictSeverity.WARNING,
            isLsposedModule = false,
            detail = Tx.of("hookcheck_conflict_freezeit_detail"),
            suggestion = Tx.of("hookcheck_conflict_freezeit_suggestion"),
        ),
    )

    private val KNOWN_ROOT_MODULES: List<KnownRootModuleRule> = listOf(
        KnownRootModuleRule(
            idLower = "lib_tombstone",
            displayName = Tx.of("hookcheck_conflict_lib_tombstone_name"),
            severity = ConflictSeverity.CRITICAL,
            detail = Tx.of("hookcheck_conflict_lib_tombstone_detail"),
            suggestion = Tx.of("hookcheck_conflict_lib_tombstone_suggestion"),
        ),
        KnownRootModuleRule(
            idLower = "freezeit",
            displayName = Tx.of("hookcheck_conflict_freezeit_root_name"),
            severity = ConflictSeverity.CRITICAL,
            detail = Tx.of("hookcheck_conflict_freezeit_root_detail"),
            suggestion = Tx.of("hookcheck_conflict_freezeit_root_suggestion"),
        ),
        KnownRootModuleRule(
            idLower = "frozen",
            displayName = Tx.of("hookcheck_conflict_frozen_root_name"),
            severity = ConflictSeverity.CRITICAL,
            detail = Tx.of("hookcheck_conflict_frozen_root_detail"),
            suggestion = Tx.of("hookcheck_conflict_frozen_root_suggestion"),
        ),
        KnownRootModuleRule(
            idLower = "fuckvivofreeze",
            displayName = "FuckVivoFreeze",
            severity = ConflictSeverity.CRITICAL,
            detail = Tx.of("hookcheck_conflict_fuckvivofreeze_root_detail"),
            suggestion = Tx.of("hookcheck_conflict_fuckvivofreeze_root_suggestion"),
        ),
        KnownRootModuleRule(
            idLower = "universal-gms-doze",
            displayName = "Universal GMS Doze",
            severity = ConflictSeverity.WARNING,
            detail = Tx.of("hookcheck_conflict_gms_doze_detail"),
            suggestion = Tx.of("hookcheck_conflict_gms_doze_suggestion"),
        ),
    )

    private val KNOWN_ROOT_MODULE_BY_ID: Map<String, KnownRootModuleRule> =
        KNOWN_ROOT_MODULES.associateBy { it.idLower }

    private const val MAX_ROOT_MODULES_SCAN = 64

    /** 纯函数冲突评估入口。 */
    fun evaluate(
        enabledPackages: Set<String>,
        rootModules: List<ScannedRootModule>,
        scannedRootModules: Boolean = false,
        lsposedModules: Map<String, LsposedModuleState>? = null,
    ): ConflictReport {
        val items = ArrayList<ConflictItem>()

        val reportedModuleIds = HashSet<String>()
        for (mod in rootModules) {
            val idLower = mod.id.trim().lowercase()
            if (idLower.isEmpty() || !reportedModuleIds.add(idLower)) continue
            val known = KNOWN_ROOT_MODULE_BY_ID[idLower]
                ?: KNOWN_ROOT_MODULES.firstOrNull { idLower.contains(it.idLower) }
            if (known != null) {
                items.add(
                    ConflictItem(
                        id = "root_mod_$idLower",
                        category = ConflictCategory.ROOT_MODULE,
                        severity = known.severity,
                        title = Tx.of("hookcheck_conflict_title_with_id", known.displayName, mod.id),
                        detail = known.detail,
                        suggestion = known.suggestion,
                    )
                )
            } else if (mod.detailContainsFreezerHook()) {
                val displayName = mod.name.ifBlank { mod.id }
                items.add(
                    ConflictItem(
                        id = "root_mod_script_$idLower",
                        category = ConflictCategory.ROOT_MODULE,
                        severity = ConflictSeverity.WARNING,
                        title = Tx.of("hookcheck_conflict_script_module_title", displayName, mod.id),
                        detail = Tx.of(
                            "hookcheck_conflict_script_module_detail",
                            mod.disabledPropsInScripts.joinToString(", "),
                        ),
                        suggestion = Tx.of("hookcheck_conflict_script_module_suggestion", displayName),
                    )
                )
            }
        }

        for (rule in KNOWN_CONFLICT_APPS) {
            if (rule.packageName !in enabledPackages) continue
            if (rule.isLsposedModule) {
                if (lsposedModules != null) {
                    val lsposed = lsposedModules[rule.packageName]
                    if (lsposed == null || !lsposed.hooksFrozenPipeline) continue
                    items.add(
                        ConflictItem(
                            id = "app_${rule.packageName}",
                            category = ConflictCategory.APP_PACKAGE,
                            severity = rule.severity,
                            title = Tx.of("hookcheck_conflict_title_with_pkg", rule.displayName, rule.packageName),
                            detail = rule.detail,
                            suggestion = rule.suggestion,
                        )
                    )
                } else {
                    items.add(
                        ConflictItem(
                            id = "app_${rule.packageName}",
                            category = ConflictCategory.APP_PACKAGE,
                            severity = ConflictSeverity.INFO,
                            title = Tx.of("hookcheck_conflict_title_with_pkg", rule.displayName, rule.packageName),
                            detail = Tx.of("hookcheck_conflict_unverified_lsposed_detail"),
                            suggestion = Tx.of("hookcheck_conflict_unverified_lsposed_suggestion"),
                        )
                    )
                }
            } else {
                items.add(
                    ConflictItem(
                        id = "app_${rule.packageName}",
                        category = ConflictCategory.APP_PACKAGE,
                        severity = rule.severity,
                        title = Tx.of("hookcheck_conflict_title_with_pkg", rule.displayName, rule.packageName),
                        detail = rule.detail,
                        suggestion = rule.suggestion,
                    )
                )
            }
        }

        val sorted = items.sortedWith(
            compareBy<ConflictItem> { it.severity.ordinal }
                .thenBy { it.category.ordinal }
                .thenBy { it.id }
        )
        return ConflictReport(
            items = sorted,
            scannedRootModules = scannedRootModules,
            lsposedStateVerified = lsposedModules != null,
        )
    }

    private fun ScannedRootModule.detailContainsFreezerHook(): Boolean =
        disabledPropsInScripts.any {
            val v = it.lowercase()
            "freezer" in v || "fast_freeze" in v || "setprocessfrozen" in v
        }

    /** 按需扫描本机冲突模块与（已授 Root 时）Root 模块目录。 */
    fun scan(context: Context, allowRootPrompt: Boolean = false): ConflictReport {
        if (allowRootPrompt && !RootHelper.isRootGranted) {
            try {
                RootHelper.requestRoot(5_000L)
            } catch (_: Throwable) {
            }
        }
        val enabledPackages = scanEnabledConflictPackages(context)
        val (rootModules, scannedRoot) = scanEnabledRootModules()
        val lsposedModules = LsposedModuleReader.read(context)
        return evaluate(
            enabledPackages = enabledPackages,
            rootModules = rootModules,
            scannedRootModules = scannedRoot,
            lsposedModules = lsposedModules,
        )
    }

    private fun scanEnabledConflictPackages(context: Context): Set<String> {
        val pm = context.packageManager
        val matched = LinkedHashSet<String>()
        for (rule in KNOWN_CONFLICT_APPS) {
            val info = runCatching { pm.getApplicationInfo(rule.packageName, 0) }.getOrNull() ?: continue
            if (!info.enabled) continue
            val state = runCatching { pm.getApplicationEnabledSetting(rule.packageName) }
                .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
            val disabled = state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
            if (!disabled) matched.add(rule.packageName)
        }
        return matched
    }

    /** 仅在已获得 Root 授权时执行一次轻量只读扫描 `/data/adb/modules`。 */
    private fun scanEnabledRootModules(): Pair<List<ScannedRootModule>, Boolean> {
        if (!RootHelper.isRootGranted) return emptyList<ScannedRootModule>() to false
        val script = """
            n=0
            for d in /data/adb/modules/*; do
              [ -d "${'$'}d" ] || continue
              [ -f "${'$'}d/disable" ] && continue
              [ -f "${'$'}d/remove" ] && continue
              n=${'$'}((n+1))
              [ "${'$'}n" -gt $MAX_ROOT_MODULES_SCAN ] && break
              id=${'$'}{d##*/}
              name=""
              if [ -f "${'$'}d/module.prop" ]; then
                name=${'$'}(grep -m1 '^name=' "${'$'}d/module.prop" 2>/dev/null | cut -d= -f2- | tr '|\r\n' '   ')
              fi
              hits=""
              if [ -f "${'$'}d/service.sh" ]; then
                for k in freezer fast_freeze cgroup.freeze; do
                  if grep -Eiq "${'$'}k" "${'$'}d/service.sh" 2>/dev/null; then
                    hits="${'$'}hits,${'$'}k"
                  fi
                done
              fi
              printf '%s|%s|%s\n' "${'$'}id" "${'$'}name" "${'$'}{hits#,}"
            done
        """.trimIndent()
        val lines = runCatching { RootHelper.execSu(script) }.getOrNull() ?: return emptyList<ScannedRootModule>() to false
        return parseRootModuleScanOutput(lines) to true
    }

    internal fun parseRootModuleScanOutput(lines: List<String>): List<ScannedRootModule> {
        val result = ArrayList<ScannedRootModule>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split('|', limit = 3)
            val id = parts.getOrNull(0)?.trim().orEmpty()
            if (id.isEmpty()) continue
            val name = parts.getOrNull(1)?.trim().orEmpty()
            val hits = parts.getOrNull(2)
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                .orEmpty()
            result.add(ScannedRootModule(id = id, name = name, disabledPropsInScripts = hits))
        }
        return result
    }
}
