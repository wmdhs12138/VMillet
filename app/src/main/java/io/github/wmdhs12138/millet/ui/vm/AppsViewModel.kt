package io.github.wmdhs12138.millet.ui.vm

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.wmdhs12138.millet.core.VivoCloudLists
import io.github.wmdhs12138.millet.ui.data.PolicyDerivedSnapshot
import io.github.wmdhs12138.millet.ui.data.PolicyRepository
import io.github.wmdhs12138.millet.ui.data.RuntimeAndAppsRepository
import io.github.wmdhs12138.millet.ui.data.computePolicyDerivedSnapshot
import io.github.wmdhs12138.millet.ui.screen.AppCategoryFilter
import io.github.wmdhs12138.millet.ui.screen.InstalledAppUiModel
import io.github.wmdhs12138.millet.ui.screen.PolicyHubSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal const val SEARCH_DEBOUNCE_MS = 150L

@OptIn(FlowPreview::class)
internal fun Flow<String>.debouncedSearchQuery(debounceMs: Long = SEARCH_DEBOUNCE_MS): Flow<String> =
    debounce { query -> if (query.isBlank()) 0L else debounceMs }
        .distinctUntilChanged()

@Immutable
data class AppsUiState(
    val filteredApps: List<InstalledAppUiModel> = emptyList(),
    val categoryCounts: List<Int> = List(AppCategoryFilter.entries.size) { 0 },
    val templateCount: Int = 0,
    val hubSummary: PolicyHubSummary = PolicyHubSummary(
        usageByTemplate = emptyMap(),
        appliedApps = 0,
    ),
    val searchQuery: String = "",
    val selectedCategoryIndex: Int = 0,
    val showSystemApps: Boolean = false,
    val isRefreshing: Boolean = false,
    val isInitialLoading: Boolean = false,
    val cloudInstalledCount: Int = 0,
    val cloudListsLoaded: Boolean = false,
)

private fun resolveCloudInstalledCount(
    lists: VivoCloudLists?,
    apps: List<InstalledAppUiModel>,
): Int {
    if (lists == null) return 0
    val packages = lists.freezeTabPackages + lists.dozeTabPackages +
        lists.backgroundWhite + lists.backgroundBlack
    if (packages.isEmpty()) return 0
    return apps.count { it.packageName in packages }
}

/**
 * 应用策略页 ViewModel：复用 [RuntimeAndAppsRepository.policyDerivedFlow] 预计算快照，
 * 搜索采用 150ms 防抖在后台线程过滤，同时输入框文本即时回显无延迟。
 */
