package io.github.wmdhs12138.millet.core

/**
 * vivo 官方云控 / 配置文件里的应用名单快照。
 *
 * 数据有两个来源：
 * 1. UEPP 插件配置（`/data/bbkcore/pem/uepp/unified/<pluginId>/` 下的 XML，没有云下发覆盖时
 *    回退到 `/system/etc/uepp/plugins/<pluginId>/default.xml`）：FreezeApp 的 /freeze 组与
 *    DozeWhiteAppPlugin 的 doze_white / doze_exempt_list。
 * 2. system_server 运行期实际收到的名单：FrozenConfig.updateNonFreezableList（按来源分类，
 *    如 ABE allow_list 的 `abe_allowed`）与 DeviceIdleController 的 `pem_doze_exempt_list`。
 *
 * 运行期名单来自 Hook 捕获，能反映当前真正进入系统的那一份；UEPP 文件来自 PEM 的本地配置，
 * 反映 PEM 自己会读取的官方名单。
 */
data class VivoCloudLists(
    /** FreezeApp /freeze white_list：官方免冻名单。 */
    val freezeWhite: Set<String> = emptySet(),
    /** FreezeApp /freeze unfreeze_list：官方特殊解冻名单。 */
    val freezeUnfreeze: Set<String> = emptySet(),
    /** FreezeApp /freeze force_freeze_list：官方强制冻结名单。 */
    val freezeForce: Set<String> = emptySet(),
    /** DozeWhiteAppPlugin doze_white：Doze 云白名单。 */
    val dozeWhite: Set<String> = emptySet(),
    /** DozeWhiteAppPlugin doze_exempt_list：Doze 额外豁免名单。 */
    val dozeExempt: Set<String> = emptySet(),
    /** system_server 运行期收到的免冻来源：来源名 -> 包名集合。 */
    val runtimeNonFreezable: Map<String, Set<String>> = emptyMap(),
    /** DeviceIdleController 收到的 pem_doze_exempt_list。 */
    val runtimeDozeExempt: Set<String> = emptySet(),
    /** VivoBackgroundActivityController 读取的 BackgroundActivityWhite（callerWhite / calledWhite）。 */
    val backgroundWhite: Set<String> = emptySet(),
    /** VivoBackgroundActivityController 读取的 BackgroundActivityBlack（systemBlack 与组件黑名单）。 */
    val backgroundBlack: Set<String> = emptySet(),
    /** UEPP 配置文件路径（用于界面说明数据来源）。 */
    val configSource: String = "",
    /** 最近一次捕获 / 读取的时间。 */
    val updatedAtMs: Long = 0L,
) {
    /** PEM 云免冻 + 系统运行期免冻来源的并集（应用页标签用）。 */
    val freezeTabPackages: Set<String> =
        freezeWhite + runtimeNonFreezable.values.flatten()

    /** Doze 相关云名单并集（应用页标签用）。 */
    val dozeTabPackages: Set<String> = dozeWhite + dozeExempt + runtimeDozeExempt

    /** 官方强制冻结 + 特殊解冻（只读展示）。 */
    val forceTabPackages: Set<String> = freezeForce + freezeUnfreeze

    val hasData: Boolean
        get() = freezeWhite.isNotEmpty() || freezeUnfreeze.isNotEmpty() || freezeForce.isNotEmpty() ||
            dozeWhite.isNotEmpty() || dozeExempt.isNotEmpty() ||
            runtimeNonFreezable.values.any { it.isNotEmpty() } || runtimeDozeExempt.isNotEmpty() ||
            backgroundWhite.isNotEmpty() || backgroundBlack.isNotEmpty()

    /** 运行期免冻来源并集。 */
    val runtimeFreezeUnion: Set<String>
        get() = runtimeNonFreezable.values.flatten().toSet()
}

/** vivo 云名单的纯函数策略判定（可 JVM 单测）。 */
object VivoCloudPolicy {
    /** ABE 权限名单（reportEventToFrozen 的 allow_list 事件），来源标记为 abe_allowed。 */
    const val TYPE_ABE_ALLOWED = "abe_allowed"

    /** 配置名名单（PEM / ABE 配置下发的 package_list）。 */
    const val TYPE_CONFIG_FILE = "config_file"

    /** 受云免冻开关控制的运行期免冻来源。 */
    val BLOCKABLE_NON_FREEZABLE_TYPES = setOf(TYPE_ABE_ALLOWED, TYPE_CONFIG_FILE)

    const val DOZE_LIST_TYPE_PREFIX = "pem_doze"

    fun shouldBlockNonFreezable(listType: String, prefs: PrefsSnapshot): Boolean =
        prefs.blockCloudFrozenWhitelist && listType in BLOCKABLE_NON_FREEZABLE_TYPES

