package io.github.wmdhs12138.millet.core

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

    /** vivo ABE `maliceApp.buttonStatus` 的原始值；未知模式返回 null。 */
    internal fun rawButtonStatus(mode: Int): Int? = when (mode) {
        SMART_CONTROL -> 0
        RESTRICT_BACKGROUND -> 1
        ALLOW_BACKGROUND -> 2
        else -> null
    }

    /** vivo ABE `maliceApp.userKill` 的原始值；只有「允许后台耗电」为 0。 */
    internal fun rawUserKill(mode: Int): Int? = when (mode) {
        SMART_CONTROL, RESTRICT_BACKGROUND -> 1
        ALLOW_BACKGROUND -> 0
        else -> null
    }
}
