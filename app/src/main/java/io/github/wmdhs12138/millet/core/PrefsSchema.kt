package io.github.wmdhs12138.millet.core

import java.util.Locale

/**
 * 配置 Schema 版本与防御性清洗器。
 *
 * 确保无论是 UI 进程首启升级、备份导入还是 Hook 进程读取远程配置，
 * 8 个策略集合的互斥/依附关系与日志枚举值始终保持合法一致。
 */
object PrefsSchema {

    /**
     * v5：恢复独立的「禁止篡改省电白名单」开关（默认开启）。
     * v4：恢复 vivo 云名单的云 Doze / 云免冻屏蔽开关（默认屏蔽）。
     * v3 曾移除旧版云端名单与省电白名单保护开关。
     */
    const val CURRENT_VERSION = 5

    /** 仅存储在 UI 本地 SharedPreferences 中的结构版本号，不进入 RemotePreferences。 */
    const val KEY_SCHEMA_VERSION = "prefsSchemaVersion"

    data class SanitizeResult(
        val snapshot: PrefsSnapshot,
        val modified: Boolean,
    )

    fun normalizeLogType(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "xposed", "file" -> raw.trim().lowercase(Locale.ROOT)
        else -> PrefsDefaults.LOG_TYPE
    }

    fun normalizeLogLevel(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "debug", "d" -> "debug"
        "info", "i", "verbose", "v" -> "info"
        "warn", "w" -> "warn"
        "error", "e" -> "error"
        else -> PrefsDefaults.LOG_LEVEL
    }

    /**
     * 对 [PrefsSnapshot] 进行防御性清洗（策略集合安全优先收敛 + 日志配置归一化）。
     */
    fun sanitizeSnapshot(raw: PrefsSnapshot): SanitizeResult {
        val rawSets = linkedMapOf(
            PrefsKeys.WHITE_APP_SET to raw.whiteAppSet,
            PrefsKeys.MESSAGE_APP_SET to raw.messageAppSet,
            PrefsKeys.FORCE_FREEZE_SET to raw.forceFreezeSet,
            PrefsKeys.BLOCK_THAW_SET to raw.blockThawSet,
            PrefsKeys.FORBID_SYNC_BINDER_SET to raw.forbidSyncBinderSet,
            PrefsKeys.NOT_FREEZE_WHEN_HAS_FGS_SET to raw.notFreezeWhenHasFgsSet,
            PrefsKeys.IGNORE_NETWORK_WAKE_SET to raw.ignoreNetworkWakeSet,
            PrefsKeys.DOWNLOAD_PROTECT_SET to raw.downloadProtectSet,
            PrefsKeys.PROCESS_DECOUPLE_APP_SET to raw.processDecoupleAppSet,
        )
        val (cleanSets, setsModified) = PolicyRules.sanitizePolicySets(rawSets)
        val cleanWhiteSet = cleanSets.getValue(PrefsKeys.WHITE_APP_SET)
        val cleanOomProtect = OomRetentionPolicy.sanitizeEntries(raw.oomProtectSet)
            .filterTo(LinkedHashSet()) { entry ->
                val target = OomRetentionPolicy.parseEntry(entry)?.first
                target != null && target !in cleanWhiteSet
            }
        val oomModified = cleanOomProtect != raw.oomProtectSet
        val cleanProcessNeverFreeze = ProcessNeverFreezePolicy.sanitizeEntries(raw.processNeverFreezeSet)
        val processNeverFreezeModified = cleanProcessNeverFreeze != raw.processNeverFreezeSet
        val cleanLogType = normalizeLogType(raw.logType)
        val cleanLogLevel = normalizeLogLevel(raw.logLevel)
        val logModified = cleanLogType != raw.logType || cleanLogLevel != raw.logLevel
        if (!setsModified && !oomModified && !processNeverFreezeModified && !logModified) {
            return SanitizeResult(raw, modified = false)
        }
        val cleaned = raw.copy(
            whiteAppSet = cleanSets.getValue(PrefsKeys.WHITE_APP_SET),
            messageAppSet = cleanSets.getValue(PrefsKeys.MESSAGE_APP_SET),
            forceFreezeSet = cleanSets.getValue(PrefsKeys.FORCE_FREEZE_SET),
            blockThawSet = cleanSets.getValue(PrefsKeys.BLOCK_THAW_SET),
            forbidSyncBinderSet = cleanSets.getValue(PrefsKeys.FORBID_SYNC_BINDER_SET),
            notFreezeWhenHasFgsSet = cleanSets.getValue(PrefsKeys.NOT_FREEZE_WHEN_HAS_FGS_SET),
            ignoreNetworkWakeSet = cleanSets.getValue(PrefsKeys.IGNORE_NETWORK_WAKE_SET),
            oomProtectSet = cleanOomProtect,
            downloadProtectSet = cleanSets.getValue(PrefsKeys.DOWNLOAD_PROTECT_SET),
            processDecoupleAppSet = cleanSets.getValue(PrefsKeys.PROCESS_DECOUPLE_APP_SET),
            processNeverFreezeSet = cleanProcessNeverFreeze,
            logType = cleanLogType,
            logLevel = cleanLogLevel,
        )
        return SanitizeResult(cleaned, modified = true)
    }
}
