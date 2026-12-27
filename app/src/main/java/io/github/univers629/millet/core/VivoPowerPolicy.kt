package io.github.univers629.millet.core

/**
 * vivo「后台耗电管理」的单应用模式。
 *
 * 数值来自 vivo ABE `appList` provider 的 `buttonStatus` / `isUserKill` 组合，与
 * `com.iqoo.powersaving` 设置页的选项一一对应；0 表示暂时无法读取。
 */
object VivoPowerPolicy {
    const val UNKNOWN = 0
    const val SMART_CONTROL = 1
    const val ALLOW_BACKGROUND = 2
    const val RESTRICT_BACKGROUND = 3

    fun isKnown(mode: Int): Boolean =
        mode == SMART_CONTROL || mode == ALLOW_BACKGROUND || mode == RESTRICT_BACKGROUND
}
