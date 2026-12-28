package io.github.wmdhs12138.millet.core

/**
 * 系统/预装应用判定。
 *
 * vivo 的预装组件并不一定有 `FLAG_SYSTEM`：部分包放在 `/data/preload`，更新后还会落到
 * `/data/app`，因此单看 `FLAG_SYSTEM` 会把它们误判成普通应用，进而把桌面组件、系统服务
 * 纳入强制冻结。这里统一识别这些包，并禁止模块对它们下发强制冻结类策略。
 */
object SystemPackageRules {

    private const val FLAG_SYSTEM = 1
    private const val FLAG_UPDATED_SYSTEM_APP = 128

    private val VENDOR_SYSTEM_PREFIXES = listOf(
        "com.vivo.",
        "com.bbk.",
        "com.iqoo.",
    )

    private val PREINSTALLED_PATH_PREFIXES = listOf(
        "/system/",
        "/system_ext/",
        "/product/",
        "/vendor/",
        "/apex/",
        "/data/preload/",
    )

    fun isVendorSystemPackage(packageName: String?): Boolean {
        val pkg = packageName ?: return false
        return pkg == "android" || VENDOR_SYSTEM_PREFIXES.any { pkg.startsWith(it) }
    }

    fun isSystemLike(packageName: String?, flags: Int, sourceDir: String?): Boolean {
        if ((flags and (FLAG_SYSTEM or FLAG_UPDATED_SYSTEM_APP)) != 0) return true
        if (isVendorSystemPackage(packageName)) return true
        val path = sourceDir.orEmpty()
        return PREINSTALLED_PATH_PREFIXES.any { path.startsWith(it) }
    }

    /** 强制冻结及其依附策略（禁止解冻 / 阻止同步 / 忽略网络唤醒）不允许落在这些包上。 */
    fun isForceFreezeRestrictedPackage(packageName: String?): Boolean {
        val pkg = packageName ?: return false
        return pkg == PrefsKeys.MODULE_PACKAGE || isVendorSystemPackage(pkg)
    }

    fun isForceFreezeRestrictedTarget(rawTarget: String): Boolean =
        isForceFreezeRestrictedPackage(AppUidUtils.decodeQueryTarget(rawTarget).first)

    val forceFreezeRelatedKeys: Set<String> = buildSet {
        add(PrefsKeys.FORCE_FREEZE_SET)
        for (flag in PolicyFlag.entries) {
            if (flag == PolicyFlag.FORCE_FREEZE || flag.dependsOnForceFreeze) add(flag.key)
        }
    }
}
