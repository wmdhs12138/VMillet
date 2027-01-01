package io.github.wmdhs12138.millet.core

/** 查杀保护等级：白名单硬保护，强冻名单中的冻结应用为软保护。 */
enum class KillProtectionTier {
    NONE,
    SOFT,
    HARD,
}

object KillProtectionPolicy {

    /**
     * 只有 whiteAppSet 是硬保护；forceFreezeSet 中的已冻结应用是软保护，
     * 由系统压力/查杀风暴安全阀决定是否放行。
     */
    fun resolve(
        uid: Int,
        inWhiteList: Boolean,
        inForceFreezeList: Boolean,
        frozen: Boolean,
    ): KillProtectionTier {
        if (uid < 10000) return KillProtectionTier.NONE
        if (inWhiteList) return KillProtectionTier.HARD
        if (inForceFreezeList && frozen) return KillProtectionTier.SOFT
        return KillProtectionTier.NONE
    }
}
