package io.github.wmdhs12138.millet.core

import android.content.Context
import android.os.PowerManager

/**
 * AOSP 电池优化 / Doze 白名单查询。
 *
 * 注意：这不是 vivo 系统设置里的「智能控制 / 无限制 / 限制」省电策略，两者由不同组件维护。
 * 此函数只用于显示/写入 AOSP 电池优化白名单，不能把结果当作「系统会跳过墓碑冻结」。
 */
object BatteryPolicyHelper {
    fun isPackageNoRestrict(context: Context, packageName: String): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(packageName) == true
    }.getOrDefault(false)
}
