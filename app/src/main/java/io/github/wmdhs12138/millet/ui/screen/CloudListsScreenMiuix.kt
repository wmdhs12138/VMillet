package io.github.wmdhs12138.millet.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.wmdhs12138.millet.R
import io.github.wmdhs12138.millet.ui.component.FlatSquircleRowCard
import io.github.wmdhs12138.millet.ui.component.ListLoadingIndicator
import io.github.wmdhs12138.millet.ui.component.StatusTagMiuix
import io.github.wmdhs12138.millet.ui.component.WarningCard
import io.github.wmdhs12138.millet.ui.component.WarningLevel
import io.github.wmdhs12138.millet.ui.component.rememberListRevealAlpha
import io.github.wmdhs12138.millet.ui.component.rememberTransitionSettledListReady
import io.github.wmdhs12138.millet.ui.di.appUiContainer
import io.github.wmdhs12138.millet.ui.theme.isInDarkTheme
import io.github.wmdhs12138.millet.ui.util.BarIconButton
import io.github.wmdhs12138.millet.ui.vm.CloudListTab
import io.github.wmdhs12138.millet.ui.vm.CloudListsUiState
import io.github.wmdhs12138.millet.ui.vm.CloudListsViewModel
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Next
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.theme.MiuixTheme.isDynamicColor
import top.yukonga.miuix.kmp.utils.PressFeedbackType

private val UninstalledRowInsideMargin = PaddingValues(horizontal = 14.dp, vertical = 11.dp)

/** vivo 官方云名单子页面入口。 */
@Composable
fun CloudListsRoute(
    onBack: () -> Unit,
    onOpenAppProfile: (InstalledAppUiModel) -> Unit,
) {
    val context = LocalContext.current
    val container = remember(context) { context.appUiContainer }
    val vm: CloudListsViewModel = viewModel {
        CloudListsViewModel(
            policyRepo = container.policyRepository,
            runtimeRepo = container.runtimeAndAppsRepository,
        )
    }
    val uiState by vm.uiState.collectAsStateWithLifecycle()

    CloudListsContent(
        uiState = uiState,
        onSelectTab = vm::setSelectedTabIndex,
        onSearchQueryChange = vm::setSearchQuery,
        onToggleShowUninstalled = vm::toggleShowUninstalled,
        onRevealUninstalled = { vm.setShowUninstalled(true) },
        onUpdateCloudDozeEnabled = vm::setCloudDozeEnabled,
        onUpdateCloudFrozenEnabled = vm::setCloudFrozenEnabled,
        onRefresh = vm::refresh,
        onBack = onBack,
        onOpenAppProfile = onOpenAppProfile,
    )
}

