package io.github.wmdhs12138.millet.core

import io.github.wmdhs12138.millet.ipc.HookCoverage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HookCoverageMergeTest {

    @Test
    fun sumsSystemAndPemCoverageAndRoundTrips() {
        val system = HookInstallRegistry.decodeWireFormat(
            "i=5;t=6;u=S1;g=S2;f="
        )
        val pem = HookInstallRegistry.decodeWireFormat(
            "i=5;t=5;u=;g=;f=VP9"
        )
        val coverage = HookCoverage(
            system = system,
            pem = pem,
            capabilities = mapOf(HookCoverage.CAP_FREEZER_CORE to true),
        )
        assertEquals(10, coverage.installedCount)
        assertEquals(11, coverage.totalCount)
        assertTrue(coverage.hasData)
        assertEquals(listOf("S1"), coverage.unsupportedIds)
        assertEquals(listOf("VP9"), coverage.failedIds)
        assertEquals("10/11", coverage.ratioOrNull())

        val decoded = HookCoverage.decode(coverage.encode())
        assertEquals(10, decoded.installedCount)
        assertEquals(11, decoded.totalCount)
        assertEquals(true, decoded.capability(HookCoverage.CAP_FREEZER_CORE))
    }

    @Test
    fun pemOnlyCoverageIsReportedWhenSystemWireIsEmpty() {
        val coverage = HookCoverage(
            pem = HookInstallRegistry.decodeWireFormat("i=5;t=5;u=;g=;f="),
        )
        assertEquals(5, coverage.installedCount)
        assertEquals(5, coverage.totalCount)
        assertTrue(coverage.hasData)
    }
}