class AppsViewModel(
    private val policyRepo: PolicyRepository,
    private val runtimeRepo: RuntimeAndAppsRepository,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val searchQueryFlow = MutableStateFlow("")
    private val selectedCategoryIndexFlow = MutableStateFlow(0)
    private val showSystemAppsFlow = MutableStateFlow(false)

    private fun resolveInitialDerived(): PolicyDerivedSnapshot {
        val cached = runtimeRepo.policyDerivedFlow.value
        val currentApps = runtimeRepo.installedAppsFlow.value
        return if (cached.sourceApps === currentApps || currentApps.isEmpty()) {
            cached
        } else {
            computePolicyDerivedSnapshot(
                apps = currentApps,
                prefs = policyRepo.prefsFlow.value,
                templates = policyRepo.templatesFlow.value,
            )
        }
    }

    private fun buildDefaultInitialState(): AppsUiState {
        val derived = resolveInitialDerived()
        val templates = derived.templates.ifEmpty { policyRepo.templatesFlow.value }
        val isRefreshing = runtimeRepo.isAppsRefreshingFlow.value
        val hasLoaded = runtimeRepo.hasLoadedAppsFlow.value
        return AppsUiState(
            filteredApps = derived.defaultFilteredApps,
            categoryCounts = derived.defaultCategoryCounts,
            templateCount = templates.size,
            hubSummary = derived.hubSummary,
            searchQuery = "",
            selectedCategoryIndex = 0,
            showSystemApps = false,
            isRefreshing = isRefreshing,
            isInitialLoading = derived.sourceApps.isEmpty() && (!hasLoaded || isRefreshing),
            cloudInstalledCount = resolveCloudInstalledCount(
                runtimeRepo.cloudListsFlow.value,
                derived.sourceApps,
            ),
            cloudListsLoaded = runtimeRepo.cloudListsFlow.value != null,
        )
    }

    private val computedStateFlow: Flow<AppsUiState> = combine(
        runtimeRepo.policyDerivedFlow,
        runtimeRepo.isAppsRefreshingFlow,
        runtimeRepo.hasLoadedAppsFlow,
        searchQueryFlow.debouncedSearchQuery(),
        selectedCategoryIndexFlow,
        showSystemAppsFlow,
        runtimeRepo.cloudListsFlow,
    ) { values ->
        val derived = values[0] as PolicyDerivedSnapshot
        val isRefreshing = values[1] as Boolean
        val hasLoaded = values[2] as Boolean
        val debouncedQuery = values[3] as String
        val selectedCategoryIndex = values[4] as Int
        val showSystemApps = values[5] as Boolean
        val cloudLists = values[6] as VivoCloudLists?

        val isDefaultView = debouncedQuery.isBlank() && selectedCategoryIndex == 0 && !showSystemApps
        val filteredApps: List<InstalledAppUiModel>
        val categoryCounts: List<Int>
        if (isDefaultView) {
            filteredApps = derived.defaultFilteredApps
            categoryCounts = derived.defaultCategoryCounts
        } else {
            val apps = derived.sourceApps
            val selectedCategory = AppCategoryFilter.entries.getOrElse(selectedCategoryIndex) { AppCategoryFilter.ALL }
            val q = debouncedQuery.trim()
            filteredApps = apps.filter { app ->
                val sysMatch = showSystemApps || q.isNotEmpty() || !app.isSystem || app.hasAnyConfig
                val catMatch = selectedCategory.matches(app)
                val queryMatch = q.isEmpty() ||
                    app.appName.contains(q, ignoreCase = true) ||
                    app.packageName.contains(q, ignoreCase = true) ||
                    app.uid.toString().contains(q)
                sysMatch && catMatch && queryMatch
            }
            categoryCounts = if (!showSystemApps) {
                derived.defaultCategoryCounts
            } else {
                val counts = IntArray(AppCategoryFilter.entries.size)
                for (app in apps) {
                    for (cat in AppCategoryFilter.entries) {
                        if (cat.matches(app)) counts[cat.ordinal]++
                    }
                }
                counts.toList()
            }
        }
        AppsUiState(
            filteredApps = filteredApps,
            categoryCounts = categoryCounts,
            templateCount = derived.templates.size,
            hubSummary = derived.hubSummary,
            searchQuery = debouncedQuery,
            selectedCategoryIndex = selectedCategoryIndex,
            showSystemApps = showSystemApps,
            isRefreshing = isRefreshing,
            isInitialLoading = derived.sourceApps.isEmpty() && (!hasLoaded || isRefreshing),
            cloudInstalledCount = resolveCloudInstalledCount(cloudLists, derived.sourceApps),
            cloudListsLoaded = cloudLists != null,
        )
    }.flowOn(computeDispatcher)

    val uiState: StateFlow<AppsUiState> = combine(
        computedStateFlow,
        searchQueryFlow,
    ) { computed, rawQuery ->
        if (computed.searchQuery == rawQuery) computed else computed.copy(searchQuery = rawQuery)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = buildDefaultInitialState(),
        )

    fun setSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun setSelectedCategoryIndex(index: Int) {
        selectedCategoryIndexFlow.value = index.coerceIn(0, AppCategoryFilter.entries.lastIndex)
    }

    fun toggleShowSystemApps() {
        showSystemAppsFlow.value = !showSystemAppsFlow.value
    }

    fun resetFilters() {
        searchQueryFlow.value = ""
        selectedCategoryIndexFlow.value = 0
    }

    fun refresh() {
        viewModelScope.launch {
            runtimeRepo.refreshInstalledPackages(force = true, visible = true)
        }
    }
}
