package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertEquals
import org.junit.Test

class VivoKeepAlivePolicyTest {

    @Test
    fun onlyPrimaryMessagePackagesAreProjected() {
        val prefs = PrefsSnapshot(
            messageAppSet = setOf(
                "com.example.chat",
                "com.example.dual#999",
                "not a package",
            ),
            ignoreNetworkWakeSet = setOf("com.example.chat"),
        )

        assertEquals(emptySet<String>(), VivoKeepAlivePolicy.resolveAlarmPackages(prefs))

        val second = PrefsSnapshot(
            messageAppSet = setOf("com.example.chat", "com.example.dual#999"),
        )
        assertEquals(
            setOf("com.example.chat"),
            VivoKeepAlivePolicy.resolveAlarmPackages(second),
        )
    }

    @Test
    fun projectionPreservesNativeEntriesAndRollsBackOnlyOwnedOnes() {
        val first = VivoKeepAlivePolicy.project(
            current = setOf("com.vivo.native"),
            previouslyAdded = emptySet(),
            desired = setOf("com.example.chat"),
        )
        assertEquals(setOf("com.vivo.native", "com.example.chat"), first.target)
        assertEquals(setOf("com.example.chat"), first.projectedAdded)

        val second = VivoKeepAlivePolicy.project(
            current = first.target,
            previouslyAdded = first.projectedAdded,
            desired = emptySet(),
        )
        assertEquals(setOf("com.vivo.native"), second.target)
        assertEquals(emptySet<String>(), second.projectedAdded)
    }

    @Test
    fun alreadyNativeMessageAppIsNotRecordedAsProjected() {
        val result = VivoKeepAlivePolicy.project(
            current = setOf("com.vivo.native", "com.example.chat"),
            previouslyAdded = emptySet(),
            desired = setOf("com.example.chat"),
        )
        assertEquals(setOf("com.vivo.native", "com.example.chat"), result.target)
        assertEquals(emptySet<String>(), result.projectedAdded)
    }
}
