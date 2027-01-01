package io.github.wmdhs12138.millet.core

import io.github.wmdhs12138.millet.ipc.HookCoverage
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import io.github.wmdhs12138.millet.ui.component.HookCheckTokens
import io.github.wmdhs12138.millet.ui.component.HookDiagnosticLevel
import io.github.wmdhs12138.millet.ui.component.buildHookCheckReportText
import io.github.wmdhs12138.millet.ui.component.generateHookDiagnostics
import io.github.wmdhs12138.millet.ui.component.parseConsoleDetailRows
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖：
 * 1. 消息应用深睡网络白名单的 AppId 层投射；
 * 2. vivo 诊断条目明细行（consoleLines）与报告文本导出。
 */
class DiagnosticsAndBatteryPolicyTest {

    @Test
    fun messageDozeProjection_scrubsLegacySystemWhitelistEntriesOnUpgradeHotReload() {
        io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.resetProjectedMessageDozeForTest()
        val fakeController = FakeDeviceIdleController().apply {
            mPowerSaveWhitelistApps["com.tencent.mm"] = 10201
            updateWhitelistAppIdsLocked()
        }
        val appIds = mapOf("com.tencent.mm" to 10201)

        io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.restoreProjectedMessageDozePackages(
            arrayOf("com.tencent.mm")
        )
        val prefsWithWeChat = PrefsSnapshot(messageAppSet = setOf("com.tencent.mm"))
        assertTrue(
            io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.syncMessageAppsToDeviceIdle(
                controllerOverride = fakeController,
                prefsOverride = prefsWithWeChat,
                appIdResolver = { appIds[it] ?: -1 },
            )
        )
        assertFalse("com.tencent.mm" in fakeController.mPowerSaveWhitelistApps)
        assertTrue("com.vivo.pushservice" in fakeController.mPowerSaveWhitelistApps)
        assertEquals(listOf(10050, 10201), fakeController.mPowerSaveWhitelistAllAppIdArray.toList())
        assertTrue(fakeController.mPowerSaveWhitelistAllAppIds.contains(10201))
        assertEquals(listOf(10050, 10201), fakeController.mLocalActivityManager.lastAllAllowlist.toList())
        assertEquals(listOf(10050, 10201), fakeController.mLocalPowerManager.lastWhitelist.toList())
        assertEquals(emptyList<String>(), io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.snapshotProjectedMessageDozePackages().toList())
        io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.resetProjectedMessageDozeForTest()
    }

