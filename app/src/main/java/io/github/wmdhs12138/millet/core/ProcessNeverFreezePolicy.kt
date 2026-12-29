package io.github.wmdhs12138.millet.core

/**
 * 进程解耦名单与匹配策略。
 *
 * 集合条目格式：`<策略目标>|<进程名>`。
 * 策略目标沿用 [AppUidUtils] 的包名/双开编码（如 `com.tencent.mm`、`com.tencent.mm#999`），
 * 进程名使用 `/proc/<pid>/cmdline` 或 `ProcessInfo.mProcName` 的完整名称
 * （主进程等于包名，子进程如 `com.tencent.mm:push`）。
 * 名单本身不授予任何权限；只有目标应用位于 `PROCESS_DECOUPLE_APP_SET` 时才参与冻结与可信唤醒判定。
 */
object ProcessNeverFreezePolicy {
    const val ENTRY_SEPARATOR = "|"
    const val MAX_ENTRIES = 512
    private const val MAX_PROCESS_NAME_LENGTH = 256

    data class DecodedEntry(
        val target: String,
        val packageName: String,
        val userId: Int,
        val processName: String,
    ) {
        val encoded: String
            get() = "$target$ENTRY_SEPARATOR$processName"
    }

    fun encodeEntry(packageName: String, uid: Int, processName: String): String? {
        if (!AppUidUtils.isManagedAppUid(uid)) return null
        if (!AppUidUtils.validPolicyTarget(packageName)) return null
        val target = AppUidUtils.encodeQueryTarget(packageName, uid)
        if (!AppUidUtils.validPolicyTarget(target)) return null
        val name = normalizeProcessName(processName) ?: return null
        return "$target$ENTRY_SEPARATOR$name"
    }

    fun normalizeEntry(raw: String): String? = decodeEntry(raw)?.encoded

    fun decodeEntry(raw: String): DecodedEntry? {
        val value = raw.trim()
        val separator = value.indexOf(ENTRY_SEPARATOR)
        if (separator <= 0 || separator == value.lastIndex) return null
        val target = value.substring(0, separator)
        if (!AppUidUtils.validPolicyTarget(target)) return null
        val processName = normalizeProcessName(value.substring(separator + 1)) ?: return null
        val (packageName, userId) = AppUidUtils.decodeQueryTarget(target)
        return DecodedEntry(
            target = target,
            packageName = packageName,
            userId = userId,
            processName = processName,
        )
    }

    fun isValidEntry(raw: String): Boolean = decodeEntry(raw) != null

    fun isValidProcessName(raw: String): Boolean = normalizeProcessName(raw) != null

    fun sanitizeEntries(values: Collection<String>): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        for (raw in values) {
            if (result.size >= MAX_ENTRIES) break
            val normalized = normalizeEntry(raw) ?: continue
            result.add(normalized)
        }
        return result
    }

    fun processNamesForApp(entries: Set<String>, packageName: String, uid: Int): Set<String> {
        if (entries.isEmpty() || !AppUidUtils.isManagedAppUid(uid)) return emptySet()
        val target = AppUidUtils.encodeQueryTarget(packageName, uid)
        return entries.asSequence()
            .mapNotNull { decodeEntry(it) }
            .filter { it.target == target }
            .mapTo(LinkedHashSet()) { it.processName }
    }

    fun matches(
        entries: Set<String>,
        uid: Int,
        packageNames: Collection<String>,
        processName: String?,
    ): Boolean {
        if (entries.isEmpty() || !AppUidUtils.isManagedAppUid(uid)) return false
        val name = normalizeProcessName(processName ?: return false) ?: return false
        for (packageName in packageNames) {
            if (!AppUidUtils.validPolicyTarget(packageName)) continue
            val target = AppUidUtils.encodeQueryTarget(packageName, uid)
            if (entries.contains("$target$ENTRY_SEPARATOR$name")) return true
        }
        return false
    }

    fun matches(
        entries: Set<String>,
        uid: Int,
        packageName: String?,
        processName: String?,
    ): Boolean {
        val packages = if (packageName.isNullOrBlank()) emptyList() else listOf(packageName)
        return matches(entries, uid, packages, processName)
    }

    /**
     * 只有应用开启了进程解耦开关，才让进程名单参与冻结/可信唤醒策略。
     */
    fun matchesDecoupledApp(
        entries: Set<String>,
        decoupledApps: Set<String>,
        uid: Int,
        packageNames: Collection<String>,
        processName: String?,
    ): Boolean {
        if (!AppUidUtils.containsAnyPolicyTarget(decoupledApps, packageNames, uid)) return false
        return matches(entries, uid, packageNames, processName)
    }

    private fun normalizeProcessName(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.length > MAX_PROCESS_NAME_LENGTH) return null
        if (ENTRY_SEPARATOR in value) return null
        if (value.any { it.isISOControl() }) return null
        return value
    }
}
