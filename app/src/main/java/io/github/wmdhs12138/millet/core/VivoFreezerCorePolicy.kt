package io.github.wmdhs12138.millet.core

/**
 * vivo 冻结栈「核心就绪」判定。
 *
 * ROM 版本之间并非所有冻结/解冻重载都存在：例如旧版只有一种 `thaw` 重载，
 * `FreezeRecord` 的 `doFreeze` / `doThaw` 签名也可能随版本变化。此前把
 * V2–V12 全部当成必需项，任一可选重载缺失（SKIPPED_UNSUPPORTED）或安装失败，
 * `coreReg` 都会永久为 0，导致检测误报。
 *
 * 真正决定冻结栈是否可用的关键链路只有三类：
 * 1. 最终落点 `Process#setProcessFrozen`（V9，所有路径都会经过）；
 * 2. 至少一个冻结入口（FreezerManager 的 freeze / forceFreeze / freezeProcess，
 *    或 FreezeRecord#doFreeze）；
 * 3. 至少一个解冻入口（FreezerManager 的 thaw / forceThaw / thawProcess，
 *    或 FreezeRecord#doThaw）。
 *
 * V12（RMS 查杀跳过）以及各版本新增的云名单/保活点位属于增强项，不参与核心判定；
 * 它们的注册情况仍由 Hook 覆盖账本单独展示。
 */
object VivoFreezerCorePolicy {

    /** 所有冻结路径的最终落点。 */
    const val FINAL_SINK_ID = "V9"

    /** 冻结入口候选；任一安装即视为冻结侧有闸门。 */
    val FREEZE_ENTRY_IDS: List<String> = listOf("V2", "V3", "V4", "V10")

    /** 解冻入口候选；任一安装即视为解冻侧有闸门。 */
    val THAW_ENTRY_IDS: List<String> = listOf("V5", "V6", "V7", "V8", "V11")

    /** 参与核心判定的全部点位（用于诊断展示缺口）。 */
    val CORE_HOOK_IDS: Set<String> = buildSet {
        add(FINAL_SINK_ID)
        addAll(FREEZE_ENTRY_IDS)
        addAll(THAW_ENTRY_IDS)
    }

    /** 已安装点位是否覆盖冻结/解冻关键链路。 */
    fun isCoreReady(installedIds: Set<String>): Boolean =
        FINAL_SINK_ID in installedIds &&
            FREEZE_ENTRY_IDS.any { it in installedIds } &&
            THAW_ENTRY_IDS.any { it in installedIds }

    /** 尚未满足的核心要素，便于日志定位；满足时返回空列表。 */
    fun missingCoreRequirements(installedIds: Set<String>): List<String> = buildList {
        if (FINAL_SINK_ID !in installedIds) add(FINAL_SINK_ID)
        if (FREEZE_ENTRY_IDS.none { it in installedIds }) {
            add(FREEZE_ENTRY_IDS.joinToString("/"))
        }
        if (THAW_ENTRY_IDS.none { it in installedIds }) {
            add(THAW_ENTRY_IDS.joinToString("/"))
        }
    }

    /** 从账本的未安装点位中筛出属于核心链路的 id（含未满足分组时该组的全部候选）。 */
    fun missingCoreHookIds(missingIds: Collection<String>): List<String> =
        missingIds.asSequence()
            .filter { it in CORE_HOOK_IDS }
            .distinct()
            .sortedWith(compareBy<String> { hookSortKey(it) }.thenBy { it })
            .toList()

    private fun hookSortKey(id: String): Int =
        id.removePrefix("V").toIntOrNull() ?: Int.MAX_VALUE
}
