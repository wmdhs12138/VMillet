package io.github.wmdhs12138.millet.ui.vm

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.wmdhs12138.millet.core.ConflictReport
import io.github.wmdhs12138.millet.ipc.VivoBinderClient
import io.github.wmdhs12138.millet.ui.data.RuntimeAndAppsRepository
import io.github.wmdhs12138.millet.ui.screen.RunningProcessUiModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class HomeUiState(
    val runtimeStatus: VivoBinderClient.RuntimeStatusSnapshot = VivoBinderClient.RuntimeStatusSnapshot(),
    val runtimeChecked: Boolean = false,
    val configuredRuleCount: Int = 0,
    val runningProcesses: List<RunningProcessUiModel> = emptyList(),
    val snapshotUnavailable: Boolean = false,
    val kernelReport: VivoBinderClient.KernelFreezerReport? = null,
    val conflictReport: ConflictReport = ConflictReport.EMPTY,
    val isKernelProbing: Boolean = false,
)

/**
 * 主页 ViewModel：将已配置应用计数等衍生计算移出组合阶段，并复用仓库级单飞内核/后端诊断流。
 */
class HomeViewModel(
    private val runtimeRepo: RuntimeAndAppsRepository,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private var refreshJob: Job? = null

    private val configuredRuleCountFlow = runtimeRepo.installedAppsFlow
        .map { apps ->
            apps.asSequence()
                .filter { it.hasAnyConfig }
                .map { "${it.packageName}:${it.uid}" }
                .distinct()
                .count()
        }
        .distinctUntilChanged()
        .flowOn(computeDispatcher)

    private val baseStateFlow = combine(
        runtimeRepo.runtimeStatusFlow,
        runtimeRepo.runtimeCheckedFlow,
        configuredRuleCountFlow,
        runtimeRepo.runningProcessesFlow,
        runtimeRepo.processSnapshotUnavailableFlow,
        runtimeRepo.kernelReportFlow,
        runtimeRepo.conflictReportFlow,
        runtimeRepo.isKernelProbingFlow,
    ) { values ->
        HomeUiState(
            runtimeStatus = values[0] as VivoBinderClient.RuntimeStatusSnapshot,
            runtimeChecked = values[1] as Boolean,
            configuredRuleCount = values[2] as Int,
            runningProcesses = values[3] as List<RunningProcessUiModel>,
            snapshotUnavailable = values[4] as Boolean,
            kernelReport = values[5] as VivoBinderClient.KernelFreezerReport?,
            conflictReport = values[6] as ConflictReport,
            isKernelProbing = values[7] as Boolean,
        )
    }

    val uiState: StateFlow<HomeUiState> = baseStateFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HomeUiState(
            runtimeStatus = runtimeRepo.runtimeStatusFlow.value,
            runtimeChecked = runtimeRepo.runtimeCheckedFlow.value,
            runningProcesses = runtimeRepo.runningProcessesFlow.value,
            snapshotUnavailable = runtimeRepo.processSnapshotUnavailableFlow.value,
            kernelReport = runtimeRepo.kernelReportFlow.value,
            conflictReport = runtimeRepo.conflictReportFlow.value,
            isKernelProbing = runtimeRepo.isKernelProbingFlow.value,
        ),
    )

    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            runtimeRepo.refreshRuntimeAndProcesses(visible = true)
            runtimeRepo.refreshKernelDiagnostics(force = true)
            runtimeRepo.refreshInstalledPackages(force = true, visible = true)
        }
    }

    fun probeDiagnostics(force: Boolean = true) {
        viewModelScope.launch {
            runtimeRepo.refreshKernelDiagnostics(force = force)
        }
    }

    fun thawAll() {
        viewModelScope.launch {
            runtimeRepo.thawAllFrozenUids()
        }
    }
}
