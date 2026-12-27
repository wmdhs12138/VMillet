package io.github.wmdhs12138.millet.system

import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import io.github.wmdhs12138.millet.core.AppUidUtils
import io.github.wmdhs12138.millet.core.Logger
import io.github.wmdhs12138.millet.core.VivoPowerPolicy

/**
 * 写入 vivo「后台耗电管理」的单应用模式。
 *
 * `com.iqoo.powersaving` 实际通过 ABE provider 更新 `malicelist/<id>`：
 * `buttonStatus` 取 0/1/2（智能控制/限制后台耗电/允许后台耗电），
 * `isUserChoice=1`，`userKill` 在「允许后台耗电」时为 0、其余为 1。
 * 这里复刻同一写路径，让模块的省电策略与系统设置页保持同一真值。
 */
object VivoPowerPolicyWriter {

    private const val MALICE_LIST_URI = "content://com.vivo.abe.highpower.provider/malicelist"
    private const val COL_ROW_ID = 0
    private const val COL_PACKAGE = 1

    fun setMode(packageName: String, mode: Int): Boolean {
        if (!AppUidUtils.validPolicyTarget(packageName) || '#' in packageName) return false
        if (!VivoPowerPolicy.isKnown(mode)) return false
        val context = SystemState.systemContext ?: return false
        val token = Binder.clearCallingIdentity()
        return try {
            val resolver = context.contentResolver
            val baseUri = Uri.parse(MALICE_LIST_URI)
            val rowId = findRowId(resolver, packageName) ?: return false
            val buttonStatus = VivoPowerPolicy.rawButtonStatus(mode) ?: return false
            val userKill = VivoPowerPolicy.rawUserKill(mode) ?: return false
            val values = ContentValues().apply {
                put("buttonStatus", buttonStatus)
                put("isUserChoice", 1)
                put("userKill", userKill)
                put("updateTime", System.currentTimeMillis().toString())
            }
            val updated = resolver.update(
                Uri.withAppendedPath(baseUri, rowId),
                values,
                "id = ?",
                arrayOf(rowId),
            )
            if (updated > 0) {
                Logger.alwaysInfo("vivo 后台耗电模式已写入: $packageName mode=$mode row=$rowId")
                true
            } else {
                Logger.warn("vivo 后台耗电模式未更新: $packageName mode=$mode row=$rowId")
                false
            }
        } catch (t: Throwable) {
            Logger.warn(
                "vivo 后台耗电模式写入失败[$packageName mode=$mode]: " +
                    "${t.javaClass.simpleName}: ${t.message}"
            )
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun findRowId(resolver: ContentResolver, packageName: String): String? {
        resolver.query(Uri.parse(MALICE_LIST_URI), null, null, null, null)?.use { cursor ->
            val packageIndex = cursor.getColumnIndex("package").takeIf { it >= 0 } ?: COL_PACKAGE
            val idIndex = cursor.getColumnIndex("id").takeIf { it >= 0 } ?: COL_ROW_ID
            if (packageIndex >= cursor.columnCount || idIndex >= cursor.columnCount) return null
            while (cursor.moveToNext()) {
                if (cursor.getString(packageIndex) != packageName) continue
                return if (cursor.getType(idIndex) == Cursor.FIELD_TYPE_STRING) {
                    cursor.getString(idIndex)
                } else {
                    cursor.getLong(idIndex).toString()
                }
            }
        }
        return null
    }
}
