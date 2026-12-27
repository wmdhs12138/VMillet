package io.github.wmdhs12138.millet.core

import io.github.wmdhs12138.millet.ipc.HookCoverage
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import io.github.wmdhs12138.millet.ui.component.HookDiagnosticLevel
import io.github.wmdhs12138.millet.ui.component.generateHookDiagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XposedComplianceTest {

    @Test
    fun frameworkState_detectsScopesAndStaleTargets() {
        val state = XposedPrefsBridge.XposedFrameworkState(
            isServiceConnected = true,
            apiVersion = 102,
            frameworkName = "LSPosed",
            frameworkVersion = "1.10.2",
            supportsSystemHook = true,
            supportsRemotePrefs = true,
            scope = listOf("android", "com.vivo.pem"),
            runningTargets = listOf(
                XposedPrefsBridge.HookTargetSnapshot("android", 1000, 1234, XposedPrefsBridge.HookTargetState.STALE, 1099),
                XposedPrefsBridge.HookTargetSnapshot("com.android.phone", 1000, 5678, XposedPrefsBridge.HookTargetState.UP_TO_DATE, 1100),
            ),
        )
        assertTrue(state.hasSystemScope)
        assertTrue(state.missingScopes.isEmpty())
        assertEquals(1, state.staleTargets.size)
        assertTrue(LsposedHelper.hasExpectedScope(state))

        val stateMissingSystem = state.copy(scope = listOf("com.android.systemui"))
        assertFalse(stateMissingSystem.hasSystemScope)
        assertEquals(listOf("system", "com.vivo.pem"), stateMissingSystem.missingScopes)
        assertFalse(LsposedHelper.hasExpectedScope(stateMissingSystem))

        val completeState = state.copy(scope = listOf("system", "com.vivo.pem"))
        assertTrue(completeState.hasSystemScope)
        assertTrue(completeState.missingScopes.isEmpty())
        assertTrue(LsposedHelper.hasExpectedScope(completeState))

        val stateMissingPem = completeState.copy(scope = listOf("system"))
        assertTrue(stateMissingPem.hasSystemScope)
        assertEquals(listOf("com.vivo.pem"), stateMissingPem.missingScopes)
        assertFalse(LsposedHelper.hasExpectedScope(stateMissingPem))

        // 非核心进程的 FAILED 不应污染核心状态与诊断。
        val stateWithFailedOtherProcess = completeState.copy(
            runningTargets = listOf(
                XposedPrefsBridge.HookTargetSnapshot("system", 1000, 1679, XposedPrefsBridge.HookTargetState.UP_TO_DATE, 1470),
                XposedPrefsBridge.HookTargetSnapshot("com.android.phone", 1000, 6687, XposedPrefsBridge.HookTargetState.UP_TO_DATE, 1470),
                XposedPrefsBridge.HookTargetSnapshot("com.android.phone:ui", 1000, 5242, XposedPrefsBridge.HookTargetState.FAILED, 1469),
            ),
        )
        assertEquals(1, stateWithFailedOtherProcess.coreTargets.size)
        assertTrue(stateWithFailedOtherProcess.staleTargets.isEmpty())
        assertTrue(stateWithFailedOtherProcess.failedTargets.isEmpty())
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
        )
        val fwEntry = generateHookDiagnostics(runtime, frameworkState = stateWithFailedOtherProcess)
            .first { it.id == "libxposed_service" }
        assertEquals(HookDiagnosticLevel.PASSED, fwEntry.level)
        assertFalse(fwEntry.detailText.contains("com.android.phone:ui"))

        val listMethod = java.util.Collections::class.java.getMethod("emptyList")
        val setMethod = java.util.Collections::class.java.getMethod("emptySet")
        val listParam = UnifiedHookParamImpl(thisObject = null, args = emptyArray(), method = listMethod)
        val setParam = UnifiedHookParamImpl(thisObject = null, args = emptyArray(), method = setMethod)
        assertTrue(listParam.blockSafely())
        assertTrue(setParam.blockSafely())
        assertEquals(java.util.Collections.emptyList<Any>()::class.java, listParam.result!!::class.java)
        assertEquals(java.util.Collections.emptySet<Any>()::class.java, setParam.result!!::class.java)
    }

    @Test
    fun diagnostics_reportRemoteCapabilityMissingAndFreezerStackRequired() {
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
        )
        val noRemoteState = XposedPrefsBridge.XposedFrameworkState(
            isServiceConnected = true,
            apiVersion = 102,
            frameworkName = "TestFW",
            frameworkVersion = "1.0",
            supportsSystemHook = true,
            supportsRemotePrefs = false,
            scope = listOf("system"),
        )
        val entries = generateHookDiagnostics(runtime, frameworkState = noRemoteState)
        val fwEntry = entries.first { it.id == "libxposed_service" }
        assertEquals(HookDiagnosticLevel.FAILED, fwEntry.level)
        assertFalse(fwEntry.optional)
        val freezerEntry = entries.first { it.id == "vivo_freezer" }
        assertFalse(freezerEntry.optional)
    }

    @Test
    fun activeImeTracker_onHotReloadingIsIdempotentWithoutContext() {
        ActiveImeTracker.onHotReloading()
        ActiveImeTracker.onHotReloading()
        val stopped = ActiveImeTracker::class.java.getDeclaredField("hotReloading").apply {
            isAccessible = true
        }
        assertTrue(stopped.getBoolean(ActiveImeTracker))
        assertEquals(null, ActiveImeTracker.resolveDefaultImePackage(null))
    }

    @Test
    fun kernelEvidence_requiresKnownSourceAndMatchingMode() {
        assertTrue(VivoBinderClient.KernelFreezerReport(RootHelper.KernelFreezer.CGROUP_V2, "CGROUP_V2_FROZEN").confirmed)
        assertTrue(VivoBinderClient.KernelFreezerReport(RootHelper.KernelFreezer.CGROUP_V1, "WCHAN_V1").confirmed)
        assertFalse(VivoBinderClient.KernelFreezerReport(RootHelper.KernelFreezer.CGROUP_V2, "WCHAN_V1").confirmed)
        assertFalse(VivoBinderClient.KernelFreezerReport(RootHelper.KernelFreezer.CGROUP_V2).confirmed)
        assertFalse(VivoBinderClient.KernelFreezerReport(RootHelper.KernelFreezer.UNKNOWN, "CGROUP_V2_FROZEN").confirmed)
    }

    @Test
    fun diagnostics_doNotAcceptClassPresenceAsRegistration() {
        val wire = HookInstallRegistry.Wire(installed = 1, total = 1)
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            hookCoverage = HookCoverage(
                system = wire,
                capabilities = mapOf(
                    HookCoverage.CAP_FREEZER_MANAGER to true,
                    HookCoverage.CAP_FREEZE_RECORD to true,
                    HookCoverage.CAP_FREEZER_CORE to false,
                )
            ),
        )
        val entries = generateHookDiagnostics(runtime)
        assertEquals(HookDiagnosticLevel.WARNING, entries.first { it.id == "vivo_freezer" }.level)
        assertEquals(HookDiagnosticLevel.WARNING, entries.first { it.id == "kernel_freezer" }.level)
    }

    @Test
    fun diagnostics_requireSinglePositiveSystemLedger() {
        val wire = HookInstallRegistry.Wire(installed = 1, total = 1)
        val base = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            hookCoverage = HookCoverage(
                system = wire,
                capabilities = mapOf(HookCoverage.CAP_FREEZER_CORE to true),
            ),
        )
        assertEquals(
            HookDiagnosticLevel.PASSED,
            generateHookDiagnostics(base).first { it.id == "vivo_freezer" }.level,
        )
        for (invalid in listOf(
            HookInstallRegistry.Wire(),
            HookInstallRegistry.Wire(installed = 0, total = 0),
            HookInstallRegistry.Wire(installed = 1, total = 3),
            HookInstallRegistry.Wire(installed = 1, total = 3, unsupported = listOf("same"), gated = listOf("same")),
        )) {
            val runtime = base.copy(hookCoverage = base.hookCoverage.copy(system = invalid))
            assertEquals(
                HookDiagnosticLevel.WARNING,
                generateHookDiagnostics(runtime).first { it.id == "vivo_freezer" }.level,
            )
            assertEquals(
                HookDiagnosticLevel.WARNING,
                generateHookDiagnostics(runtime).first { it.id == "hook_coverage" }.level,
            )
        }
    }
}
