package io.github.wmdhs12138.millet.ui.vm

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.wmdhs12138.millet.R
import io.github.wmdhs12138.millet.core.PrefsDefaults
import io.github.wmdhs12138.millet.core.PrefsKeys
import io.github.wmdhs12138.millet.core.VivoCloudLists
import io.github.wmdhs12138.millet.core.XposedPrefsBridge
import io.github.wmdhs12138.millet.ui.data.PolicyRepository
import io.github.wmdhs12138.millet.ui.data.RuntimeAndAppsRepository
import io.github.wmdhs12138.millet.ui.screen.InstalledAppUiModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** vivo 官方云名单的三个展示分类。 */
enum class CloudListTab(
    @StringRes val titleRes: Int,
    @StringRes val descriptionRes: Int,
) {
    DOZE(R.string.main_cloud_doze_short, R.string.main_cloud_tab_doze_desc),
    FREEZE(R.string.main_cloud_frozen_short, R.string.main_cloud_tab_frozen_desc),
    BG(R.string.main_cloud_bg_short, R.string.main_cloud_tab_bg_desc),
    FORCE(R.string.main_cloud_force_short, R.string.main_cloud_tab_force_desc);

    fun packagesOf(lists: VivoCloudLists): Set<String> = when (this) {
        DOZE -> lists.dozeTabPackages
        FREEZE -> lists.freezeTabPackages
        BG -> lists.backgroundWhite + lists.backgroundBlack
        FORCE -> lists.forceTabPackages
    }
}

@Immutable
data class CloudListsUiState(
    val lists: VivoCloudLists? = null,
    val selectedTabIndex: Int = 0,
    val searchQuery: String = "",
    val showUninstalled: Boolean = false,
    val tabPackageCount: Int = 0,
    val installedPkgCount: Int = 0,
    val uninstalledCount: Int = 0,
    val installedMatches: List<InstalledAppUiModel> = emptyList(),
    val uninstalledMatches: List<String> = emptyList(),
    val blockCloudDoze: Boolean = PrefsDefaults.BLOCK_CLOUD_DOZE_WHITELIST,
    val blockCloudFrozen: Boolean = PrefsDefaults.BLOCK_CLOUD_FROZEN_WHITELIST,
    val isRefreshing: Boolean = false,
    val isComputing: Boolean = false,
    val pemScopeMissing: Boolean = false,
)

/**
 * vivo 官方云名单子页面 ViewModel。
 *
 * 数据来自 system_server 的 `TX_GET_CLOUD_LISTS`：UEPP 配置文件（FreezeApp / DozeWhiteAppPlugin）
 * 合并运行期 Hook 捕获的免冻来源。搜索与安装状态匹配全部在后台线程完成。
 */
