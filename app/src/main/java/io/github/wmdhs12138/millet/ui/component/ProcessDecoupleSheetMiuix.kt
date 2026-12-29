package io.github.wmdhs12138.millet.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.wmdhs12138.millet.R
import io.github.wmdhs12138.millet.core.RootHelper
import io.github.wmdhs12138.millet.ui.util.LazySheetMount
import io.github.wmdhs12138.millet.ui.util.PopupBackdropHolder
import io.github.wmdhs12138.millet.ui.util.rememberSheetProgressiveBlur
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

/**
 * 进程解耦名单管理弹层。
 *
 * 页面内只保留摘要入口，进程多选、未运行的手动名单与进程名输入都在这里完成，
 * 避免在应用详情页内堆叠多个同级区块。选择即时落盘，关闭弹层不丢配置。
 */
@Composable
fun ProcessDecoupleSheetMiuix(
    show: Boolean,
    appProcesses: List<RootHelper.ProcessRawEntry>,
    processNames: Set<String>,
    onSetProcessNeverFreeze: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    LazySheetMount(show = show) { onDismissFinished ->
        ProcessDecoupleSheetMounted(
            show = show,
            appProcesses = appProcesses,
            processNames = processNames,
            onSetProcessNeverFreeze = onSetProcessNeverFreeze,
            onDismiss = onDismiss,
            onDismissFinished = onDismissFinished,
        )
    }
}

@Composable
private fun ProcessDecoupleSheetMounted(
    show: Boolean,
    appProcesses: List<RootHelper.ProcessRawEntry>,
    processNames: Set<String>,
    onSetProcessNeverFreeze: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit,
) {
    val backdrop = PopupBackdropHolder.current
    val progressiveBlur = rememberSheetProgressiveBlur(backdrop)
    val dismissState = LocalDismissState.current
    val scrollState = rememberScrollState()
    val runningNames = remember(appProcesses) {
        appProcesses.mapTo(LinkedHashSet()) { it.processName }.toList()
    }
    val runningNameSet = remember(runningNames) { runningNames.toHashSet() }
    val idleNames = remember(processNames, runningNameSet) {
        processNames.filterNot { it in runningNameSet }.sorted()
    }
    GlassBottomSheet(
        backdrop = backdrop,
        show = show,
        title = stringResource(R.string.policy_profile_process_decouple_editor_title),
        defaultWindowInsetsPadding = false,
        insideMargin = DpSize(16.dp, 0.dp),
        progressiveBlur = progressiveBlur,
        scrollOffset = { scrollState.value.toFloat() },
        onDismissRequest = {
            onDismiss()
            dismissState?.invoke()
        },
        onDismissFinished = onDismissFinished,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.navigationBars
                        .union(WindowInsets.captionBar)
                        .only(WindowInsetsSides.Bottom)
                )
                .padding(bottom = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(scrollState)
                    .padding(innerPadding)
            ) {
                Text(
                    text = stringResource(R.string.policy_profile_process_decouple_editor_hint),
                    fontSize = 12.sp,
                    color = colorScheme.onSurfaceVariantSummary
                )
                if (processNames.isEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.policy_profile_process_decouple_empty),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colorScheme.primary
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text(
                    text = stringResource(R.string.policy_profile_process_decouple_current_title),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colorScheme.onSurfaceVariantSummary
                )
                Spacer(Modifier.height(4.dp))
                if (runningNames.isEmpty()) {
                    Text(
                        text = stringResource(R.string.policy_profile_process_decouple_no_running),
                        fontSize = 12.sp,
                        color = colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        runningNames.forEach { processName ->
                            val checked = processName in processNames
                            ProcessDecoupleSelectionRow(
                                processName = processName,
                                checked = checked,
                                onClick = {
                                    onSetProcessNeverFreeze(processName, !checked)
                                },
                            )
                        }
                    }
                }

                if (idleNames.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = stringResource(R.string.policy_profile_process_decouple_not_running_title),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colorScheme.onSurfaceVariantSummary
                    )
                    Spacer(Modifier.height(4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        idleNames.forEach { processName ->
                            ProcessDecoupleSelectionRow(
                                processName = processName,
                                checked = true,
                                onClick = {
                                    onSetProcessNeverFreeze(processName, false)
                                },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
            }

            Spacer(Modifier.height(12.dp))
            TextButton(
                text = stringResource(R.string.policy_profile_process_decouple_done),
                onClick = {
                    onDismiss()
                    dismissState?.invoke()
                },
                colors = ButtonDefaults.textButtonColorsPrimary(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            )
        }
    }
}

@Composable
private fun ProcessDecoupleSelectionRow(
    processName: String,
    checked: Boolean,
    onClick: () -> Unit,
) {
    val checkPainter = rememberSymbolPainter(MiuixIcons.Symbol.Ok)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (checked) colorScheme.primary.copy(alpha = 0.08f) else Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(if (checked) colorScheme.primary else Color.Transparent)
                .then(
                    if (checked) {
                        Modifier
                    } else {
                        Modifier.border(1.5.dp, colorScheme.outline, CircleShape)
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    painter = checkPainter,
                    contentDescription = null,
                    tint = colorScheme.onPrimary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
        Spacer(Modifier.size(10.dp))
        Text(
            text = processName,
            fontSize = 13.sp,
            color = colorScheme.onSurface,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .weight(1f)
                .basicMarquee()
        )
    }
}
