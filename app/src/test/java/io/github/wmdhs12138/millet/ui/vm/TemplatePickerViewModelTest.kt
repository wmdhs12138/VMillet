package io.github.wmdhs12138.millet.ui.vm

import android.content.SharedPreferences
import io.github.wmdhs12138.millet.core.PolicyFlag
import io.github.wmdhs12138.millet.core.PolicyTemplate
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import io.github.wmdhs12138.millet.ui.MainDispatcherRule
import io.github.wmdhs12138.millet.ui.data.InMemorySharedPreferences
import io.github.wmdhs12138.millet.ui.data.InstalledPackageSource
import io.github.wmdhs12138.millet.ui.data.PolicyRepository
import io.github.wmdhs12138.millet.ui.data.PolicyWriter
import io.github.wmdhs12138.millet.ui.data.RawPackageMeta
import io.github.wmdhs12138.millet.ui.data.RuntimeAndAppsRepository
import io.github.wmdhs12138.millet.ui.data.RuntimeEnvironmentSource
import io.github.wmdhs12138.millet.ui.screen.RunningProcessUiModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import io.github.wmdhs12138.millet.core.Tx
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TemplatePickerViewModelTest {

    @get:Rule
    val mainRule = MainDispatcherRule(StandardTestDispatcher())

    private class DirectWriter(private val prefs: SharedPreferences) : PolicyWriter {
        override fun putBoolean(key: String, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }
        override fun putDetailedLogging(enabled: Boolean) = Unit
        override fun putStringSets(updates: Map<String, Set<String>>, notifyKey: String) {
            val editor = prefs.edit()
            for ((k, v) in updates) editor.putStringSet(k, LinkedHashSet(v))
            editor.apply()
        }
        override fun saveCustomTemplate(id: String?, name: String, flags: Set<PolicyFlag>): PolicyTemplate? = null
        override fun deleteCustomTemplate(id: String) = Unit
    }

    private class FakePackageSource : InstalledPackageSource {
        override suspend fun loadPrimaryPackages(): List<RawPackageMeta> = listOf(
            RawPackageMeta("微信", "com.tencent.mm", 10123, "8.0", 1L, isSystem = false),
            RawPackageMeta("淘宝", "com.taobao.taobao", 10124, "10.0", 1L, isSystem = false),
            RawPackageMeta("系统相册", "com.vivo.gallery", 10045, "1.0", 1L, isSystem = true),
        )

        override suspend fun loadDualPackages(primaryByPackage: Map<String, RawPackageMeta>) =
            emptyList<RawPackageMeta>() to false
    }

    private class FakeRuntimeSource(
        private val processes: List<RunningProcessUiModel> = emptyList(),
    ) : RuntimeEnvironmentSource {
        override suspend fun queryRuntimeStatus() = VivoBinderClient.RuntimeStatusSnapshot(
            binderAlive = true,
            freezerReady = true,
        )
        override suspend fun queryRunningProcesses(): List<RunningProcessUiModel> = processes
        override suspend fun readBatteryUnrestrictedPackages(): Set<String> = emptySet()
        override suspend fun thawAllFrozenUids(): Int = 0
    }

    @Test
    fun templateDetailPickerComputesCandidatesLazilyWithPreformattedLabels() = runTest(mainRule.dispatcher) {
        val prefs = InMemorySharedPreferences()
        val policyRepo = PolicyRepository(prefs, DirectWriter(prefs))
        val repoScope = CoroutineScope(SupervisorJob() + mainRule.dispatcher)
        val runtimeRepo = RuntimeAndAppsRepository(
            policyRepository = policyRepo,
            packageSource = FakePackageSource(),
            environmentSource = FakeRuntimeSource(),
            scope = repoScope,
            computeDispatcher = mainRule.dispatcher,
        )
        runtimeRepo.refreshRuntimeAndProcesses()
        runtimeRepo.refreshInstalledPackages()
        policyRepo.toggleAppPolicy("com.taobao.taobao", 10124, PolicyFlag.WHITE, true)
        testScheduler.advanceUntilIdle()

        val vm = PolicyTemplateDetailViewModel(
            templateId = "builtin_unrestricted",
            policyRepo = policyRepo,
            runtimeRepo = runtimeRepo,
            computeDispatcher = mainRule.dispatcher,
        )
        val collector = launch { vm.pickerUiState.collect() }
        testScheduler.advanceUntilIdle()

        // Closed picker keeps candidates empty
        assertTrue(vm.pickerUiState.value.candidates.isEmpty())

        // Opening picker excludes already-matched Taobao and hides unconfigured system Gallery by default
        vm.setPickerOpen(true)
        testScheduler.advanceUntilIdle()
        val openState = vm.pickerUiState.value
        assertFalse(openState.isLoading)
        assertEquals(listOf("com.tencent.mm"), openState.candidates.map { it.app.packageName })
        assertEquals(Tx.of("policy_describe_none"), openState.candidates.first().stateLabel)

        // Configuring MESSAGE on WeChat updates its preformatted label off main thread
        policyRepo.toggleAppPolicy("com.tencent.mm", 10123, PolicyFlag.MESSAGE, true)
        testScheduler.advanceUntilIdle()
        assertTrue(Tx.parse(vm.pickerUiState.value.candidates.first().stateLabel)?.name?.startsWith("policy_state_current") == true)

        // Including system apps reveals Gallery
        vm.togglePickerIncludeSystem()
        testScheduler.advanceUntilIdle()
        assertEquals(
            setOf("com.tencent.mm", "com.vivo.gallery"),
            vm.pickerUiState.value.candidates.map { it.app.packageName }.toSet(),
        )

        // Search filters by name
        vm.setPickerQuery("相册")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("com.vivo.gallery"), vm.pickerUiState.value.candidates.map { it.app.packageName })

        collector.cancel()
        repoScope.cancel()
    }

    @Test
    fun templatePickerMergesRunningPrimarySystemAppAndSurfacesAlreadyUsingHint() = runTest(mainRule.dispatcher) {
        val prefs = InMemorySharedPreferences()
        val policyRepo = PolicyRepository(prefs, DirectWriter(prefs))
        val repoScope = CoroutineScope(SupervisorJob() + mainRule.dispatcher)
        val runningMarket = RunningProcessUiModel(
            packageName = "com.vivo.store",
            appName = "应用商店",
            uid = 10168,
            pids = listOf(4200),
            isFrozen = false,
            isSystem = true,
            processCount = 1,
            memSizeKb = 4096L,
            formattedMemSize = "4.0 MB",
        )
        val runtimeRepo = RuntimeAndAppsRepository(
            policyRepository = policyRepo,
            packageSource = FakePackageSource(),
            environmentSource = FakeRuntimeSource(processes = listOf(runningMarket)),
            scope = repoScope,
            computeDispatcher = mainRule.dispatcher,
        )
        runtimeRepo.refreshRuntimeAndProcesses()
        runtimeRepo.refreshInstalledPackages()
        policyRepo.toggleAppPolicy("com.taobao.taobao", 10124, PolicyFlag.WHITE, true)
        testScheduler.advanceUntilIdle()

        val vm = PolicyTemplateDetailViewModel(
            templateId = "builtin_unrestricted",
            policyRepo = policyRepo,
            runtimeRepo = runtimeRepo,
            computeDispatcher = mainRule.dispatcher,
        )
        val collector = launch { vm.pickerUiState.collect() }
        vm.setPickerOpen(true)
        testScheduler.advanceUntilIdle()

        // By default (includeSystem=false, blank query), unconfigured system Market is hidden
        assertFalse(vm.pickerUiState.value.includeSystem)
        assertEquals(listOf("com.tencent.mm"), vm.pickerUiState.value.candidates.map { it.app.packageName })

        // Non-blank search by name auto-includes system apps, including running primary apps absent from PackageManager
        vm.setPickerQuery("应用商店")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("com.vivo.store"), vm.pickerUiState.value.candidates.map { it.app.packageName })

        // Non-blank search by UID also matches running system app
        vm.setPickerQuery("10168")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("com.vivo.store"), vm.pickerUiState.value.candidates.map { it.app.packageName })

        // Toggling includeSystem with blank query includes Market alongside Gallery and WeChat
        vm.setPickerQuery("")
        vm.togglePickerIncludeSystem()
        testScheduler.advanceUntilIdle()
        assertTrue(vm.pickerUiState.value.candidates.any { it.app.packageName == "com.vivo.store" })

        // Searching an app already using the template surfaces alreadyUsingMatchCount
        vm.setPickerQuery("淘宝")
        testScheduler.advanceUntilIdle()
        assertTrue(vm.pickerUiState.value.candidates.isEmpty())
        assertEquals(1, vm.pickerUiState.value.alreadyUsingMatchCount)

        collector.cancel()
        repoScope.cancel()
    }
}
