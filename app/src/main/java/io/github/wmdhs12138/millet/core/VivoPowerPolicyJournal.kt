package io.github.wmdhs12138.millet.core

import android.content.Context

/**
 * 记录模块改动过的 vivo 后台耗电策略原值（`packageName -> 原始 VivoPowerPolicy`）。
 *
 * 与 AOSP 电池白名单账本分开保存，便于清理时把系统设置页里的 vivo「智能控制 /
 * 允许后台耗电 / 限制后台耗电」恢复成模块改动前的模式。
 */
object VivoPowerPolicyJournal {

    private const val PREFS_NAME = "vmillet_vivo_power_policy_journal"
    private const val KEY_ENTRIES = "origin_entries"
    private const val MAX_ENTRIES = 512

    fun encode(entries: Map<String, Int>): String =
        entries.entries
            .asSequence()
            .filter { (pkg, mode) ->
                AppUidUtils.validPolicyTarget(pkg) &&
                    '#' !in pkg && '=' !in pkg && ';' !in pkg &&
                    VivoPowerPolicy.isKnown(mode)
            }
            .take(MAX_ENTRIES)
            .joinToString(";") { (pkg, mode) -> "$pkg=$mode" }

    fun decode(raw: String?): LinkedHashMap<String, Int> {
        val result = LinkedHashMap<String, Int>()
        if (raw.isNullOrBlank()) return result
        for (token in raw.split(';')) {
            val idx = token.indexOf('=')
            if (idx <= 0 || idx >= token.length - 1) continue
            val pkg = token.substring(0, idx).trim()
            val mode = token.substring(idx + 1).trim().toIntOrNull() ?: continue
            if (!AppUidUtils.validPolicyTarget(pkg) || '#' in pkg) continue
            if (!VivoPowerPolicy.isKnown(mode)) continue
            result[pkg] = mode
            if (result.size >= MAX_ENTRIES) break
        }
        return result
    }

    /**
     * 首次改动时记录原值；后续切回原值时移除账本。
     * 原始模式未知（0）或新目标未知时不记账。
     */
    fun recordChange(
        current: Map<String, Int>,
        packageName: String,
        originalMode: Int,
        newMode: Int,
    ): LinkedHashMap<String, Int> {
        val next = LinkedHashMap(current)
        if (!AppUidUtils.validPolicyTarget(packageName) || '#' in packageName) return next
        if (!VivoPowerPolicy.isKnown(originalMode) || !VivoPowerPolicy.isKnown(newMode)) return next
        val existingOrigin = next[packageName]
        if (existingOrigin == null) {
            if (originalMode != newMode && next.size < MAX_ENTRIES) {
                next[packageName] = originalMode
            }
        } else if (newMode == existingOrigin) {
            next.remove(packageName)
        }
        return next
    }

    fun readAll(context: Context): LinkedHashMap<String, Int> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return decode(prefs.getString(KEY_ENTRIES, null))
    }

    fun recordApplied(
        context: Context,
        packageName: String,
        originalMode: Int,
        newMode: Int,
    ) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val current = decode(prefs.getString(KEY_ENTRIES, null))
            val updated = recordChange(current, packageName, originalMode, newMode)
            if (updated != current) {
                prefs.edit().putString(KEY_ENTRIES, encode(updated)).apply()
            }
        } catch (_: Throwable) {}
    }

    fun remove(context: Context, packages: Collection<String>) {
        if (packages.isEmpty()) return
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val current = decode(prefs.getString(KEY_ENTRIES, null))
            var changed = false
            for (pkg in packages) {
                if (current.remove(pkg) != null) changed = true
            }
            if (changed) {
                prefs.edit().putString(KEY_ENTRIES, encode(current)).apply()
            }
        } catch (_: Throwable) {}
    }

    fun clear(context: Context) {
        try {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().remove(KEY_ENTRIES).apply()
        } catch (_: Throwable) {}
    }
}
