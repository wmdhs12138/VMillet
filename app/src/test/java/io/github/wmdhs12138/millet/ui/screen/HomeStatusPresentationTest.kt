package io.github.wmdhs12138.millet.ui.screen

import io.github.wmdhs12138.millet.core.HookInstallRegistry
import io.github.wmdhs12138.millet.core.RootHelper
import io.github.wmdhs12138.millet.core.Tx
import io.github.wmdhs12138.millet.core.XposedPrefsBridge
import io.github.wmdhs12138.millet.ipc.HookCoverage
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 校验主页状态卡与 vivo 诊断引擎的一致性。 */
class HomeStatusPresentationTest {

    private fun healthyCoverage(
        installed: Int = 39,
        failed: List<String> = emptyList(),
    ): HookCoverage = HookCoverage(
        system = HookInstallRegistry.Wire(
            installed = installed,
            total = installed + failed.size,
            unsupported = emptyList(),
            gated = emptyList(),
            failed = failed,
        ),
        capabilities = mapOf(
            HookCoverage.CAP_FREEZER_CORE to true,
            HookCoverage.CAP_DOZE_OBS to true,
            HookCoverage.CAP_FREEZER_MANAGER to true,
            HookCoverage.CAP_FREEZE_RECORD to true,
        ),
    )

    private fun healthyRuntime(
        coverage: HookCoverage = healthyCoverage(),
        supervisorReady: Boolean = true,
        dozeReady: Boolean = true,
        freezerReady: Boolean = true,
        binderAlive: Boolean = true,
    ): VivoBinderClient.RuntimeStatusSnapshot = VivoBinderClient.RuntimeStatusSnapshot(
        binderAlive = binderAlive,
        freezerReady = freezerReady,
        supervisorReady = supervisorReady,
        dozeReady = dozeReady,
        hookCoverage = coverage,
    )

    private fun healthyKernelReport(): VivoBinderClient.KernelFreezerReport =
        VivoBinderClient.KernelFreezerReport(
            mode = RootHelper.KernelFreezer.CGROUP_V2,
            evidence = "CGROUP_V2_FROZEN",
        )

    @Test
    fun allChecksPassed_showsGreenWorkingStatus() {
        val status = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(),
            kernelReport = healthyKernelReport(),
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.WORKING, status.level)
        assertEquals(Tx.of("main_home_status_working"), status.title)
        assertEquals(Tx.of("main_home_mode_vivo_freezer"), status.modeLabel)
        assertEquals("39 Hooks", status.badgeLabel)
        assertTrue(status.showVersionSubtitle)
    }

    @Test
    fun hookInstallFailure_downgradesToYellowPartialStatus() {
        val status = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(
                coverage = healthyCoverage(failed = listOf("V9"))
            ),
            kernelReport = healthyKernelReport(),
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.PARTIAL, status.level)
        assertEquals(Tx.of("main_home_status_partial"), status.title)
        assertEquals(Tx.plural("main_home_mode_hooks_failed", 1), status.modeLabel)
        assertEquals(Tx.plural("main_home_badge_warnings", 1), status.badgeLabel)
    }

    @Test
    fun missingDozeController_downgradesToYellowServicesPending() {
        val status = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(dozeReady = false),
            kernelReport = healthyKernelReport(),
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.PARTIAL, status.level)
        assertEquals(Tx.of("main_home_status_partial"), status.title)
        assertEquals(Tx.of("main_home_mode_services_pending"), status.modeLabel)
    }

    @Test
    fun kernelUnconfirmed_downgradesToYellow() {
        val status = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(),
            kernelReport = VivoBinderClient.KernelFreezerReport(
                mode = RootHelper.KernelFreezer.UNKNOWN,
                evidence = "UNCONFIRMED",
            ),
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.PARTIAL, status.level)
        assertEquals(Tx.of("main_home_mode_kernel_unconfirmed"), status.modeLabel)
    }

    @Test
    fun criticalConflict_showsRedConflictStatus() {
        val status = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(),
            kernelReport = healthyKernelReport(),
            romRecognized = true,
            conflictReport = conflictReport(true),
        )
        assertEquals(HomeStatusLevel.INACTIVE, status.level)
        assertEquals(Tx.of("main_home_status_error"), status.title)
        assertEquals(Tx.of("main_home_mode_conflict"), status.modeLabel)
    }

    @Test
    fun missingScope_showsYellowScopeMissing() {
        val framework = XposedPrefsBridge.XposedFrameworkState(
            isServiceConnected = true,
            apiVersion = 102,
            frameworkName = "LSPosed",
            frameworkVersion = "1.10.2",
            supportsSystemHook = true,
            supportsRemotePrefs = true,
            scope = listOf("com.android.systemui"),
            runningTargets = emptyList(),
        )
        val status = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(),
            kernelReport = healthyKernelReport(),
            frameworkState = framework,
            romRecognized = true,
        )
        assertEquals(Tx.plural("main_home_mode_scope_missing", 2), status.modeLabel)
    }

    @Test
    fun offlineOrNotReady_showsInactive() {
        val offline = resolveHomeStatusPresentation(
            runtimeStatus = VivoBinderClient.RuntimeStatusSnapshot(binderAlive = false),
            kernelReport = healthyKernelReport(),
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.INACTIVE, offline.level)
        assertEquals(Tx.of("main_home_status_service_disconnected"), offline.modeLabel)
        assertFalse(offline.showVersionSubtitle)

        val notReady = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(freezerReady = false),
            kernelReport = healthyKernelReport(),
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.INACTIVE, notReady.level)
        assertEquals(Tx.of("main_home_status_inactive"), notReady.title)
    }

    @Test
    fun initialUnchecked_beforeFirstProbe_showsOptimisticWorking() {
        val status = resolveHomeStatusPresentation(
            runtimeStatus = VivoBinderClient.RuntimeStatusSnapshot(),
            kernelReport = null,
            romRecognized = false,
            runtimeChecked = false,
        )
        assertEquals(HomeStatusLevel.WORKING, status.level)
        assertTrue(status.showVersionSubtitle)
    }

    private fun conflictReport(critical: Boolean) = io.github.wmdhs12138.millet.core.ConflictReport(
        items = if (!critical) emptyList() else listOf(
            io.github.wmdhs12138.millet.core.ConflictItem(
                id = "app_com.trae.fuckvivofreeze",
                category = io.github.wmdhs12138.millet.core.ConflictCategory.APP_PACKAGE,
                severity = io.github.wmdhs12138.millet.core.ConflictSeverity.CRITICAL,
                title = "FuckVivoFreeze",
                detail = "conflict",
                suggestion = "disable",
            )
        ),
    )
}
