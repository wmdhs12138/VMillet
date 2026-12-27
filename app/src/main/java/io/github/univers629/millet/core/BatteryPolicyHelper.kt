package io.github.univers629.millet.core

import android.content.Context
import android.os.PowerManager

/**
 * 省电策略「无限制」查询（vivo 版：改用 AOSP 电池优化白名单语义）。
 */
const val SETTING_MILLET_NO_RESTRICT_APP = "MILLET_NO_RESTRICT_APP"

object BatteryPolicyHelper {
    fun isPackageNoRestrict(context: Context, packageName: String): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(packageName) == true
    }.getOrDefault(false)
}
