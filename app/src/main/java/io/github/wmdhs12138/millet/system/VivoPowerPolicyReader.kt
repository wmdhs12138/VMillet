package io.github.wmdhs12138.millet.system

import android.database.Cursor
import android.net.Uri
import android.os.Binder
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.VivoPowerPolicy

/**
 * 读取 vivo「后台耗电管理」里单个应用的模式。
 *
 * vivo 设置页（com.iqoo.powersaving）从 ABE 的
 * `content://com.vivo.abe.highpower.provider/appList` 取数据；该 provider 的游标列名全是 null，
 * 只能按位置读列。这里复刻设置页的判定：
 *
 * - 列 1：包名
 * - 列 4：isUserChoice
 * - 列 5：buttonStatus
 * - 列 6：参与 isUserKill 判定的标记
 *
 * isUserKill = (isUserChoice != 1 || 标记 == 1)
 * - !isUserKill → 允许后台耗电
 * - buttonStatus 0 → 智能控制
 * - buttonStatus 1 → 限制后台耗电
 * - buttonStatus 2 → 允许后台耗电
 *
 * provider 要求 com.vivo.abe.permission.hp.read，模块在 system_server 内调用时用系统身份。
 */
object VivoPowerPolicyReader {
    private const val APP_LIST_URI = "content://com.vivo.abe.highpower.provider/appList"
    private const val MALICE_LIST_URI = "content://com.vivo.abe.highpower.provider/malicelist"
    private const val COL_PACKAGE = 1
    private const val COL_USER_CHOICE = 4
    private const val COL_BUTTON_STATUS = 5
    private const val COL_USER_KILL_FLAG = 6
    private const val MIN_COLUMNS = 7

    // malicelist 的物理列顺序（appList 只覆盖部分应用时作为兜底）。
    private const val MALICE_COL_PACKAGE = 1
    private const val MALICE_COL_USER_KILL = 9
    private const val MALICE_COL_USER_CHOICE = 12
    private const val MALICE_COL_BUTTON_STATUS = 23
    private const val MALICE_MIN_COLUMNS = 24

    fun query(packageName: String): Int {
        if (packageName.isBlank()) return VivoPowerPolicy.UNKNOWN
        val context = SystemState.systemContext ?: return VivoPowerPolicy.UNKNOWN
        val token = Binder.clearCallingIdentity()
        return try {
            val appList = runCatching {
                context.contentResolver
                    .query(Uri.parse(APP_LIST_URI), null, null, null, null)
                    ?.use { cursor -> resolveFromCursor(cursor, packageName) }
                    ?: VivoPowerPolicy.UNKNOWN
            }.getOrDefault(VivoPowerPolicy.UNKNOWN)
            if (appList != VivoPowerPolicy.UNKNOWN) return appList
            runCatching {
                context.contentResolver
                    .query(Uri.parse(MALICE_LIST_URI), null, null, null, null)
                    ?.use { cursor -> resolveFromMaliceCursor(cursor, packageName) }
                    ?: VivoPowerPolicy.UNKNOWN
            }.getOrDefault(VivoPowerPolicy.UNKNOWN)
        } catch (t: Throwable) {
            Logger.warn(
                "vivo 后台耗电策略读取失败[$packageName]: ${t.javaClass.simpleName}: ${t.message}"
            )
            VivoPowerPolicy.UNKNOWN
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    internal fun resolveFromCursor(cursor: Cursor, packageName: String): Int {
        if (cursor.columnCount < MIN_COLUMNS) return VivoPowerPolicy.UNKNOWN
        while (cursor.moveToNext()) {
            if (cursor.getString(COL_PACKAGE) != packageName) continue
            val userChoice = cursor.getInt(COL_USER_CHOICE)
            val buttonStatus = cursor.getInt(COL_BUTTON_STATUS)
            val killFlag = cursor.getInt(COL_USER_KILL_FLAG)
            return resolveMode(userChoice, buttonStatus, killFlag)
        }
        return VivoPowerPolicy.UNKNOWN
    }

    internal fun resolveFromMaliceCursor(cursor: Cursor, packageName: String): Int {
        if (cursor.columnCount < MALICE_MIN_COLUMNS) return VivoPowerPolicy.UNKNOWN
        val packageIndex = cursor.getColumnIndex("package")
            .takeIf { it >= 0 } ?: MALICE_COL_PACKAGE
        val userChoiceIndex = cursor.getColumnIndex("isUserChoice")
            .takeIf { it >= 0 } ?: MALICE_COL_USER_CHOICE
        val buttonStatusIndex = cursor.getColumnIndex("buttonStatus")
            .takeIf { it >= 0 } ?: MALICE_COL_BUTTON_STATUS
        val userKillIndex = cursor.getColumnIndex("userKill")
            .takeIf { it >= 0 } ?: MALICE_COL_USER_KILL
        while (cursor.moveToNext()) {
            if (cursor.getString(packageIndex) != packageName) continue
            return resolveMode(
                cursor.getInt(userChoiceIndex),
                cursor.getInt(buttonStatusIndex),
                cursor.getInt(userKillIndex),
            )
        }
        return VivoPowerPolicy.UNKNOWN
    }

    internal fun resolveMode(userChoice: Int, buttonStatus: Int, userKillFlag: Int): Int {
        val userKill = userChoice != 1 || userKillFlag == 1
        return when {
            !userKill -> VivoPowerPolicy.ALLOW_BACKGROUND
            buttonStatus == 0 -> VivoPowerPolicy.SMART_CONTROL
            buttonStatus == 1 -> VivoPowerPolicy.RESTRICT_BACKGROUND
            buttonStatus == 2 -> VivoPowerPolicy.ALLOW_BACKGROUND
            else -> VivoPowerPolicy.UNKNOWN
        }
    }
}