    @Test
    fun messageDozeProjection_projectsOnlyAtAppIdLayerWithoutMutatingSystemWhitelist() {
        io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.resetProjectedMessageDozeForTest()
        val fakeController = FakeDeviceIdleController()
        val appIds = mapOf(
            "com.tencent.mm" to 10201,
            "com.tencent.mobileqq" to 10202,
            "com.vivo.pushservice" to 10050,
        )
        val prefs1 = PrefsSnapshot(
            messageAppSet = setOf("com.tencent.mm", "com.tencent.mobileqq", "com.vivo.pushservice"),
            ignoreNetworkWakeSet = setOf("com.tencent.mobileqq"),
        )

        assertTrue(
            io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.syncMessageAppsToDeviceIdle(
                controllerOverride = fakeController,
                prefsOverride = prefs1,
                appIdResolver = { appIds[it] ?: -1 },
            )
        )
        assertEquals(mapOf("com.vivo.pushservice" to 10050), fakeController.mPowerSaveWhitelistApps)
        assertTrue(fakeController.mPowerSaveWhitelistUserApps.isEmpty())
        assertEquals(listOf(10050, 10201), fakeController.mPowerSaveWhitelistAllAppIdArray.toList())
        assertEquals(listOf(10050, 10201), fakeController.mPowerSaveWhitelistAllAppIds.toSortedList())
        assertEquals(listOf(10050, 10201), fakeController.mLocalActivityManager.lastAllAllowlist.toList())
        assertEquals(listOf(10050, 10201), fakeController.mLocalPowerManager.lastWhitelist.toList())
        assertEquals(1, fakeController.updateCount)
        assertEquals(1, fakeController.broadcastCount)

        fakeController.updateWhitelistAppIdsLocked()
        assertEquals(listOf(10050), fakeController.mPowerSaveWhitelistAllAppIdArray.toList())
        assertTrue(
            io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.applyProjectedAppIdsLocked(
                fakeController,
                intArrayOf(10050, 10201),
            )
        )
        assertEquals(listOf(10050, 10201), fakeController.mPowerSaveWhitelistAllAppIdArray.toList())
        assertEquals(listOf(10050, 10201), fakeController.mLocalActivityManager.lastAllAllowlist.toList())
        assertEquals(listOf(10050, 10201), fakeController.mLocalPowerManager.lastWhitelist.toList())

        assertFalse(
            io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.syncMessageAppsToDeviceIdle(
                controllerOverride = fakeController,
                prefsOverride = prefs1,
                appIdResolver = { appIds[it] ?: -1 },
            )
        )
        assertEquals(2, fakeController.updateCount)
        assertEquals(1, fakeController.broadcastCount)

        assertTrue(
            io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.clearProjectedMessageDozeWhitelist(
                controllerOverride = fakeController,
            )
        )
        assertEquals(mapOf("com.vivo.pushservice" to 10050), fakeController.mPowerSaveWhitelistApps)
        assertEquals(listOf(10050), fakeController.mPowerSaveWhitelistAllAppIdArray.toList())
        assertEquals(listOf(10050), fakeController.mPowerSaveWhitelistAllAppIds.toSortedList())
        assertEquals(listOf(10050), fakeController.mLocalActivityManager.lastAllowlistForTest().toList())
        assertEquals(listOf(10050), fakeController.mLocalPowerManager.lastWhitelist.toList())
        assertEquals(3, fakeController.updateCount)
        assertEquals(2, fakeController.broadcastCount)
        io.github.wmdhs12138.millet.system.BroadcastAndDozeHooks.resetProjectedMessageDozeForTest()
    }

    @Test
    fun diagnostics_vivoFreezerPassesAndExposesDetailedConsoleLines() {
        val sysWire = HookInstallRegistry.Wire(installed = 18, total = 18)
        val caps = mapOf(
            HookCoverage.CAP_FREEZER_MANAGER to true,
            HookCoverage.CAP_FREEZE_RECORD to true,
            HookCoverage.CAP_FREEZE_SUPERVISOR to true,
            HookCoverage.CAP_FREEZER_HANDLE to true,
            HookCoverage.CAP_RMS_KILL_SKIP to true,
            HookCoverage.CAP_FREEZER_CORE to true,
            HookCoverage.CAP_DOZE_OBS to true,
        )
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            supervisorReady = true,
            dozeReady = true,
            hookCoverage = HookCoverage(system = sysWire, capabilities = caps),
        )
        val entries = generateHookDiagnostics(runtime, kernelFreezer = RootHelper.KernelFreezer.CGROUP_V2)

        val freezerEntry = entries.first { it.id == "vivo_freezer" }
        assertEquals(HookDiagnosticLevel.PASSED, freezerEntry.level)
        assertEquals(Tx.of("hookcheck_freezer_summary_passed"), freezerEntry.summaryText)
        assertTrue(freezerEntry.consoleLines.any { it.contains("freezerManager=1") && it.contains("coreReg=1") })

        val covEntry = entries.first { it.id == "hook_coverage" }
        assertEquals(HookDiagnosticLevel.PASSED, covEntry.level)
        assertTrue(covEntry.consoleLines.any { it.startsWith("${HookCheckTokens.SYS_SIDE}: 18/18") })

