package io.github.wmdhs12138.millet.core

/** 单应用「为什么未冻结」诊断条目严重度。 */
enum class DiagnosisSeverity {
    /** 明确阻止系统冻结的硬原因（白名单、系统角色保护等）。 */
    BLOCKER,

    /** 当前运行态活跃占用（前台可见、音频、定位、前台服务等，结束后可恢复冻结）。 */
    ACTIVE,

    /** 辅助说明或上下文信息。 */
    INFO,
}

/** 单条应用未冻结诊断项。 */
data class AppFreezeDiagnosisItem(
    val code: String,
    val severity: DiagnosisSeverity,
    val title: String,
    val detail: String,
    val suggestion: String? = null,
)

/** system_server 按需返回的单应用未冻结实时诊断报告。 */
data class AppFreezeDiagnosisReport(
    val uid: Int,
    val packageName: String,
    /** vivo FreezerManager 是否就绪 */
    val freezerReady: Boolean,
    /** 该 UID 当前是否处于冻结态 */
    val uidFrozen: Boolean,
    val items: List<AppFreezeDiagnosisItem> = emptyList(),
)

/** 轻量编解码器（system_server 与 App 之间的 Binder 字符串协议）。 */
object AppFreezeDiagnosisCodec {

    private const val WIRE_VERSION = "v2"

    /** 相对时间（[Tx] 编码，UI 侧解析）；[ageMs] < 0 时返回空串。 */
    fun formatAge(ageMs: Long): String {
        if (ageMs < 0L) return ""
        val sec = ageMs / 1_000L
        return when {
            sec < 5L -> Tx.of("diag_age_just_now")
            sec < 60L -> Tx.plural("diag_age_seconds_ago", sec.toInt())
            sec < 3_600L -> Tx.plural("diag_age_minutes_ago", (sec / 60L).toInt())
            else -> Tx.plural("diag_age_hours_ago", (sec / 3_600L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    fun encode(report: AppFreezeDiagnosisReport): String = buildString {
        append(WIRE_VERSION)
            .append('|').append(report.uid)
            .append('|').append(sanitize(report.packageName))
            .append('|').append(if (report.freezerReady) 1 else 0)
            .append('|').append(if (report.uidFrozen) 1 else 0)
        for (item in report.items) {
            append('\n')
                .append(sanitize(item.code))
                .append('|').append(item.severity.name)
                .append('|').append(sanitize(item.title))
                .append('|').append(sanitize(item.detail))
                .append('|').append(sanitize(item.suggestion.orEmpty()))
        }
    }

    fun decode(raw: String?): AppFreezeDiagnosisReport? {
        if (raw.isNullOrBlank()) return null
        val lines = raw.split('\n')
        val header = lines.firstOrNull()?.split('|') ?: return null
        if (header.size < 5 || header[0] != WIRE_VERSION) return null
        val uid = header[1].toIntOrNull() ?: return null
        val pkg = header[2]
        val freezerReady = header[3] == "1"
        val uidFrozen = header[4] == "1"
        val items = ArrayList<AppFreezeDiagnosisItem>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val parts = line.split('|')
            if (parts.size < 4) continue
            val severity = runCatching { DiagnosisSeverity.valueOf(parts[1]) }
                .getOrDefault(DiagnosisSeverity.INFO)
            val suggestion = parts.getOrNull(4)?.takeIf { it.isNotBlank() }
            items.add(
                AppFreezeDiagnosisItem(
                    code = parts[0],
                    severity = severity,
                    title = parts[2],
                    detail = parts[3],
                    suggestion = suggestion,
                )
            )
        }
        return AppFreezeDiagnosisReport(
            uid = uid,
            packageName = pkg,
            freezerReady = freezerReady,
            uidFrozen = uidFrozen,
            items = items,
        )
    }

    // 只裁剪普通空白：Kotlin 默认 trim() 会把 U+001C..U+001F 视为空白，从而吃掉 Tx 编码的参数分隔符。
    private fun sanitize(input: String): String =
        input.replace('|', '/').replace('\n', ' ').replace('\r', ' ').trim { it == ' ' || it == '\t' }
}
