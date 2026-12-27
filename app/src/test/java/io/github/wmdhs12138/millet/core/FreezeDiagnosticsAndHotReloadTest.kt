package io.github.wmdhs12138.millet.core

import io.github.wmdhs12138.millet.ipc.HookCoverage
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import io.github.wmdhs12138.millet.ui.screen.HomeStatusLevel
import io.github.wmdhs12138.millet.ui.screen.resolveHomeStatusPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreezeDiagnosticsAndHotReloadTest {

    private fun healthyRuntime(): VivoBinderClient.RuntimeStatusSnapshot {
        val wire = HookInstallRegistry.Wire(installed = 20, total = 20)
        return VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            supervisorReady = true,
            dozeReady = true,
            hookCoverage = HookCoverage(
                system = wire,
                capabilities = mapOf(
                    HookCoverage.CAP_FREEZER_CORE to true,
                    HookCoverage.CAP_FREEZER_MANAGER to true,
                    HookCoverage.CAP_FREEZE_RECORD to true,
                    HookCoverage.CAP_DOZE_OBS to true,
                ),
            ),
        )
    }

    private fun healthyKernelReport(): VivoBinderClient.KernelFreezerReport =
        VivoBinderClient.KernelFreezerReport(
            mode = RootHelper.KernelFreezer.CGROUP_V2,
            evidence = "CGROUP_V2_FROZEN",
        )

    @Test
    fun conflictDetector_detectsKnownAppsRootModulesAndIgnoresUnrelated() {
        val parsed = ConflictEnvironmentDetector.parseRootModuleScanOutput(
            listOf(
                "lib_tombstone|墓碑附加模块|freezer",
                "custom_tweak|某优化模块|fast_freeze",
                "universal-gms-doze|Universal GMS Doze|",
                "rekernel_x|ReKernel-X|",
            )
        )
        assertEquals(4, parsed.size)

        val report = ConflictEnvironmentDetector.evaluate(
            enabledPackages = setOf(
                "nep.timeline.cfreezer",
                "cn.myflv.noactive",
                "com.trae.fuckvivofreeze",
                "com.ghostlock.app",
                "com.hchen.appretention",
                "com.venus.backgroundopt",
                "com.kooritea.fcmfix",
            ),
            rootModules = parsed,
            scannedRootModules = true,
            lsposedModules = mapOf(
                "nep.timeline.cfreezer" to LsposedModuleState(enabled = true, scope = setOf("system")),
                "cn.myflv.noactive" to LsposedModuleState(enabled = true, scope = setOf("android")),
                "com.trae.fuckvivofreeze" to LsposedModuleState(enabled = true, scope = setOf("system")),
            ),
        )
        assertTrue(report.hasCritical)
        assertTrue(report.hasWarning)
        assertTrue(report.items.any { it.id == "root_mod_lib_tombstone" && it.severity == ConflictSeverity.CRITICAL })
        assertTrue(report.items.any { it.id == "root_mod_script_custom_tweak" })
        assertTrue(report.items.any { it.id == "root_mod_universal-gms-doze" && it.severity == ConflictSeverity.WARNING })
        assertTrue(report.items.any { it.id == "app_nep.timeline.cfreezer" && it.severity == ConflictSeverity.WARNING })
        assertTrue(report.items.any { it.id == "app_cn.myflv.noactive" && it.severity == ConflictSeverity.WARNING })
        assertTrue(report.items.any { it.id == "app_com.trae.fuckvivofreeze" && it.severity == ConflictSeverity.CRITICAL })
        assertFalse(report.items.any { it.id.contains("ghostlock") })
        assertFalse(report.items.any { it.id.contains("appretention") })
        assertFalse(report.items.any { it.id.contains("backgroundopt") })
        assertFalse(report.items.any { it.id.contains("fcmfix") })
        assertFalse(report.items.any { it.id.contains("rekernel") })
    }

    @Test
    fun conflictDetector_warningOnlyDowngradesHomeStatusToPartial() {
        val report = ConflictEnvironmentDetector.evaluate(
            enabledPackages = setOf("nep.timeline.cirno"),
            rootModules = emptyList(),
            lsposedModules = mapOf(
                "nep.timeline.cirno" to LsposedModuleState(enabled = true, scope = setOf("system")),
            ),
        )
        assertFalse(report.hasCritical)
        assertTrue(report.hasWarning)

        val homeStatus = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(),
            kernelReport = healthyKernelReport(),
            conflictReport = report,
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.PARTIAL, homeStatus.level)
        assertEquals(Tx.of("main_home_mode_potential_conflict"), homeStatus.modeLabel)
    }

    @Test
    fun conflictDetector_unverifiedLsposedInfoDoesNotDowngradeHomeStatus() {
        val report = ConflictEnvironmentDetector.evaluate(
            enabledPackages = setOf("cn.myflv.noactive"),
            rootModules = emptyList(),
            lsposedModules = null,
        )
        assertFalse(report.hasCritical)
        assertFalse(report.hasWarning)
        assertTrue(report.hasInfo)

        val homeStatus = resolveHomeStatusPresentation(
            runtimeStatus = healthyRuntime(),
            kernelReport = healthyKernelReport(),
            conflictReport = report,
            romRecognized = true,
        )
        assertEquals(HomeStatusLevel.WORKING, homeStatus.level)
    }

    @Test
    fun conflictDetector_ignoresDisabledOrUnscopedLsposedModules() {
        val report = ConflictEnvironmentDetector.evaluate(
            enabledPackages = setOf(
                "nep.timeline.cfreezer",
                "cn.myflv.noactive",
                "io.github.jark006.freezeit",
            ),
            rootModules = emptyList(),
            lsposedModules = mapOf(
                "nep.timeline.cfreezer" to LsposedModuleState(enabled = false, scope = setOf("system")),
                "cn.myflv.noactive" to LsposedModuleState(
                    enabled = true,
                    scope = setOf("com.android.settings"),
                ),
            ),
        )
        assertTrue(report.items.none { it.id == "app_nep.timeline.cfreezer" })
        assertTrue(report.items.none { it.id == "app_cn.myflv.noactive" })
        assertTrue(report.items.any { it.id == "app_io.github.jark006.freezeit" })
    }

    @Test
    fun appFreezeDiagnosisCodec_roundTrip() {
        val original = AppFreezeDiagnosisReport(
            uid = 10234,
            packageName = "com.tencent.mm",
            freezerReady = true,
            uidFrozen = false,
            items = listOf(
                AppFreezeDiagnosisItem(
                    code = "white_list",
                    severity = DiagnosisSeverity.BLOCKER,
                    title = "免冻白名单",
                    detail = "包含分隔符|与\n换行测试",
                    suggestion = "移出免冻白名单",
                ),
                AppFreezeDiagnosisItem(
                    code = "foreground_service",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = "活跃前台服务",
                    detail = "前台服务运行中",
                ),
            ),
        )
        val decoded = AppFreezeDiagnosisCodec.decode(AppFreezeDiagnosisCodec.encode(original))
        assertNotNull(decoded)
        assertEquals(10234, decoded!!.uid)
        assertEquals("com.tencent.mm", decoded.packageName)
        assertTrue(decoded.freezerReady)
        assertFalse(decoded.uidFrozen)
        assertEquals(2, decoded.items.size)
        assertEquals(DiagnosisSeverity.BLOCKER, decoded.items[0].severity)
        assertFalse(decoded.items[0].detail.contains('|'))
        assertFalse(decoded.items[0].detail.contains('\n'))
        assertEquals("移出免冻白名单", decoded.items[0].suggestion)
        assertEquals(null, decoded.items[1].suggestion)

        val txReport = original.copy(
            items = listOf(
                AppFreezeDiagnosisItem(
                    code = "active",
                    severity = DiagnosisSeverity.ACTIVE,
                    title = Tx.of("diag_frozen_title"),
                    detail = Tx.of("diag_package_name", "com.tencent.mm"),
                    suggestion = Tx.of("diag_got_it"),
                ),
            ),
        )
        val txDecoded = AppFreezeDiagnosisCodec.decode(AppFreezeDiagnosisCodec.encode(txReport))!!
        assertEquals(txReport.items, txDecoded.items)
    }

    @Test
    fun appFreezeDiagnosisFormatAge_values() {
        assertEquals("", AppFreezeDiagnosisCodec.formatAge(-1L))
        assertEquals(Tx.of("diag_age_just_now"), AppFreezeDiagnosisCodec.formatAge(1_000L))
        assertEquals(Tx.plural("diag_age_seconds_ago", 12), AppFreezeDiagnosisCodec.formatAge(12_000L))
        assertEquals(Tx.plural("diag_age_minutes_ago", 3), AppFreezeDiagnosisCodec.formatAge(180_000L))
        assertEquals(Tx.plural("diag_age_hours_ago", 2), AppFreezeDiagnosisCodec.formatAge(7_200_000L))
    }
}