        val report = buildHookCheckReportText(
            envLines = listOf("VMillet 1.6.1-vivo.5 | V2338A | OriginOS 7"),
            diagnostics = entries,
            rawCoverageWire = runtime.hookCoverage.encode(),
            timestamp = LocalDateTime.of(2026, 11, 23, 9, 30, 0),
        )
        assertTrue(report.contains("2026-11-23 09:30:00"))
        assertTrue(report.contains("Wire: sys="))
        assertTrue(report.contains("${HookCheckTokens.SYS_SIDE}: 18/18"))
    }

    @Test
    fun diagnostics_missingHooksExposeConcreteGapAndTargetHint() {
        val sysWire = HookInstallRegistry.Wire(
            installed = 17,
            total = 18,
            failed = listOf("V9"),
        )
        val caps = mapOf(
            HookCoverage.CAP_FREEZER_MANAGER to true,
            HookCoverage.CAP_FREEZE_RECORD to true,
            HookCoverage.CAP_FREEZER_CORE to false,
        )
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            hookCoverage = HookCoverage(system = sysWire, capabilities = caps),
        )
        val entries = generateHookDiagnostics(runtime)
        val freezerEntry = entries.first { it.id == "vivo_freezer" }
        assertEquals(HookDiagnosticLevel.WARNING, freezerEntry.level)
        assertTrue(freezerEntry.consoleLines.any { it.contains("${HookCheckTokens.GAP}:") })

        val covEntry = entries.first { it.id == "hook_coverage" }
        assertEquals(HookDiagnosticLevel.WARNING, covEntry.level)
        assertTrue(covEntry.consoleLines.any { it.contains("${HookCheckTokens.FAILED_TARGETS}:") && it.contains("Process#setProcessFrozen") })
    }

    @Test
    fun diagnostics_coreGapNamesMissingCoreHooksAndAvoidsPointlessHotReload() {
        val sysWire = HookInstallRegistry.Wire(
            installed = 17,
            total = 18,
            unsupported = listOf("V8"),
        )
        val caps = mapOf(
            HookCoverage.CAP_FREEZER_MANAGER to true,
            HookCoverage.CAP_FREEZE_RECORD to true,
            HookCoverage.CAP_FREEZER_CORE to false,
        )
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            hookCoverage = HookCoverage(system = sysWire, capabilities = caps),
        )
        val freezerEntry = generateHookDiagnostics(runtime).first { it.id == "vivo_freezer" }

        assertEquals(HookDiagnosticLevel.WARNING, freezerEntry.level)
        assertTrue(
            freezerEntry.consoleLines.any {
                it.contains("hookcheck_gap_freezer_core_unregistered_detail") && it.contains("V8")
            }
        )
        assertEquals(Tx.of("hookcheck_freezer_suggestion_unsupported"), freezerEntry.suggestion)
    }

    @Test
    fun diagnostics_coreGapWithInstallFailureStillSuggestsRecheck() {
        val sysWire = HookInstallRegistry.Wire(
            installed = 17,
            total = 18,
            failed = listOf("V9"),
        )
        val caps = mapOf(
            HookCoverage.CAP_FREEZER_MANAGER to true,
            HookCoverage.CAP_FREEZE_RECORD to true,
            HookCoverage.CAP_FREEZER_CORE to false,
        )
        val runtime = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
            hookCoverage = HookCoverage(system = sysWire, capabilities = caps),
        )
        val freezerEntry = generateHookDiagnostics(runtime).first { it.id == "vivo_freezer" }

        assertEquals(Tx.of("hookcheck_freezer_suggestion_recheck"), freezerEntry.suggestion)
    }

    @Test
    fun parseConsoleDetailRows_formatsCoverageCapabilitiesAndAlertsCleanly() {
        val tk = HookCheckTokens
        val rows = parseConsoleDetailRows(
            listOf(
                "${tk.SYS_SIDE}: 17/18 | ${tk.GATED}=S16,S17",
                "${tk.UNSUPPORTED}=S4,S5 | ${tk.GATED}=S16,S17",
                "${tk.CAPS}: freezerManager=1 freezeRecord=1 supervisor=1 | ${tk.REGISTRATION}: coreReg=0",
                "${tk.GAP}: ${TxInline.of("hookcheck_gap_freezer_core_unregistered", "0")} | ${tk.FAILED}=V9(Process#setProcessFrozen)",
                "${tk.TARGET_PROCESSES}: system=UP_TO_DATE(v1612)",
            )
        )

        assertEquals(tk.SYS_SIDE, rows[0].label)
        assertEquals("17/18", rows[0].value)
        assertFalse(rows[0].isSubRow)

        assertEquals(tk.GATED, rows[1].label)
        assertEquals("S16, S17", rows[1].value)
        assertTrue(rows[1].isSubRow)

        assertEquals(tk.UNSUPPORTED, rows[2].label)
        assertEquals("S4,S5", rows[2].value)

        val capsRow = rows.first { it.label == tk.CAPS }
        assertTrue(capsRow.value.contains("freezerManager"))
        val regRow = rows.first { it.label == tk.REGISTRATION }
        assertTrue(regRow.value.contains("coreReg"))

        val gapRow = rows.first { it.label == tk.GAP }
        assertTrue(gapRow.isAlert)
        assertEquals(TxInline.of("hookcheck_gap_freezer_core_unregistered", "0"), gapRow.value)
        val failSubRow = rows.first { it.label == tk.FAILED }
        assertTrue(failSubRow.isAlert && failSubRow.isSubRow)
        assertTrue(failSubRow.value.contains("setProcessFrozen"))

        val procRow = rows.first { it.label == tk.PROCESS }
        assertEquals("system=UP_TO_DATE(v1612)", procRow.value)
    }

    @Suppress("unused")
    private class FakeAppIdSet {
        private val set = LinkedHashSet<Int>()
        fun put(appId: Int, value: Boolean) { if (value) set.add(appId) else set.remove(appId) }
        fun clear() = set.clear()
        fun contains(appId: Int): Boolean = appId in set
        fun toSortedList(): List<Int> = set.sorted()
    }

    @Suppress("unused")
    private class FakeLocalActivityManager {
        var lastAllAllowlist: IntArray = IntArray(0)
        var lastExceptIdleAllowlist: IntArray = IntArray(0)
        fun lastAllowlistForTest(): IntArray = lastAllAllowlist
        fun setDeviceIdleAllowlist(allAppIds: IntArray, exceptIdleAppIds: IntArray) {
            lastAllAllowlist = allAppIds.copyOf()
            lastExceptIdleAllowlist = exceptIdleAppIds.copyOf()
        }
    }

    @Suppress("unused")
    private class FakeLocalPowerManager {
        var lastWhitelist: IntArray = IntArray(0)
        fun setDeviceIdleWhitelist(allAppIds: IntArray) { lastWhitelist = allAppIds.copyOf() }
    }

    @Suppress("unused")
    private class FakeDeviceIdleController {
        @JvmField
        val mPowerSaveWhitelistApps: MutableMap<String, Int> = LinkedHashMap<String, Int>().apply {
            put("com.vivo.pushservice", 10050)
        }
        @JvmField
        val mPowerSaveWhitelistUserApps: MutableMap<String, Int> = LinkedHashMap()
        @JvmField
        val mPowerSaveWhitelistAllAppIds = FakeAppIdSet()
        @JvmField
        var mPowerSaveWhitelistAllAppIdArray: IntArray = intArrayOf(10050)
        @JvmField
        var mPowerSaveWhitelistExceptIdleAppIdArray: IntArray = intArrayOf(10050)
        @JvmField
        val mLocalActivityManager = FakeLocalActivityManager()
        @JvmField
        val mLocalPowerManager = FakeLocalPowerManager()
        var updateCount: Int = 0
        var broadcastCount: Int = 0

        fun updateWhitelistAppIdsLocked() {
            updateCount++
            mPowerSaveWhitelistAllAppIds.clear()
            val merged = sortedSetOf<Int>()
            for (appId in mPowerSaveWhitelistApps.values) {
                merged.add(appId)
                mPowerSaveWhitelistAllAppIds.put(appId, true)
            }
            for (appId in mPowerSaveWhitelistUserApps.values) {
                merged.add(appId)
                mPowerSaveWhitelistAllAppIds.put(appId, true)
            }
            mPowerSaveWhitelistAllAppIdArray = merged.toIntArray()
            mLocalActivityManager.setDeviceIdleAllowlist(
                mPowerSaveWhitelistAllAppIdArray,
                mPowerSaveWhitelistExceptIdleAppIdArray,
            )
            mLocalPowerManager.setDeviceIdleWhitelist(mPowerSaveWhitelistAllAppIdArray)
        }

        fun reportPowerSaveWhitelistChangedLocked() { broadcastCount++ }
    }
}
