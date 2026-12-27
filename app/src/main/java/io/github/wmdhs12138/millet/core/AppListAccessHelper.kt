package io.github.wmdhs12138.millet.core

import android.content.Context
import android.content.pm.PackageManager

/**
 * 读取已安装应用列表的运行时权限检测与申请。
 * 部分 Android 定制系统使用 `com.android.permission.GET_INSTALLED_APPS` 限制应用列表可见性。
 */
object AppListAccessHelper {

    /** 应用列表访问权限名。 */
    const val PERMISSION = "com.android.permission.GET_INSTALLED_APPS"

    /** 未被拦截时可见应用条目通常远超该值（权限不可用时的兜底判据）。 */
    private const val VISIBLE_APPS_THRESHOLD = 50

    /** 系统是否声明了该权限（支持动态申请） */
    fun isSupported(context: Context): Boolean = runCatching {
        context.packageManager.getPermissionInfo(PERMISSION, 0)
        true
    }.getOrDefault(false)

    /** 权限是否已授予。 */
    fun isGranted(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** 判定能否看到本应用之外的已安装应用：优先看权限状态，不可用环境退回枚举数量判据。 */
    fun canReadInstalledApps(context: Context): Boolean {
        if (isGranted(context)) return true
        if (isSupported(context)) return false
        return runCatching {
            context.packageManager.getInstalledApplications(0).size >= VISIBLE_APPS_THRESHOLD
        }.getOrDefault(false)
    }
}
