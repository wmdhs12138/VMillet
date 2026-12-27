package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VivoCloudListsTest {

    @Test
    fun `codec roundtrips all cloud list fields`() {
        val source = VivoCloudLists(
            freezeWhite = setOf("com.example.a", "com.example.b"),
            freezeUnfreeze = setOf("com.example.u"),
            freezeForce = setOf("com.example.f"),
            dozeWhite = setOf("com.example.d"),
            dozeExempt = setOf("com.example.e"),
            runtimeNonFreezable = mapOf(
                "abe_allowed" to setOf("com.example.ab"),
                "config_file" to setOf("com.example.cfg"),
            ),
            runtimeDozeExempt = setOf("com.example.rd"),
            backgroundWhite = setOf("com.example.bgw"),
            backgroundBlack = setOf("com.example.bgb"),
            configSource = "builtin:/system/etc/uepp/plugins/X/default.xml",
            updatedAtMs = 123456789L,
        )

        val decoded = VivoCloudListCodec.decode(VivoCloudListCodec.encode(source))

        assertNotNull(decoded)
        assertEquals(source.freezeWhite, decoded!!.freezeWhite)
        assertEquals(source.freezeUnfreeze, decoded.freezeUnfreeze)
        assertEquals(source.freezeForce, decoded.freezeForce)
        assertEquals(source.dozeWhite, decoded.dozeWhite)
        assertEquals(source.dozeExempt, decoded.dozeExempt)
        assertEquals(source.runtimeNonFreezable, decoded.runtimeNonFreezable)
        assertEquals(source.runtimeDozeExempt, decoded.runtimeDozeExempt)
        assertEquals(source.backgroundWhite, decoded.backgroundWhite)
        assertEquals(source.backgroundBlack, decoded.backgroundBlack)
        assertEquals(source.configSource, decoded.configSource)
        assertEquals(source.updatedAtMs, decoded.updatedAtMs)
        assertEquals(
            setOf("com.example.a", "com.example.b", "com.example.ab", "com.example.cfg"),
            decoded.freezeTabPackages,
        )
        assertEquals(
            setOf("com.example.d", "com.example.e", "com.example.rd"),
            decoded.dozeTabPackages,
        )
        assertEquals(setOf("com.example.f", "com.example.u"), decoded.forceTabPackages)
    }

    @Test
    fun `codec rejects empty or malformed input`() {
        assertNull(VivoCloudListCodec.decode(null))
        assertNull(VivoCloudListCodec.decode(""))
        assertNull(VivoCloudListCodec.decode("v0\nF|com.example.a"))
        assertNull(VivoCloudListCodec.decode("v1\ngarbage"))
    }

    @Test
    fun `uepp parser extracts sets and filters non-package tokens`() {
        val xml = """
            <group __id__="com.ueppp.misc.appstate.FreezeApp">
              <group __id__="freeze">
                <set __name__='white_list'>
                  com.example.a;
                  com.example.b
                </set>
                <set __name__='force_freeze_list'>
                    com.example.forced;
                </set>
              </group>
            </group>
        """.trimIndent()
        val sets = UeppConfigParser.parseSets(xml)
        assertEquals(setOf("com.example.a", "com.example.b"), sets["white_list"])
        assertEquals(setOf("com.example.forced"), sets["force_freeze_list"])

        val withWildcard = UeppConfigParser.parseSets(
            "<set __name__='unfrozen_broadcast'>*; com.example.a</set>"
        )
        assertEquals(setOf("*", "com.example.a"), withWildcard["unfrozen_broadcast"])
    }

    @Test
    fun `policy blocks only configured cloud sources`() {
        val defaults = PrefsSnapshot()
        assertTrue(PrefsDefaults.BLOCK_CLOUD_DOZE_WHITELIST)
        assertTrue(PrefsDefaults.BLOCK_CLOUD_FROZEN_WHITELIST)
        assertTrue(VivoCloudPolicy.shouldBlockNonFreezable("abe_allowed", defaults))
        assertTrue(VivoCloudPolicy.shouldBlockNonFreezable("config_file", defaults))
        assertFalse(VivoCloudPolicy.shouldBlockNonFreezable("built_in", defaults))
        assertFalse(VivoCloudPolicy.shouldBlockNonFreezable("high_power", defaults))
        assertTrue(VivoCloudPolicy.shouldBlockDozeList("pem_doze_exempt_list", defaults))
        assertFalse(VivoCloudPolicy.shouldBlockDozeList("other_list", defaults))

        val allowed = defaults.copy(blockCloudFrozenWhitelist = false, blockCloudDozeWhitelist = false)
        assertFalse(VivoCloudPolicy.shouldBlockNonFreezable("abe_allowed", allowed))
        assertFalse(VivoCloudPolicy.shouldBlockDozeList("pem_doze_exempt_list", allowed))
    }

    @Test
    fun `new cloud switches are part of hook preference keys`() {
        assertTrue(PrefsKeys.BLOCK_CLOUD_DOZE_WHITELIST in PrefsKeys.ALL_KEYS)
        assertTrue(PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST in PrefsKeys.ALL_KEYS)
        assertFalse(PrefsSchema.sanitizeSnapshot(PrefsSnapshot()).modified)
    }
}
