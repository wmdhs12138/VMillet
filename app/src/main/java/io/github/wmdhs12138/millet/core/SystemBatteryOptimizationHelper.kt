package io.github.wmdhs12138.millet.core

import android.content.Context
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * AOSP 电池优化白名单辅助工具（vivo 版）：
 * - 开启“免冻结白名单”时把应用加入 AOSP 电池优化 / Doze 白名单，并放开后台运行 AppOps；
 * - 关闭时移出 AOSP 白名单并恢复 AppOps 默认值；
 * - 同时通过 ABE provider 写入 vivo 的「允许后台耗电 / 智能控制」策略，记录原值供清理回滚。
 *
 * 优先走模块 IPC：system_server 里的模块直接调用上面几个内部入口，不需要 Root、也不会弹授权提示。
 * 只有模块没启用（Binder 拿不到）时，才退回 Root 脚本兜底 —— 那时把多条命令拼成一段脚本一次执行，
 * 避免 5～6 次授权请求。
 */
object SystemBatteryOptimizationHelper {

    /**
     * 将指定应用加入 AOSP 电池优化白名单（忽略电池优化）。
     *
     * @return 是否成功（模块 IPC 与 Root 兜底都失败时为 false）
     */
    suspend fun setAppIgnoringBatteryOptimization(
        context: Context,
        packageName: String,
        recordJournal: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        val previousNoRestrict = if (recordJournal) {
            BatteryPolicyHelper.isPackageNoRestrict(context, packageName)
        } else {
            false
        }
        val previousVivoMode = if (recordJournal) {
            VivoBinderClient.queryVivoPowerMode(packageName) ?: VivoPowerPolicy.UNKNOWN
        } else {
            VivoPowerPolicy.UNKNOWN
        }

        // 1. 模块在系统进程里，直接写，无需 Root
        val viaModule = runCatching {
            VivoBinderClient.applyBatteryPolicy(packageName, noRestrict = true)
        }.getOrNull()
        if (viaModule == true) {
            if (recordJournal) {
                BatteryPolicyJournal.recordApplied(context, packageName, previousNoRestrict, newNoRestrict = true)
                VivoPowerPolicyJournal.recordApplied(
                    context,
                    packageName,
                    previousVivoMode,
                    VivoPowerPolicy.ALLOW_BACKGROUND,
                )
            }
            Logger.info("AOSP 电池优化白名单已由模块写入: $packageName")
            return@withContext true
        }

        // 2. 模块缺席：退回 Root 脚本
        if (!RootHelper.isRootGranted) {
            RootHelper.requestRoot()
        }

        val viaRoot = runCatching {
            RootHelper.execSu(buildNoRestrictScript(packageName))
            BatteryPolicyHelper.isPackageNoRestrict(context, packageName)
        }.getOrDefault(false)
        if (viaRoot && recordJournal) {
            BatteryPolicyJournal.recordApplied(context, packageName, previousNoRestrict, newNoRestrict = true)
        }
        if (!viaRoot) {
            Logger.warn("写入 AOSP 电池优化白名单失败（模块未接管且 Root 授权不可用）: $packageName")
        }
        viaRoot
    }

    /**
     * 将指定应用在系统设置里恢复为 AOSP 默认（重新纳入电池优化）。
     */
    suspend fun restoreAppBatteryOptimizationToDefault(
        context: Context,
        packageName: String,
        recordJournal: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        val previousNoRestrict = if (recordJournal) {
            BatteryPolicyHelper.isPackageNoRestrict(context, packageName)
        } else {
            true
        }
        val previousVivoMode = if (recordJournal) {
            VivoBinderClient.queryVivoPowerMode(packageName) ?: VivoPowerPolicy.UNKNOWN
        } else {
            VivoPowerPolicy.UNKNOWN
        }

        val viaModule = runCatching {
            VivoBinderClient.applyBatteryPolicy(packageName, noRestrict = false)
        }.getOrNull()
        if (viaModule == true) {
            if (recordJournal) {
                BatteryPolicyJournal.recordApplied(context, packageName, previousNoRestrict, newNoRestrict = false)
                VivoPowerPolicyJournal.recordApplied(
                    context,
                    packageName,
                    previousVivoMode,
                    VivoPowerPolicy.SMART_CONTROL,
                )
            }
            Logger.info("AOSP 电池优化白名单已由模块移出: $packageName")
            return@withContext true
        }

        if (!RootHelper.isRootGranted) {
            RootHelper.requestRoot()
        }

        val viaRoot = runCatching {
            RootHelper.execSu(buildRestoreScript(packageName))
            !BatteryPolicyHelper.isPackageNoRestrict(context, packageName)
        }.getOrDefault(false)
        if (viaRoot && recordJournal) {
            BatteryPolicyJournal.recordApplied(context, packageName, previousNoRestrict, newNoRestrict = false)
        }
        if (!viaRoot) {
            Logger.warn("恢复 AOSP 电池优化白名单失败（模块未接管且 Root 授权不可用）: $packageName")
        }
        viaRoot
    }

    /** Root 兜底：vivo 仅写 AOSP Doze 白名单与 AppOps。 */
    private fun buildNoRestrictScript(packageName: String): String = buildString {
        appendLine("dumpsys deviceidle whitelist +$packageName")
        appendLine("cmd appops set $packageName RUN_ANY_IN_BACKGROUND allow")
    }

    /** Root 兜底：恢复默认。 */
    private fun buildRestoreScript(packageName: String): String = buildString {
        appendLine("dumpsys deviceidle whitelist -$packageName")
        appendLine("cmd appops set $packageName RUN_ANY_IN_BACKGROUND default")
    }

}