@Composable
private fun CloudListsContent(
    uiState: CloudListsUiState,
    onSelectTab: (Int) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleShowUninstalled: () -> Unit,
    onRevealUninstalled: () -> Unit,
    onUpdateCloudDozeEnabled: (Boolean) -> Unit,
    onUpdateCloudFrozenEnabled: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    onOpenAppProfile: (InstalledAppUiModel) -> Unit,
) {
    val isDark = isInDarkTheme()
    val blockedBg = if (isDynamicColor) {
        colorScheme.tertiaryContainer
    } else if (isDark) {
        Color(0xFF3E2F1B)
    } else {
        Color(0xFFFFF0DB)
    }
    val blockedFg = if (isDynamicColor) {
        colorScheme.onTertiaryContainer
    } else if (isDark) {
        Color(0xFFF5B041)
    } else {
        Color(0xFFB45309)
    }
    val nextIconPainter = rememberSymbolPainter(MiuixIcons.Symbol.Next)

    val lists = uiState.lists
    val selectedTabIndex = uiState.selectedTabIndex
    val searchQuery = uiState.searchQuery
    val showUninstalled = uiState.showUninstalled
    val currentTab = CloudListTab.entries.getOrElse(selectedTabIndex) { CloudListTab.DOZE }
    val installedMatches = uiState.installedMatches
    val uninstalledMatches = uiState.uninstalledMatches
    val blockCloudDoze = uiState.blockCloudDoze
    val blockCloudFrozen = uiState.blockCloudFrozen
    val isRefreshing = uiState.isRefreshing || uiState.isComputing
    val listReady = rememberTransitionSettledListReady()
    val listAlpha = rememberListRevealAlpha(listReady)

    val cloudTabTitles = CloudListTab.entries.map { stringResource(it.titleRes) }
    val density = LocalDensity.current
    val compactTabDensity = remember(density) {
        // 四个完整中文标签（含「强冻/解冻」）要放进等宽分段轨道，按 68% 字号显示。
        Density(density.density, density.fontScale * 0.68f)
    }

    PolicySubPageScaffold(
        title = stringResource(R.string.main_official_cloud_whitelist),
        onBack = onBack,
        bottomContent = if (lists != null) {
            { tabBackdrop, underBar ->
                CompositionLocalProvider(LocalDensity provides compactTabDensity) {
                    GlassSegmentedTabRow(
                        tabs = cloudTabTitles,
                        selectedIndex = selectedTabIndex,
                        onSelect = onSelectTab,
                        backdrop = tabBackdrop,
                        surfaceAlpha = if (underBar) 1f else 0f,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp)
                            .padding(top = 6.dp, bottom = 12.dp),
                    )
                }
            }
        } else {
            null
        },
        actions = {
            BarIconButton(
                icon = MiuixIcons.Symbol.Refresh,
                contentDescription = stringResource(R.string.main_cloud_cd_refresh),
                onClick = onRefresh,
                enabled = !isRefreshing,
            )
        }
    ) {
        if (lists == null) {
            item(key = "cloud_unavailable") {
                WarningCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                    message = stringResource(R.string.main_cloud_not_loaded_warning),
                    level = WarningLevel.Notice
                )
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                    onClick = onRefresh,
                    showIndication = true,
                    pressFeedbackType = PressFeedbackType.Sink
                ) {
                    BasicComponent(
                        title = stringResource(if (isRefreshing) R.string.main_cloud_reading else R.string.main_cloud_tap_reread),
                        summary = stringResource(R.string.main_cloud_source_note)
                    )
                }
                SmallTitle(text = stringResource(R.string.main_cloud_block_control))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    SwitchPreference(
                        title = stringResource(R.string.main_cloud_enable_doze),
                        summary = if (blockCloudDoze) {
                            stringResource(R.string.main_cloud_doze_blocked_short)
                        } else {
                            stringResource(R.string.main_cloud_doze_allowed_short)
                        },
                        checked = !blockCloudDoze,
                        onCheckedChange = onUpdateCloudDozeEnabled
                    )
                    SwitchPreference(
                        title = stringResource(R.string.main_cloud_enable_frozen),
                        summary = if (blockCloudFrozen) {
                            stringResource(R.string.main_cloud_frozen_blocked_short)
                        } else {
                            stringResource(R.string.main_cloud_frozen_allowed_short)
                        },
                        checked = !blockCloudFrozen,
                        onCheckedChange = onUpdateCloudFrozenEnabled
                    )
                }
            }
            return@PolicySubPageScaffold
        }

        // 1. 顶部说明与搜索
        item(key = "cloud_header") {
            WarningCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp),
                message = stringResource(
                    if (uiState.pemScopeMissing) R.string.main_cloud_pem_scope_missing
                    else R.string.main_cloud_header_note
                ),
                level = WarningLevel.Notice
            )
            MiuixCapsuleSearchBar(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                placeholder = stringResource(R.string.main_cloud_search_placeholder)
            )
            Spacer(Modifier.height(12.dp))
        }

        // 2. 当前名单摘要、总开关与未安装切换
        item(key = "cloud_tab_meta") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(currentTab.titleRes),
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        when (currentTab) {
                            CloudListTab.DOZE -> StatusTagMiuix(
                                label = stringResource(if (blockCloudDoze) R.string.main_cloud_blocked else R.string.main_cloud_enabled),
                                backgroundColor = if (blockCloudDoze) {
                                    blockedBg
                                } else {
                                    colorScheme.primary.copy(alpha = 0.14f)
                                },
                                contentColor = if (blockCloudDoze) blockedFg else colorScheme.primary,
                                fontSize = 10.sp
                            )

                            CloudListTab.FREEZE -> StatusTagMiuix(
                                label = stringResource(if (blockCloudFrozen) R.string.main_cloud_blocked else R.string.main_cloud_enabled),
                                backgroundColor = if (blockCloudFrozen) {
                                    blockedBg
                                } else {
                                    colorScheme.primary.copy(alpha = 0.14f)
                                },
                                contentColor = if (blockCloudFrozen) blockedFg else colorScheme.primary,
                                fontSize = 10.sp
                            )

                            CloudListTab.BG -> StatusTagMiuix(
                                label = stringResource(R.string.main_cloud_readonly),
                                backgroundColor = Color.Transparent,
                                contentColor = colorScheme.onSurfaceVariantSummary,
                                borderColor = colorScheme.outline,
                                fontSize = 10.sp
                            )

                            CloudListTab.FORCE -> StatusTagMiuix(
                                label = stringResource(R.string.main_cloud_readonly),
                                backgroundColor = Color.Transparent,
                                contentColor = colorScheme.onSurfaceVariantSummary,
                                borderColor = colorScheme.outline,
                                fontSize = 10.sp
                            )
                        }
                        StatusTagMiuix(
                            label = stringResource(R.string.main_cloud_installed_of_total, uiState.installedPkgCount, uiState.tabPackageCount),
                            backgroundColor = colorScheme.secondaryContainerVariant,
                            contentColor = colorScheme.onSecondaryContainerVariant,
                            fontSize = 13.sp
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(currentTab.descriptionRes),
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = colorScheme.onSurfaceVariantSummary
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                when (currentTab) {
                    CloudListTab.DOZE -> SwitchPreference(
                        title = stringResource(R.string.main_cloud_enable_doze),
                        summary = if (blockCloudDoze) {
                            stringResource(R.string.main_cloud_doze_blocked)
                        } else {
                            stringResource(R.string.main_cloud_doze_allowed)
                        },
                        checked = !blockCloudDoze,
                        onCheckedChange = onUpdateCloudDozeEnabled
                    )

                    CloudListTab.FREEZE -> SwitchPreference(
                        title = stringResource(R.string.main_cloud_enable_frozen),
                        summary = if (blockCloudFrozen) {
                            stringResource(R.string.main_cloud_frozen_blocked)
                        } else {
                            stringResource(R.string.main_cloud_frozen_allowed)
                        },
                        checked = !blockCloudFrozen,
                        onCheckedChange = onUpdateCloudFrozenEnabled
                    )

                    CloudListTab.BG -> BasicComponent(
                        title = stringResource(R.string.main_cloud_force_view_only),
                        summary = stringResource(R.string.main_cloud_bg_view_only_summary)
                    )

                    CloudListTab.FORCE -> BasicComponent(
                        title = stringResource(R.string.main_cloud_force_view_only),
                        summary = stringResource(R.string.main_cloud_force_view_only_summary)
                    )
                }
            }

            if (uiState.uninstalledCount > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PickerChip(
                        text = stringResource(R.string.main_cloud_show_uninstalled, uiState.uninstalledCount),
                        selected = showUninstalled,
                        onClick = onToggleShowUninstalled
                    )
                }
            }
        }

        // 3. 本机已安装应用
        item(key = "cloud_installed_title") {
            SmallTitle(text = stringResource(R.string.main_cloud_installed_header, installedMatches.size))
        }
        if (!listReady || uiState.isComputing) {
            item(key = "cloud_loading", contentType = "loading") {
                ListLoadingIndicator(
                    label = if (uiState.isComputing) stringResource(R.string.main_cloud_organizing) else null,
                )
            }
        } else if (installedMatches.isEmpty()) {
            item(key = "cloud_installed_empty") {
                val canRevealUninstalled = !showUninstalled && uiState.uninstalledCount > 0
                val canResetSearch = searchQuery.isNotBlank()
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 10.dp),
                    onClick = {
                        when {
                            canRevealUninstalled -> onRevealUninstalled()
                            canResetSearch -> onSearchQueryChange("")
                        }
                    },
                    showIndication = canRevealUninstalled || canResetSearch,
                    pressFeedbackType = if (canRevealUninstalled || canResetSearch) {
                        PressFeedbackType.Sink
                    } else {
                        PressFeedbackType.None
                    }
                ) {
                    BasicComponent(
                        title = when {
                            canRevealUninstalled -> stringResource(R.string.main_cloud_empty_no_installed_match)
                            canResetSearch -> stringResource(R.string.main_cloud_empty_no_match)
                            uiState.tabPackageCount == 0 -> stringResource(R.string.main_cloud_empty_list)
                            else -> stringResource(R.string.main_cloud_empty_none_installed)
                        },
                        summary = when {
                            canRevealUninstalled -> pluralStringResource(
                                R.plurals.main_cloud_empty_reveal_hint,
                                uiState.uninstalledCount,
                                uiState.uninstalledCount,
                            )
                            canResetSearch -> stringResource(R.string.main_cloud_tap_clear_search)
                            uiState.tabPackageCount == 0 -> stringResource(R.string.main_cloud_empty_list_summary)
                            else -> stringResource(R.string.main_cloud_empty_show_uninstalled_hint)
                        }
                    )
                }
            }
        } else {
            items(
                items = installedMatches,
                key = { "cloud:${currentTab.name}:${it.packageName}:${it.uid}" },
                contentType = { if (it.hasAnyConfig) "cloud_installed_configured" else "cloud_installed_plain" },
            ) { app ->
                CloudInstalledRowCard(
                    app = app,
                    nextIconPainter = nextIconPainter,
                    alphaProvider = { listAlpha.value },
                    onClick = { onOpenAppProfile(app) },
                )
            }
        }

        // 4. 未安装包的原始云端包名（可选展开）
        if (listReady && !uiState.isComputing && showUninstalled && uninstalledMatches.isNotEmpty()) {
            item(key = "cloud_uninstalled_title") {
                SmallTitle(text = stringResource(R.string.main_cloud_uninstalled_header, uninstalledMatches.size))
            }
            items(
                items = uninstalledMatches,
                key = { "cloud_raw:${currentTab.name}:$it" },
                contentType = { "cloud_uninstalled_card" },
            ) { pkg ->
                CloudUninstalledRowCard(pkg = pkg)
            }
        }
    }
}

