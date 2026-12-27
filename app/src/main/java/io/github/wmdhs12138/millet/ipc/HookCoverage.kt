package io.github.wmdhs12138.millet.ipc

import io.github.wmdhs12138.millet.core.HookInstallRegistry

/**
 * system_server 侧 Hook 覆盖与 vivo 宿主能力位汇总。
 *
 * vivo 版有两个作用域：`system`（system_server）与 `com.vivo.pem`。两者分别在各自进程内
 * 安装并记账，PEM 通过 Binder 把账本上报给 system_server，由 [HookCoverage] 汇总后给 App。
 */
data class HookCoverage(
    /** system_server 侧账本 */
    val system: HookInstallRegistry.Wire = HookInstallRegistry.Wire(),
    /** com.vivo.pem 侧账本（VP1–VP5） */
    val pem: HookInstallRegistry.Wire = HookInstallRegistry.Wire(),
    /** 宿主能力位，见 [CAP_*]；null 表示未上报 */
    val capabilities: Map<String, Boolean> = emptyMap()
) {

    private val reportedWires: List<HookInstallRegistry.Wire>
        get() = listOf(system, pem).filter { it.hasData }

    val installedCount: Int get() = reportedWires.sumOf { it.installed.coerceAtLeast(0) }
    val totalCount: Int get() = reportedWires.sumOf { it.total.coerceAtLeast(0) }
    val hasData: Boolean get() = reportedWires.isNotEmpty()
    val unsupportedIds: List<String> get() = reportedWires.flatMap { it.unsupported }
    val gatedIds: List<String> get() = reportedWires.flatMap { it.gated }
    val failedIds: List<String> get() = reportedWires.flatMap { it.failed }

    /** 查询宿主能力位：true = 确认存在，false = 确认不存在，null = 未上报 */
    fun capability(key: String): Boolean? = capabilities[key]

    fun missingOf(ids: Collection<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val skipped = (unsupportedIds + gatedIds + failedIds).toSet()
        return ids.filter { it in skipped }
    }

    /** 形如 `42/48` 的覆盖比；没有数据时返回 null。 */
    fun ratioOrNull(): String? =
        if (hasData && totalCount > 0) "$installedCount/$totalCount" else null

    fun encode(): String =
        "sys=${system.encode()}|pem=${pem.encode()}|caps=${encodeCapabilities(capabilities)}"

    companion object {

        // vivo 冻结栈能力位
        const val CAP_FREEZER_MANAGER = "freezer_manager"
        const val CAP_FREEZE_RECORD = "freeze_record"
        const val CAP_FREEZE_SUPERVISOR = "freeze_supervisor"
        const val CAP_FREEZER_HANDLE = "freezer_handle"
        const val CAP_RMS_KILL_SKIP = "rms_kill_skip"

        /** 全部核心冻结 Hook 已注册 */
        const val CAP_FREEZER_CORE = "freezer_core"

        /** 深度睡眠统计的观测点位是否齐备，缺失时统计会漏记。 */
        const val CAP_DOZE_OBS = "doze_obs"

        val EMPTY = HookCoverage()

        /** 合并能力位：任一来源探测到 true 即视为存在。 */
        fun mergeCapabilities(
            first: Map<String, Boolean>,
            second: Map<String, Boolean>
        ): Map<String, Boolean> {
            if (first.isEmpty()) return second
            if (second.isEmpty()) return first
            val merged = LinkedHashMap<String, Boolean>(first)
            for ((key, value) in second) {
                merged[key] = (merged[key] == true) || value
            }
            return merged
        }

        fun parseCapabilities(raw: String?): Map<String, Boolean> {
            if (raw.isNullOrBlank()) return emptyMap()
            return raw.split(',')
                .mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null
                    else part.substring(0, idx).trim() to (part.substring(idx + 1).trim() == "1")
                }
                .toMap()
        }

        private fun encodeCapabilities(caps: Map<String, Boolean>): String =
            caps.entries.joinToString(",") { (key, value) -> "$key=${if (value) 1 else 0}" }

        /** 解码 [encode] 的输出；兼容旧格式里的 `pk=` 段并忽略之。 */
        fun decode(raw: String?): HookCoverage {
            if (raw.isNullOrBlank()) return EMPTY
            val sections = raw.split('|')
                .mapNotNull { part ->
                    val idx = part.indexOf('=')
                    if (idx <= 0) null else part.substring(0, idx).trim() to part.substring(idx + 1)
                }.toMap()
            return HookCoverage(
                system = HookInstallRegistry.decodeWireFormat(sections["sys"]),
                pem = HookInstallRegistry.decodeWireFormat(sections["pem"]),
                capabilities = parseCapabilities(sections["caps"])
            )
        }
    }
}

private fun HookInstallRegistry.Wire.encode(): String = buildString {
    append("i=").append(installed)
    append(';').append("t=").append(total)
    append(';').append("u=").append(unsupported.joinToString(","))
    append(';').append("g=").append(gated.joinToString(","))
    append(';').append("f=").append(failed.joinToString(","))
}