@OptIn(FlowPreview::class)
class CloudListsViewModel(
    private val policyRepo: PolicyRepository,
    private val runtimeRepo: RuntimeAndAppsRepository,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val selectedTabIndexFlow = MutableStateFlow(0)
    private val searchQueryFlow = MutableStateFlow("")
    private val showUninstalledFlow = MutableStateFlow(false)
    private val computingFlow = MutableStateFlow(false)

    init {
        // 首次进入页面主动拉一次，避免用户从应用页直接进来时仍停留在未读取状态。
        refresh()
    }

    private val appsIndexFlow: Flow<Pair<List<InstalledAppUiModel>, Map<String, List<InstalledAppUiModel>>>> =
        runtimeRepo.installedAppsFlow
            .map { apps -> apps to apps.groupBy { it.packageName } }
            .flowOn(computeDispatcher)

    private val computedStateFlow: Flow<CloudListsUiState> = combine(
        runtimeRepo.cloudListsFlow,
        appsIndexFlow,
        policyRepo.prefsFlow,
        selectedTabIndexFlow,
        searchQueryFlow.debouncedSearchQuery(),
        showUninstalledFlow,
        computingFlow,
        runtimeRepo.isCloudListsRefreshingFlow,
        XposedPrefsBridge.frameworkState,
    ) { values ->
        val lists = values[0] as VivoCloudLists?
        @Suppress("UNCHECKED_CAST")
        val (apps, appsByPackage) =
            values[1] as Pair<List<InstalledAppUiModel>, Map<String, List<InstalledAppUiModel>>>
        val prefs = values[2] as io.github.wmdhs12138.millet.core.PrefsSnapshot
        val selectedTabIndex = values[3] as Int
        val query = values[4] as String
        val showUninstalled = values[5] as Boolean
        val computing = values[6] as Boolean
        val refreshing = values[7] as Boolean
        val frameworkState = values[8] as XposedPrefsBridge.XposedFrameworkState

        val currentTab = CloudListTab.entries.getOrElse(selectedTabIndex) { CloudListTab.DOZE }
        val packages = lists?.let { currentTab.packagesOf(it) }.orEmpty()
        val q = query.trim()
        val installedMatches = ArrayList<InstalledAppUiModel>()
        val uninstalledMatches = if (showUninstalled || q.isNotEmpty()) ArrayList<String>() else null
        var uninstalledCount = 0
        var installedPkgCount = 0

        for (pkg in packages) {
            val entries = appsByPackage[pkg]
            if (!entries.isNullOrEmpty()) {
                installedPkgCount++
                for (app in entries) {
                    if (q.isEmpty() ||
                        app.appName.contains(q, ignoreCase = true) ||
                        app.packageName.contains(q, ignoreCase = true) ||
                        app.uid.toString().contains(q)
                    ) {
                        installedMatches.add(app)
                    }
                }
            } else {
                uninstalledCount++
                if (uninstalledMatches != null && (q.isEmpty() || pkg.contains(q, ignoreCase = true))) {
                    uninstalledMatches.add(pkg)
                }
            }
        }
        installedMatches.sortWith(compareBy({ it.appName.lowercase() }, { it.packageName }, { it.uid }))
        uninstalledMatches?.sort()

        CloudListsUiState(
            lists = lists,
            selectedTabIndex = selectedTabIndex,
            searchQuery = query,
            showUninstalled = showUninstalled,
            tabPackageCount = packages.size,
            installedPkgCount = installedPkgCount,
            uninstalledCount = uninstalledCount,
            installedMatches = installedMatches,
            uninstalledMatches = uninstalledMatches.orEmpty(),
            blockCloudDoze = prefs.blockCloudDozeWhitelist,
            blockCloudFrozen = prefs.blockCloudFrozenWhitelist,
            isRefreshing = refreshing,
            isComputing = computing,
            pemScopeMissing = frameworkState.isServiceConnected && !frameworkState.hasPemScope,
        )
    }.flowOn(computeDispatcher)

    val uiState: StateFlow<CloudListsUiState> = combine(
        computedStateFlow,
        searchQueryFlow,
    ) { computed, rawQuery ->
        if (computed.searchQuery == rawQuery) computed else computed.copy(searchQuery = rawQuery)
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = CloudListsUiState(
                lists = runtimeRepo.cloudListsFlow.value,
                blockCloudDoze = policyRepo.prefsFlow.value.blockCloudDozeWhitelist,
                blockCloudFrozen = policyRepo.prefsFlow.value.blockCloudFrozenWhitelist,
                pemScopeMissing = XposedPrefsBridge.frameworkState.value.let {
                    it.isServiceConnected && !it.hasPemScope
                },
            ),
        )

    fun setSelectedTabIndex(index: Int) {
        selectedTabIndexFlow.value = index.coerceIn(0, CloudListTab.entries.lastIndex)
    }

    fun setSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun toggleShowUninstalled() {
        showUninstalledFlow.value = !showUninstalledFlow.value
    }

    fun setShowUninstalled(value: Boolean) {
        showUninstalledFlow.value = value
    }

    fun setCloudDozeEnabled(enabled: Boolean) {
        policyRepo.setBoolean(PrefsKeys.BLOCK_CLOUD_DOZE_WHITELIST, !enabled)
    }

    fun setCloudFrozenEnabled(enabled: Boolean) {
        policyRepo.setBoolean(PrefsKeys.BLOCK_CLOUD_FROZEN_WHITELIST, !enabled)
    }

    fun refresh() {
        if (computingFlow.value) return
        viewModelScope.launch {
            computingFlow.value = true
            try {
                runtimeRepo.refreshCloudLists(force = true, visible = true)
                runtimeRepo.refreshInstalledPackages(force = false, visible = false)
            } finally {
                computingFlow.value = false
            }
        }
    }
}
