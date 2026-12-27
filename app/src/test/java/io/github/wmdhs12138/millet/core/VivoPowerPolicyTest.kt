package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VivoPowerPolicyTest {

    @Test
    fun mapsModesToAbeRawValues() {
        assertEquals(0, VivoPowerPolicy.rawButtonStatus(VivoPowerPolicy.SMART_CONTROL))
        assertEquals(1, VivoPowerPolicy.rawButtonStatus(VivoPowerPolicy.RESTRICT_BACKGROUND))
        assertEquals(2, VivoPowerPolicy.rawButtonStatus(VivoPowerPolicy.ALLOW_BACKGROUND))
        assertEquals(1, VivoPowerPolicy.rawUserKill(VivoPowerPolicy.SMART_CONTROL))
        assertEquals(1, VivoPowerPolicy.rawUserKill(VivoPowerPolicy.RESTRICT_BACKGROUND))
        assertEquals(0, VivoPowerPolicy.rawUserKill(VivoPowerPolicy.ALLOW_BACKGROUND))
        assertNull(VivoPowerPolicy.rawButtonStatus(VivoPowerPolicy.UNKNOWN))
        assertNull(VivoPowerPolicy.rawUserKill(99))
    }

    @Test
    fun journalRecordsAndRestoresOnlyKnownModes() {
        val original = VivoPowerPolicy.RESTRICT_BACKGROUND
        val afterUnrestrict = VivoPowerPolicyJournal.recordChange(
            emptyMap(),
            "com.example.app",
            original,
            VivoPowerPolicy.ALLOW_BACKGROUND,
        )
        assertEquals(mapOf("com.example.app" to original), afterUnrestrict)

        val afterReturn = VivoPowerPolicyJournal.recordChange(
            afterUnrestrict,
            "com.example.app",
            original,
            original,
        )
        assertTrue(afterReturn.isEmpty())

        val unknown = VivoPowerPolicyJournal.recordChange(
            emptyMap(),
            "com.example.app",
            VivoPowerPolicy.UNKNOWN,
            VivoPowerPolicy.ALLOW_BACKGROUND,
        )
        assertTrue(unknown.isEmpty())

        val encoded = VivoPowerPolicyJournal.encode(afterUnrestrict)
        assertEquals(afterUnrestrict, VivoPowerPolicyJournal.decode(encoded))
        assertFalse(VivoPowerPolicyJournal.decode("bad=99").isNotEmpty())
    }

    @Test
    fun readerResolvesAbeModeIncludingMaliceRowSemantics() {
        assertEquals(
            VivoPowerPolicy.ALLOW_BACKGROUND,
            io.github.wmdhs12138.millet.system.VivoPowerPolicyReader.resolveMode(1, 2, 0),
        )
        assertEquals(
            VivoPowerPolicy.SMART_CONTROL,
            io.github.wmdhs12138.millet.system.VivoPowerPolicyReader.resolveMode(1, 0, 1),
        )
        assertEquals(
            VivoPowerPolicy.RESTRICT_BACKGROUND,
            io.github.wmdhs12138.millet.system.VivoPowerPolicyReader.resolveMode(1, 1, 1),
        )
        assertEquals(
            VivoPowerPolicy.SMART_CONTROL,
            io.github.wmdhs12138.millet.system.VivoPowerPolicyReader.resolveMode(0, 0, 1),
        )
    }
}
