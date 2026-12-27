package io.github.wmdhs12138.millet.system

import android.app.AppOpsManager
import android.os.Binder
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.VivoPowerPolicy
import io.github.wmdhs12138.millet.core.XReflect

/**
 * 在 system_server 内应用 vivo 可管控的 AOSP 电池优化白名单与后台运行 AppOps。
 *
 * 同时写入 AOSP 的 Doze 白名单 / AppOps，并通过 ABE provider 更新 vivo 自己的
 * 「智能控制 / 允许后台耗电 / 限制后台耗电」真值；两者都写入后系统设置页与冻结器才会一致。
 * 全部写操作包在 Binder.clearCallingIdentity() 里。
 */
object BatteryPolicyApplier {

    private const val OP_RUN_ANY_IN_BACKGROUND = "android:run_any_in_background"

    /**
     * @param noRestrict true = 设为无限制；false = 恢复系统默认（重新纳入电池优化）
     * @return true 表示至少有一条策略写成功
     */
    fun apply(packageName: String, noRestrict: Boolean): Boolean {
        if (!AppUidUtils.validPolicyTarget(packageName) || '#' in packageName) return false
        val token = Binder.clearCallingIdentity()
        return try {
            val idle = applyDeviceIdle(packageName, noRestrict)
            val ops = applyAppOps(packageName, noRestrict)
            val vivo = applyVivoPowerMode(packageName, noRestrict)
            Logger.alwaysInfo(
                "电池策略[${if (noRestrict) "无限制" else "恢复默认"}] $packageName: " +
                    "doze=$idle appops=$ops vivo=$vivo "
            )
            idle || ops || vivo
        } catch (t: Throwable) {
            Logger.error("应用电池策略失败[$packageName]", t)
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun applyVivoPowerMode(packageName: String, noRestrict: Boolean): Boolean {
        val mode = if (noRestrict) {
            VivoPowerPolicy.ALLOW_BACKGROUND
        } else {
            VivoPowerPolicy.SMART_CONTROL
        }
        return VivoPowerPolicyWriter.setMode(packageName, mode)
    }

    private fun applyDeviceIdle(packageName: String, noRestrict: Boolean): Boolean {
        val controller = SystemState.deviceIdleController ?: return false
        val written = runCatching {
            if (noRestrict) addToPowerWhitelist(controller, packageName)
            else removeFromPowerWhitelist(controller, packageName)
        }.getOrElse {
            Logger.warn("Doze 白名单写入失败[$packageName]: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
        // 各版本的方法名与返回值都不一样（有的返回 int 数量、有的返回 boolean、Android 13 上还会
        // 因为包名由 user 名单还是系统名单管理而走不同分支），写完后直接回读一遍名单，以真实状态为准。
        val present = isInPowerWhitelist(controller, packageName)
        if (present != null && present != noRestrict) {
            Logger.warn(
                "Doze 白名单未达预期[$packageName]: 期望 noRestrict=$noRestrict，实际在名单=$present"
            )
        }
        return present?.let { it == noRestrict } ?: written
    }

    /** 加入 Doze 白名单，逐版本尝试系统实际暴露的三个入口。 */
    private fun addToPowerWhitelist(controller: Any, packageName: String): Boolean {
        val attempts: List<() -> Any?> = listOf(
            { XReflect.callMethod(controller, "addPowerSaveWhitelistAppsInternal", arrayListOf(packageName)) },
            { XReflect.callMethod(controller, "addPowerSaveWhitelistAppInternal", packageName) },
            { XReflect.callMethod(controller, "addPowerSaveWhitelistApp", packageName) }
        )
        return attempts.any { call ->
            runCatching {
                when (val result = call()) {
                    is Int -> result > 0
                    is Boolean -> result
                    else -> true
                }
            }.getOrDefault(false)
        }
    }

    /** 从 Doze 白名单移除；Android 13 上 `removePowerSaveWhitelistAppInternal` 只吃包名。 */
    private fun removeFromPowerWhitelist(controller: Any, packageName: String): Boolean {
        val attempts: List<() -> Any?> = listOf(
            { XReflect.callMethod(controller, "removePowerSaveWhitelistAppInternal", packageName) },
            { XReflect.callMethod(controller, "removePowerSaveWhitelistAppInternal", packageName, 0) },
            { XReflect.callMethod(controller, "removePowerSaveWhitelistApp", packageName) }
        )
        return attempts.any { call ->
            runCatching {
                when (val result = call()) {
                    is Boolean -> result
                    is Int -> result > 0
                    else -> true
                }
            }.getOrDefault(false)
        }
    }

    /** 回读 Doze 白名单，返回 null 表示当前系统没有可用的回读入口。 */
    private fun isInPowerWhitelist(controller: Any, packageName: String): Boolean? {
        val list = runCatching {
            XReflect.callMethod(controller, "getFullPowerWhitelistInternal") as? Array<*>
        }.getOrNull() ?: return null
        return list.any { it?.toString()?.trim() == packageName }
    }

    private fun applyAppOps(packageName: String, noRestrict: Boolean): Boolean {
        val context = SystemState.systemContext ?: return false
        val manager = context.getSystemService(AppOpsManager::class.java) ?: return false
        val primaryUid = SystemState.getPackageUid(packageName)
        val dualUid = SystemState.getDualPackageUid(packageName)
        val targetUids = listOf(primaryUid, dualUid).filter { it > 0 }.distinct()
        if (targetUids.isEmpty()) return false
        val mode = if (noRestrict) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_DEFAULT
        var anySuccess = false
        for (uid in targetUids) {
            if (applyAppOpsForUid(manager, uid, packageName, mode)) {
                anySuccess = true
            }
        }
        return anySuccess
    }

    private fun applyAppOpsForUid(
        manager: AppOpsManager,
        uid: Int,
        packageName: String,
        mode: Int
    ): Boolean {
        // 入口在版本间挪过位置：Android 14 的 framework.jar 里已经没有 setModeInternal，
        // 只剩 public 的 setMode(op, uid, pkg, mode) 与带 attributionTag 的重载，
        // 所以逐条尝试，命中即返回。
        val variants = listOf(
            arrayOf<Any?>(OP_RUN_ANY_IN_BACKGROUND, uid, packageName, mode),
            arrayOf<Any?>(OP_RUN_ANY_IN_BACKGROUND, uid, packageName, null, mode),
            arrayOf<Any?>(OP_RUN_ANY_IN_BACKGROUND, uid, packageName, mode, null)
        )
        for (name in listOf("setModeInternal", "setMode")) {
            for (args in variants) {
                val ok = runCatching {
                    XReflect.callMethod(manager, name, *args)
                    true
                }.getOrDefault(false)
                if (ok) {
                    Logger.debug("AppOps $name 命中[$packageName($uid)] args=${args.size}")
                    return true
                }
            }
        }
        return false
    }

}