    fun shouldBlockDozeList(listType: String, prefs: PrefsSnapshot): Boolean =
        prefs.blockCloudDozeWhitelist && listType.startsWith(DOZE_LIST_TYPE_PREFIX)
}

/**
 * 云名单的 Binder 字符串协议。
 *
 * 行协议：首行 v1，之后每行 `<tag>|<value>`：
 * - F 云免冻 / U 特殊解冻 / X 强制冻结 / D Doze 云白 / E Doze 额外豁免
 * - R 运行期免冻：`type=pkg,pkg;type2=pkg`
 * - Z 运行期 Doze：pkg,pkg
 * - A updatedAtMs / S 配置来源
 */
object VivoCloudListCodec {
    private const val VERSION = "v1"

    fun encode(lists: VivoCloudLists): String = buildString {
        append(VERSION)
        fun appendSet(tag: String, values: Set<String>) {
            append('\n').append(tag).append('|')
            append(values.asSequence().filter { it.isNotBlank() }.sorted().joinToString(","))
        }
        appendSet("F", lists.freezeWhite)
        appendSet("U", lists.freezeUnfreeze)
        appendSet("X", lists.freezeForce)
        appendSet("D", lists.dozeWhite)
        appendSet("E", lists.dozeExempt)
        appendSet("Z", lists.runtimeDozeExempt)
        appendSet("W", lists.backgroundWhite)
        appendSet("K", lists.backgroundBlack)
        append('\n').append("R|")
        append(
            lists.runtimeNonFreezable.entries
                .filter { it.value.isNotEmpty() }
                .sortedBy { it.key }
                .joinToString(";") { (type, packages) ->
                    type + "=" + packages.asSequence().filter { it.isNotBlank() }.sorted().joinToString(",")
                }
        )
        append('\n').append("A|").append(lists.updatedAtMs)
        append('\n').append("S|").append(lists.configSource.replace('\n', ' '))
    }

    fun decode(raw: String?): VivoCloudLists? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.split('\n')
        if (lines.firstOrNull()?.trim() != VERSION) return null
        var freezeWhite: Set<String> = emptySet()
        var freezeUnfreeze: Set<String> = emptySet()
        var freezeForce: Set<String> = emptySet()
        var dozeWhite: Set<String> = emptySet()
        var dozeExempt: Set<String> = emptySet()
        var runtimeDoze: Set<String> = emptySet()
        var backgroundWhite: Set<String> = emptySet()
        var backgroundBlack: Set<String> = emptySet()
        var runtime: Map<String, Set<String>> = emptyMap()
        var updatedAt = 0L
        var source = ""
        var seen = false
        for (line in lines.drop(1)) {
            if (line.length < 2 || line[1] != '|') continue
            val tag = line[0]
            val value = line.substring(2)
            when (tag) {
                'F' -> { freezeWhite = splitPackages(value); seen = true }
                'U' -> { freezeUnfreeze = splitPackages(value); seen = true }
                'X' -> { freezeForce = splitPackages(value); seen = true }
                'D' -> { dozeWhite = splitPackages(value); seen = true }
                'E' -> { dozeExempt = splitPackages(value); seen = true }
                'Z' -> { runtimeDoze = splitPackages(value); seen = true }
                'W' -> { backgroundWhite = splitPackages(value); seen = true }
                'K' -> { backgroundBlack = splitPackages(value); seen = true }
                'R' -> {
                    val map = LinkedHashMap<String, Set<String>>()
                    for (entry in value.split(';')) {
                        val idx = entry.indexOf('=')
                        if (idx <= 0) continue
                        val type = entry.substring(0, idx).trim()
                        if (type.isEmpty()) continue
                        val packages = splitPackages(entry.substring(idx + 1))
                        if (packages.isNotEmpty()) map[type] = packages
                    }
                    runtime = map
                    seen = true
                }
                'A' -> value.trim().toLongOrNull()?.let { updatedAt = it }
                'S' -> source = value
            }
        }
        if (!seen) return null
        return VivoCloudLists(
            freezeWhite = freezeWhite,
            freezeUnfreeze = freezeUnfreeze,
            freezeForce = freezeForce,
            dozeWhite = dozeWhite,
            dozeExempt = dozeExempt,
            runtimeNonFreezable = runtime,
            runtimeDozeExempt = runtimeDoze,
            backgroundWhite = backgroundWhite,
            backgroundBlack = backgroundBlack,
            configSource = source,
            updatedAtMs = updatedAt,
        )
    }

    private fun splitPackages(raw: String): Set<String> =
        raw.split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toCollection(LinkedHashSet())
}
