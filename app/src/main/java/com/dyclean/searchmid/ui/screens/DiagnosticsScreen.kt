@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.dyclean.searchmid.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.ui.UiLogCounts
import com.dyclean.searchmid.ui.UiLogItem
import com.dyclean.searchmid.ui.UiLogList
import com.dyclean.searchmid.ui.UiSnapshot
import com.dyclean.searchmid.ui.theme.DyThemeTokens

@Composable
fun DiagnosticsScreen(
    snapshot: UiSnapshot,
    logs: UiLogList,
    logCounts: UiLogCounts,
    selectedFilter: LogLevel?,
    onSelectFilter: (LogLevel?) -> Unit,
    onRefresh: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showClearConfirm by remember { mutableStateOf(false) }

    // 120fps 铁律：使用 derivedStateOf 记忆过滤结果，仅在源列表或筛选器变化时重算
    val filteredLogs by remember(logs, selectedFilter) {
        derivedStateOf {
            if (selectedFilter == null) logs.items
            else logs.items.filter { it.level == selectedFilter }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清空诊断日志") },
            text = { Text("确定要清空本地保存的 ${logCounts.total} 条历史运行日志吗？此操作不可撤销。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearLogs()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("确认清空")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 1. 四联实时汇总摘要卡片（覆盖三引擎遥测）
        item(key = "diag_summary_row", contentType = "summary") {
            val semantic = DyThemeTokens.semantic
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                DiagMetricChip(
                    label = "净化命中",
                    value = snapshot.purifyHits,
                    accent = semantic.success,
                    modifier = Modifier.weight(1f)
                )
                DiagMetricChip(
                    label = "拦预请求",
                    value = snapshot.blockedPrefetches,
                    accent = semantic.info,
                    modifier = Modifier.weight(1f)
                )
                DiagMetricChip(
                    label = "实况保存",
                    value = snapshot.mediaSaveHits,
                    accent = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.weight(1f)
                )
                DiagMetricChip(
                    label = "释放MB",
                    value = snapshot.totalHeapFreedMb,
                    accent = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 2. 最近一次搜索容器切片（若有）
        if (snapshot.lastContainer.isNotBlank()) {
            item(key = "diag_last_container", contentType = "context") {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Radar,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "最近容器：${snapshot.lastContainer}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            if (snapshot.lastOriginalCards.isNotBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "原卡片：${snapshot.lastOriginalCards} → 单卡 758327",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. 快捷操作栏（复制完整报告 / 刷新 / 清空）
        item(key = "diag_actions", contentType = "actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onCopyLogs,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("btn_copy_logs"),
                    contentPadding = PaddingValues(vertical = 10.dp, horizontal = 14.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "复制完整诊断报告",
                        style = MaterialTheme.typography.labelLargeEmphasized
                    )
                }
                FilledTonalIconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("btn_refresh_logs")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新日志"
                    )
                }
                FilledTonalIconButton(
                    onClick = { if (logCounts.total > 0) showClearConfirm = true },
                    enabled = logCounts.total > 0,
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    ),
                    modifier = Modifier.testTag("btn_clear_logs")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "清空日志"
                    )
                }
            }
        }

        // 4. M3 Expressive ToggleButton 形状变形筛选器
        item(key = "diag_filter_bar", contentType = "filters") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MorphFilterToggle(
                    label = "全部 (${logCounts.total})",
                    selected = selectedFilter == null,
                    testTag = "log_filter_all",
                    onClick = { onSelectFilter(null) }
                )
                MorphFilterToggle(
                    label = "命中 (${logCounts.hit})",
                    selected = selectedFilter == LogLevel.HIT,
                    testTag = "log_filter_hit",
                    onClick = { onSelectFilter(LogLevel.HIT) }
                )
                MorphFilterToggle(
                    label = "系统 (${logCounts.info})",
                    selected = selectedFilter == LogLevel.INFO,
                    testTag = "log_filter_info",
                    onClick = { onSelectFilter(LogLevel.INFO) }
                )
                MorphFilterToggle(
                    label = "警告 (${logCounts.warn})",
                    selected = selectedFilter == LogLevel.WARN,
                    testTag = "log_filter_warn",
                    onClick = { onSelectFilter(LogLevel.WARN) }
                )
                MorphFilterToggle(
                    label = "报错 (${logCounts.error})",
                    selected = selectedFilter == LogLevel.ERROR,
                    testTag = "log_filter_error",
                    onClick = { onSelectFilter(LogLevel.ERROR) }
                )
            }
        }

        // 5. 日志列表流或空态
        if (filteredLogs.isEmpty()) {
            item(key = "diag_empty_state", contentType = "empty") {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(MaterialShapes.Ghostish.toShape())
                                .background(MaterialTheme.colorScheme.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.FilterList,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = if (selectedFilter == null) "暂无运行诊断日志" else "该级别下暂无日志",
                            style = MaterialTheme.typography.titleMediumEmphasized,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "打开注入本模块的抖音并进入搜索框或长按评论区图片，这里的实时日志与命中详情就会自动流式呈现。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (selectedFilter != null) {
                            Spacer(modifier = Modifier.height(12.dp))
                            OutlinedButton(onClick = { onSelectFilter(null) }) {
                                Text("查看全部日志")
                            }
                        }
                    }
                }
            }
        } else {
            items(
                items = filteredLogs,
                key = { it.stableKey },
                contentType = { "log_entry" }
            ) { entry ->
                ExpressiveLogCard(entry = entry)
            }
        }
    }
}

@Composable
private fun MorphFilterToggle(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    ToggleButton(
        checked = selected,
        onCheckedChange = { onClick() },
        colors = ToggleButtonDefaults.colors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            checkedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            checkedContentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ),
        modifier = Modifier
            .height(36.dp)
            .testTag(testTag)
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                modifier = Modifier.size(ToggleButtonDefaults.IconSize)
            )
            Spacer(modifier = Modifier.width(ToggleButtonDefaults.IconSpacing))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMediumEmphasized,
            maxLines = 1
        )
    }
}

@Composable
private fun DiagMetricChip(
    label: String,
    value: Int,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value.toString(),
                style = MaterialTheme.typography.headlineSmallEmphasized,
                color = accent
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ExpressiveLogCard(entry: UiLogItem) {
    val semantic = DyThemeTokens.semantic
    val accentColor = when (entry.level) {
        LogLevel.HIT -> semantic.success
        LogLevel.ERROR -> MaterialTheme.colorScheme.error
        LogLevel.WARN -> semantic.warning
        LogLevel.INFO -> semantic.info
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .width(4.dp)
                    .height(36.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(accentColor)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = accentColor.copy(alpha = 0.16f)
                        ) {
                            Text(
                                text = entry.level.label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = accentColor,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                            )
                        }
                        Text(
                            text = entry.tag,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = entry.timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = entry.summary,
                    style = MaterialTheme.typography.bodyMediumEmphasized,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (entry.detail.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest
                    ) {
                        Text(
                            text = entry.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }
    }
}
