package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessNeverFreezePolicyTest {

    @Test
    fun `entry round trips for primary and dual app targets`() {
        assertEquals(
            "com.tencent.mm|com.tencent.mm:push",
            ProcessNeverFreezePolicy.encodeEntry("com.tencent.mm", 10123, "com.tencent.mm:push"),
        )
        assertEquals(
            "com.tencent.mm#999|com.tencent.mm:push",
            ProcessNeverFreezePolicy.encodeEntry("com.tencent.mm", 99910123, "com.tencent.mm:push"),
        )

        val decoded = ProcessNeverFreezePolicy.decodeEntry("com.tencent.mm#999|com.tencent.mm:push")
        assertEquals("com.tencent.mm", decoded?.packageName)
        assertEquals(999, decoded?.userId)
        assertEquals("com.tencent.mm:push", decoded?.processName)
        assertEquals("com.tencent.mm#999|com.tencent.mm:push", decoded?.encoded)
    }

    @Test
    fun `invalid entries are rejected and sanitizer trims valid values`() {
        assertNull(ProcessNeverFreezePolicy.encodeEntry("bad package", 10123, "com.example:push"))
        assertNull(ProcessNeverFreezePolicy.encodeEntry("com.example", 10123, ""))
        assertNull(ProcessNeverFreezePolicy.encodeEntry("com.example", 10123, "com.example|push"))
        assertNull(ProcessNeverFreezePolicy.encodeEntry("com.example", 1234, "com.example"))
        assertFalse(ProcessNeverFreezePolicy.isValidEntry("com.example"))
        assertFalse(ProcessNeverFreezePolicy.isValidEntry("com.example|"))
        assertFalse(ProcessNeverFreezePolicy.isValidEntry("|com.example"))

        val sanitized = ProcessNeverFreezePolicy.sanitizeEntries(
            listOf(
                " com.example|com.example:push ",
                "bad entry",
                "com.example|com.example:push",
                "com.example|com.example:worker",
            )
        )
        assertEquals(
            linkedSetOf(
                "com.example|com.example:push",
                "com.example|com.example:worker",
            ),
            sanitized,
        )
    }

    @Test
    fun `matching requires exact process name and same uid target`() {
        val entries = setOf(
            "com.example|com.example:push",
            "com.other#999|com.other:push",
        )

        assertTrue(
            ProcessNeverFreezePolicy.matches(
                entries = entries,
                uid = 10080,
                packageNames = listOf("com.example", "com.shared"),
                processName = "com.example:push",
            )
        )
        assertFalse(
            ProcessNeverFreezePolicy.matches(
                entries = entries,
                uid = 10080,
                packageNames = listOf("com.example"),
                processName = "com.example:push2",
            )
        )
        assertFalse(
            ProcessNeverFreezePolicy.matches(
                entries = entries,
                uid = 99910080,
                packageNames = listOf("com.example"),
                processName = "com.example:push",
            )
        )
        assertTrue(
            ProcessNeverFreezePolicy.matches(
                entries = entries,
                uid = 99910081,
                packageNames = listOf("com.other"),
                processName = "com.other:push",
            )
        )
    }

    @Test
    fun `process names are isolated by app target`() {
        val entries = setOf(
            "com.example|com.example:push",
            "com.example#999|com.example:push",
            "com.example#999|com.example:worker",
        )

        assertEquals(
            setOf("com.example:push"),
            ProcessNeverFreezePolicy.processNamesForApp(entries, "com.example", 10080),
        )
        assertEquals(
            setOf("com.example:push", "com.example:worker"),
            ProcessNeverFreezePolicy.processNamesForApp(entries, "com.example", 99910080),
        )
    }

    @Test
    fun `process entries only apply when app decoupling is enabled`() {
        val entries = setOf("com.example|com.example:push")

        assertFalse(
            ProcessNeverFreezePolicy.matchesDecoupledApp(
                entries = entries,
                decoupledApps = emptySet(),
                uid = 10080,
                packageNames = listOf("com.example"),
                processName = "com.example:push",
            )
        )
        assertTrue(
            ProcessNeverFreezePolicy.matchesDecoupledApp(
                entries = entries,
                decoupledApps = setOf("com.example"),
                uid = 10080,
                packageNames = listOf("com.example"),
                processName = "com.example:push",
            )
        )
        assertFalse(
            ProcessNeverFreezePolicy.matchesDecoupledApp(
                entries = entries,
                decoupledApps = setOf("com.example"),
                uid = 10080,
                packageNames = listOf("com.example"),
                processName = "com.example:worker",
            )
        )
    }

    @Test
    fun `process name validation is shared with the manual input UI`() {
        assertTrue(ProcessNeverFreezePolicy.isValidProcessName("com.example:push"))
        assertFalse(ProcessNeverFreezePolicy.isValidProcessName("  "))
        assertFalse(ProcessNeverFreezePolicy.isValidProcessName("com.example|push"))
        assertFalse(ProcessNeverFreezePolicy.isValidProcessName("line\nbreak"))
    }
}
