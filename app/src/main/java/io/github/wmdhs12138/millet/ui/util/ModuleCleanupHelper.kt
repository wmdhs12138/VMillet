package io.github.wmdhs12138.millet.ui.util

import android.content.Context
import io.github.wmdhs12138.millet.R
import io.github.wmdhs12138.millet.core.BatteryPolicyJournal
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.RootHelper
import io.github.wmdhs12138.millet.core.SystemBatteryOptimizationHelper
import io.github.wmdhs12138.millet.core.VivoPowerPolicyJournal
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * App 侧「清理系统残留（卸载前）」执行器。
 *
 * 优先走 `system_server` Binder 通道（免 Root）；若模块已禁用或未连接，仅在用户主动点击时
 * 尝试 Root 兜底清理 `/data/system/VMillet/`、强制 Doze 与省电策略账本。
 */
object ModuleCleanupHelper {

    data class CleanupUiResult(
        val success: Boolean,
        val summary: String,
    )

    suspend fun runCleanup(
        context: Context,
        revertBatteryPolicies: Boolean,
        pausePersistence: Boolean = false,
    ): CleanupUiResult = withContext(Dispatchers.IO) {
        val res = context.resources
        val separator = context.getString(R.string.settings_cleanup_list_separator)
        val journal = if (revertBatteryPolicies) BatteryPolicyJournal.readAll(context) else emptyMap()
        val vivoJournal = if (revertBatteryPolicies) VivoPowerPolicyJournal.readAll(context) else emptyMap()

        val viaModule = VivoBinderClient.cleanupResidue(
            batteryReverts = journal,
            deleteDataDir = true,
            pausePersistence = pausePersistence,
        )
        if (viaModule != null && viaModule.ok) {
            if (revertBatteryPolicies && journal.isNotEmpty()) {
                BatteryPolicyJournal.clear(context)
            }
            var vivoRestored = 0
            if (revertBatteryPolicies && vivoJournal.isNotEmpty()) {
                val restored = ArrayList<String>()
                for ((pkg, mode) in vivoJournal) {
                    if (VivoBinderClient.setVivoPowerMode(pkg, mode) == true) {
                        restored.add(pkg)
                    }
                }
                VivoPowerPolicyJournal.remove(context, restored)
                vivoRestored = restored.size
                if (restored.size == vivoJournal.size) {
                    VivoPowerPolicyJournal.clear(context)
                }
            }
            val totalReverted = viaModule.revertedBatteryCount + vivoRestored
            val details = buildList {
                add(res.getQuantityString(R.plurals.settings_cleanup_files, viaModule.deletedFilesCount, viaModule.deletedFilesCount))
                if (totalReverted > 0) {
                    add(res.getQuantityString(R.plurals.settings_cleanup_reverted, totalReverted, totalReverted))
                }
            }
            return@withContext CleanupUiResult(
                success = true,
                summary = context.getString(R.string.settings_cleanup_done, details.joinToString(separator)),
            )
        }

        // 模块未连接时退回 Root 兜底（兜底「先禁用 → 重启 → 再卸载」场景）
        if (!RootHelper.isRootGranted) {
            RootHelper.requestRoot()
        }
        if (!RootHelper.isRootGranted) {
            return@withContext CleanupUiResult(
                success = false,
                summary = context.getString(R.string.settings_cleanup_no_root),
            )
        }

        var revertedCount = 0
        if (revertBatteryPolicies && journal.isNotEmpty()) {
            val revertedPkgs = ArrayList<String>()
            for ((pkg, origNoRestrict) in journal) {
                val ok = if (origNoRestrict) {
                    SystemBatteryOptimizationHelper.setAppIgnoringBatteryOptimization(
                        context = context,
                        packageName = pkg,
                        recordJournal = false,
                    )
                } else {
                    SystemBatteryOptimizationHelper.restoreAppBatteryOptimizationToDefault(
                        context = context,
                        packageName = pkg,
                        recordJournal = false,
                    )
                }
                if (ok) {
                    revertedCount++
                    revertedPkgs.add(pkg)
                }
            }
            BatteryPolicyJournal.remove(context, revertedPkgs)
        }

        val script = buildString {
            appendLine("cmd deviceidle unforce 2>/dev/null || true")
            appendLine("rm -rf ${Logger.LOCAL_LOG_DIR}")
        }
        val execOk = runCatching {
            RootHelper.execSu(script)
            true
        }.getOrDefault(false)

        if (!execOk) {
            return@withContext CleanupUiResult(
                success = false,
                summary = context.getString(R.string.settings_cleanup_root_failed),
            )
        }
        val parts = buildList {
            add(context.getString(R.string.settings_cleanup_root_done))
            if (revertedCount > 0) add(res.getQuantityString(R.plurals.settings_cleanup_reverted, revertedCount, revertedCount))
        }
        CleanupUiResult(success = true, summary = parts.joinToString(separator))
    }

    internal fun shellSingleQuote(raw: String): String =
        "'${raw.replace("'", "'\\''")}'"

}
