package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VivoFreezerCorePolicyTest {

    @Test
    fun coreRequiresFinalSinkAndOneEntryPerDirection() {
        assertTrue(VivoFreezerCorePolicy.isCoreReady(setOf("V9", "V2", "V5")))
        assertTrue(VivoFreezerCorePolicy.isCoreReady(setOf("V9", "V4", "V11")))
        assertTrue(VivoFreezerCorePolicy.isCoreReady(setOf("V9", "V10", "V8")))

        assertFalse(VivoFreezerCorePolicy.isCoreReady(setOf("V9", "V2")))
        assertFalse(VivoFreezerCorePolicy.isCoreReady(setOf("V2", "V5")))
        assertFalse(VivoFreezerCorePolicy.isCoreReady(emptySet()))
    }

    @Test
    fun auxiliaryAndVersionSpecificHooksDoNotBlockCore() {
        // V12、V13、V16 等增强/云名单点位不参与核心判定。
        assertFalse(
            VivoFreezerCorePolicy.isCoreReady(setOf("V12", "V13", "V16", "V17", "V18", "V19"))
        )
        assertTrue(
            VivoFreezerCorePolicy.isCoreReady(
                setOf("V2", "V5", "V9").also { installed ->
                    assertFalse("V12" in installed)
                    assertFalse("V6" in installed)
                    assertFalse("V10" in installed)
                }
            )
        )
    }

    @Test
    fun missingRequirementsIdentifyMissingGroups() {
        assertEquals(emptyList<String>(), VivoFreezerCorePolicy.missingCoreRequirements(setOf("V9", "V3", "V6")))
        assertEquals(
            listOf("V9", "V2/V3/V4/V10", "V5/V6/V7/V8/V11"),
            VivoFreezerCorePolicy.missingCoreRequirements(emptySet())
        )
        assertEquals(
            listOf("V2/V3/V4/V10"),
            VivoFreezerCorePolicy.missingCoreRequirements(setOf("V9", "V7"))
        )
    }

    @Test
    fun missingCoreHookIdsFiltersAuxiliaryIdsDeduplicatesAndSorts() {
        assertEquals(
            listOf("V5", "V9", "V11"),
            VivoFreezerCorePolicy.missingCoreHookIds(
                listOf("V12", "V9", "V17", "V5", "V11", "V5", "V13")
            )
        )
        assertEquals(emptyList<String>(), VivoFreezerCorePolicy.missingCoreHookIds(listOf("V12", "V13")))
    }
}