@Composable
private fun CloudInstalledRowCard(
    app: InstalledAppUiModel,
    nextIconPainter: Painter,
    alphaProvider: () -> Float,
    onClick: () -> Unit,
) {
    PolicyAppRowCard(
        app = app,
        subtitle = if (app.isDualApp) "${app.packageName} · UID ${app.uid}" else app.packageName,
        onClick = onClick,
        modifier = Modifier.graphicsLayer { alpha = alphaProvider() },
        trailing = {
            if (app.hasAnyConfig) {
                StatusTagMiuix(
                    label = stringResource(R.string.main_configured),
                    backgroundColor = colorScheme.primary,
                    contentColor = colorScheme.onPrimary,
                    fontSize = 9.sp
                )
                Spacer(Modifier.width(8.dp))
            }
            Icon(
                painter = nextIconPainter,
                contentDescription = null,
                tint = colorScheme.onSurfaceVariantActions,
                modifier = Modifier
                    .padding(end = 6.dp)
                    .size(16.dp)
            )
        }
    )
}

@Composable
private fun CloudUninstalledRowCard(pkg: String) {
    FlatSquircleRowCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 8.dp),
        insideMargin = UninstalledRowInsideMargin,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = pkg,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            StatusTagMiuix(
                label = stringResource(R.string.main_cloud_uninstalled),
                backgroundColor = Color.Transparent,
                contentColor = colorScheme.onSurfaceVariantSummary,
                borderColor = colorScheme.outline,
                fontSize = 9.sp
            )
        }
    }
}
