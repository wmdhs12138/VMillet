package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Test

class KillProtectionPolicyTest {

    @Test
    fun `white list is hard protected even when not frozen`() {
        assertEquals(
            KillProtectionTier.HARD,
            KillProtectionPolicy.resolve(
                uid = 10370,
                inWhiteList = true,
                inForceFreezeList = false,
                frozen = false,
            ),
        )
    }

    @Test
    fun `force freeze list is soft protected only while frozen`() {
        assertEquals(
            KillProtectionTier.SOFT,
            KillProtectionPolicy.resolve(
                uid = 10370,
                inWhiteList = false,
                inForceFreezeList = true,
                frozen = true,
            ),
        )
        assertEquals(
            KillProtectionTier.NONE,
            KillProtectionPolicy.resolve(
                uid = 10370,
                inWhiteList = false,
                inForceFreezeList = true,
                frozen = false,
            ),
        )
    }

    @Test
    fun `white list wins over force freeze list and system uids are unprotected`() {
        assertEquals(
            KillProtectionTier.HARD,
            KillProtectionPolicy.resolve(
                uid = 10370,
                inWhiteList = true,
                inForceFreezeList = true,
                frozen = true,
            ),
        )
        assertEquals(
            KillProtectionTier.NONE,
            KillProtectionPolicy.resolve(
                uid = 1000,
                inWhiteList = true,
                inForceFreezeList = true,
                frozen = true,
            ),
        )
    }
}
