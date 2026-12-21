@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package com.dyclean.searchmid.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BurstMode
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PhotoSizeSelectLarge
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.SlowMotionVideo
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.HookNodeState
import com.dyclean.searchmid.model.ModuleConfig
import com.dyclean.searchmid.ui.UiConfig
import com.dyclean.searchmid.ui.UiHookNodeItem
import com.dyclean.searchmid.ui.UiHookNodeList
import com.dyclean.searchmid.ui.UiSnapshot
import com.dyclean.searchmid.ui.components.ConnectedSegmentOption
import com.dyclean.searchmid.ui.components.ExpressiveConnectedSegmentedGroup
import com.dyclean.searchmid.ui.components.ExpressiveSectionHeader
import com.dyclean.searchmid.ui.components.ExpressiveSegmentedSwitchItem
import com.dyclean.searchmid.ui.components.ExpressiveSwitch
import com.dyclean.searchmid.ui.theme.AppIcons
import com.dyclean.searchmid.ui.theme.DyThemeTokens
import kotlin.math.roundToInt

enum class ModulesSubTab {
    SEARCH_CLEAN,
    COMMENT_LIVE,
    LEAK_GUARD
}

@Composable
fun ModulesScreen(
    config: UiConfig,
    snapshot: UiSnapshot,
    coreNodes: UiHookNodeList,
    fallbackNodes: UiHookNodeList,
    activeSubTab: ModulesSubTab,
    onSelectSubTab: (ModulesSubTab) -> Unit,
    onToggleNode: (HookNodeId, Boolean) -> Unit,
    onScheduleRescan: () -> Unit,
    onApplySearchPreset: (Boolean) -> Unit,
    onUpdateConfig: ((ModuleConfig) -> ModuleConfig) -> Unit,
    onResetCommentIconTuning: () -> Unit,
    onSetHeapThresholds: (Int, Int) -> Unit,
    onResetLeakGuardDefaults: () -> Unit,
    modifier: Modifier = Modifier
) {
    val subTabOptions = remember {
        listOf(
            ConnectedSegmentOption(
                value = ModulesSubTab.SEARCH_CLEAN,
                label = "搜索净化",
                icon = AppIcons.ShieldClean,
                testTag = "seg_tab_search_clean"
            ),
            ConnectedSegmentOption(
                value = ModulesSubTab.COMMENT_LIVE,
                label = "实况保存",
                icon = AppIcons.LivePhotoMark,
                testTag = "seg_tab_comment_live"
            ),
            ConnectedSegmentOption(
                value = ModulesSubTab.LEAK_GUARD,
                label = "内存护卫",
                icon = Icons.Rounded.Memory,
                testTag = "seg_tab_leak_guard"
            )
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        // 顶部 3 栏 Expressive 物理挤压 ConnectedButtonGroup 切换器
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            ExpressiveConnectedSegmentedGroup(
                options = subTabOptions,
                selectedValue = activeSubTab,
                onSelect = onSelectSubTab,
                compact = true
            )
        }

        val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
        AnimatedContent(
            targetState = activeSubTab,
            transitionSpec = {
                fadeIn(effectsSpec) togetherWith fadeOut(effectsSpec)
            },
            modifier = Modifier.weight(1f),
            label = "modules_subtab_content"
        ) { tab ->
            when (tab) {
                ModulesSubTab.SEARCH_CLEAN -> SearchCleanModulesList(
                    config = config,
                    snapshot = snapshot,
                    coreNodes = coreNodes,
                    fallbackNodes = fallbackNodes,
                    onToggleNode = onToggleNode,
                    onScheduleRescan = onScheduleRescan,
                    onApplySearchPreset = onApplySearchPreset
                )
                ModulesSubTab.COMMENT_LIVE -> CommentLiveModulesList(
                    config = config,
                    snapshot = snapshot,
                    onUpdateConfig = onUpdateConfig,
                    onResetCommentIconTuning = onResetCommentIconTuning
                )
                ModulesSubTab.LEAK_GUARD -> LeakGuardModulesList(
                    config = config,
                    snapshot = snapshot,
                    onUpdateConfig = onUpdateConfig,
                    onSetHeapThresholds = onSetHeapThresholds,
                    onResetLeakGuardDefaults = onResetLeakGuardDefaults
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 1. 搜索净化模块（7 节点 + SplitButton 重扫）
// ---------------------------------------------------------------------------
@Composable
private fun SearchCleanModulesList(
    config: UiConfig,
    snapshot: UiSnapshot,
    coreNodes: UiHookNodeList,
    fallbackNodes: UiHookNodeList,
    onToggleNode: (HookNodeId, Boolean) -> Unit,
    onScheduleRescan: () -> Unit,
    onApplySearchPreset: (Boolean) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        item(key = "search_rescan_banner", contentType = "banner") {
            SearchRescanSplitCard(
                config = config,
                snapshot = snapshot,
                onScheduleRescan = onScheduleRescan,
                onApplySearchPreset = onApplySearchPreset
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        item(key = "core_nodes_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "核心挂载点",
                badge = "${coreNodes.items.count { it.enabled }} / ${coreNodes.items.size} 开启"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        itemsIndexed(
            items = coreNodes.items,
            key = { _, item -> "core_${item.nodeId.key}" },
            contentType = { _, _ -> "hook_node" }
        ) { index, item ->
            HookSegmentedNodeRow(
                index = index,
                count = coreNodes.items.size,
                item = item,
                masterEnabled = config.masterEnabled,
                onToggle = { onToggleNode(item.nodeId, it) }
            )
        }

        item(key = "fallback_nodes_header", contentType = "header") {
            Spacer(modifier = Modifier.height(14.dp))
            ExpressiveSectionHeader(
                title = "兜底与防偷跑节点",
                badge = "${fallbackNodes.items.count { it.enabled }} / ${fallbackNodes.items.size} 开启"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        itemsIndexed(
            items = fallbackNodes.items,
            key = { _, item -> "fallback_${item.nodeId.key}" },
            contentType = { _, _ -> "hook_node" }
        ) { index, item ->
            HookSegmentedNodeRow(
                index = index,
                count = fallbackNodes.items.size,
                item = item,
                masterEnabled = config.masterEnabled,
                onToggle = { onToggleNode(item.nodeId, it) }
            )
        }
    }
}

@Composable
private fun SearchRescanSplitCard(
    config: UiConfig,
    snapshot: UiSnapshot,
    onScheduleRescan: () -> Unit,
    onApplySearchPreset: (Boolean) -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val arrowRotation by animateFloatAsState(
        targetValue = if (menuExpanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "split_arrow_rot"
    )

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Hook 挂载状态 · ${snapshot.hookedNodeCount} / ${snapshot.totalNodeCount}",
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = when {
                            !config.masterEnabled -> "搜索净化总开关已暂停，下方子项暂不注入"
                            snapshot.resolveSource.isNotBlank() -> "当前特征定位：${snapshot.resolveSource}"
                            else -> "抖音升级后若遇节点未定位，可点击下方按钮标记重扫特征"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth()) {
                SplitButtonLayout(
                    leadingButton = {
                        SplitButtonDefaults.LeadingButton(
                            onClick = onScheduleRescan,
                            modifier = Modifier.testTag("btn_rescan_features")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(SplitButtonDefaults.LeadingIconSize)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "下次启动重扫特征",
                                style = MaterialTheme.typography.labelLargeEmphasized
                            )
                        }
                    },
                    trailingButton = {
                        SplitButtonDefaults.TrailingButton(
                            checked = menuExpanded,
                            onCheckedChange = { menuExpanded = it },
                            modifier = Modifier
                                .semantics { contentDescription = "展开节点快捷预设" }
                                .testTag("btn_rescan_menu")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = null,
                                modifier = Modifier
                                    .size(SplitButtonDefaults.TrailingIconSize)
                                    .graphicsLayer { rotationZ = arrowRotation }
                            )
                        }
                    }
                )

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("立即标记 DexKit 重扫") },
                        leadingIcon = { Icon(Icons.Rounded.Radar, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onScheduleRescan()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("一键开启全部 7 项节点") },
                        leadingIcon = { Icon(Icons.Rounded.CheckCircle, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onApplySearchPreset(true)
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("仅保留核心 4 项精简模式") },
                        leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onApplySearchPreset(false)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun HookSegmentedNodeRow(
    index: Int,
    count: Int,
    item: UiHookNodeItem,
    masterEnabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    val semantic = DyThemeTokens.semantic
    val badgeColor: Color
    val badgeBg: Color
    when (item.state) {
        HookNodeState.HOOKED -> {
            badgeColor = semantic.success
            badgeBg = semantic.successContainer
        }
        HookNodeState.NOT_FOUND -> {
            badgeColor = semantic.warning
            badgeBg = semantic.warningContainer
        }
        HookNodeState.ERROR -> {
            badgeColor = MaterialTheme.colorScheme.error
            badgeBg = MaterialTheme.colorScheme.errorContainer
        }
        HookNodeState.DISABLED, HookNodeState.PENDING -> {
            badgeColor = MaterialTheme.colorScheme.onSurfaceVariant
            badgeBg = MaterialTheme.colorScheme.surfaceContainerHighest
        }
    }

    SegmentedListItem(
        onClick = { if (masterEnabled) onToggle(!item.enabled) },
        shapes = ListItemDefaults.segmentedShapes(index = index, count = count),
        colors = ListItemDefaults.segmentedColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.65f)
        ),
        enabled = masterEnabled,
        trailingContent = {
            ExpressiveSwitch(
                checked = item.enabled,
                onCheckedChange = onToggle,
                enabled = masterEnabled,
                testTag = "hook_switch_${item.nodeId.key}"
            )
        },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = item.nodeId.plainDesc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLowest
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "位置：${item.symbol}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (item.note.isNotBlank()) {
                            Text(
                                text = item.note,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = item.nodeId.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f, fill = false)
            )
            Surface(
                shape = CircleShape,
                color = badgeBg
            ) {
                Text(
                    text = item.state.label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = badgeColor,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 2. 评论区实况保存模块（含实时对齐模拟预览条 + Expressive 滑块）
// ---------------------------------------------------------------------------
@Composable
private fun CommentLiveModulesList(
    config: UiConfig,
    snapshot: UiSnapshot,
    onUpdateConfig: ((ModuleConfig) -> ModuleConfig) -> Unit,
    onResetCommentIconTuning: () -> Unit
) {
    var localSizeDp by remember(config.commentIconSizeDp) {
        mutableFloatStateOf(config.commentIconSizeDp.toFloat())
    }
    var localOffsetDp by remember(config.commentIconOffsetDp) {
        mutableFloatStateOf(config.commentIconOffsetDp.toFloat())
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        item(key = "live_switches_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "评论区无水印原图与实况合成",
                badge = if (config.commentSaveEnabled) "已启用" else "已关闭"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "live_sw_master", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 0,
                count = 3,
                title = "启用评论区保存增强",
                subtitle = "长按评论区静态图、Live 实况图或评论视频时注入无水印合成保存面板",
                checked = config.commentSaveEnabled,
                leadingIcon = Icons.Rounded.PhotoLibrary,
                leadingTint = MaterialTheme.colorScheme.primary,
                testTag = "switch_comment_save_enabled",
                onCheckedChange = { v -> onUpdateConfig { it.copy(commentSaveEnabled = v) } }
            )
        }

        item(key = "live_sw_live_btn", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 1,
                count = 3,
                title = "显示「保存实况」快捷按钮",
                subtitle = "将评论 Live 动图的图片帧与视频轨合成为系统相册可识别 MotionPhoto",
                checked = config.commentShowLiveBtn,
                enabled = config.commentSaveEnabled,
                leadingIcon = Icons.Rounded.SlowMotionVideo,
                leadingTint = MaterialTheme.colorScheme.secondary,
                testTag = "switch_comment_show_live",
                onCheckedChange = { v -> onUpdateConfig { it.copy(commentShowLiveBtn = v) } }
            )
        }

        item(key = "live_sw_video_btn", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 2,
                count = 3,
                title = "显示「保存视频」快捷按钮",
                subtitle = "单独提取评论区实况视频流保存为无水印 MP4 文件",
                checked = config.commentShowVideoBtn,
                enabled = config.commentSaveEnabled,
                leadingIcon = Icons.Rounded.Movie,
                leadingTint = MaterialTheme.colorScheme.tertiary,
                testTag = "switch_comment_show_video",
                onCheckedChange = { v -> onUpdateConfig { it.copy(commentShowVideoBtn = v) } }
            )
        }

        item(key = "live_preview_header", contentType = "header") {
            Spacer(modifier = Modifier.height(14.dp))
            ExpressiveSectionHeader(
                title = "长按面板图标对齐调校与实时预览",
                badge = "固定槽宽防左偏"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "live_alignment_preview", contentType = "preview_card") {
            CommentIconAlignmentPreviewCard(
                iconSizeDp = localSizeDp.roundToInt(),
                iconOffsetDp = localOffsetDp.roundToInt(),
                showLiveBtn = config.commentShowLiveBtn,
                showVideoBtn = config.commentShowVideoBtn,
                enabled = config.commentSaveEnabled
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        item(key = "live_sliders_card", contentType = "sliders") {
            CommentIconTuningCard(
                sizeDp = localSizeDp,
                offsetDp = localOffsetDp,
                enabled = config.commentSaveEnabled,
                onSizeChange = { localSizeDp = it },
                onSizeCommit = {
                    val v = localSizeDp.roundToInt().coerceIn(0, 50)
                    onUpdateConfig { it.copy(commentIconSizeDp = v) }
                },
                onOffsetChange = { localOffsetDp = it },
                onOffsetCommit = {
                    val v = localOffsetDp.roundToInt().coerceIn(-30, 30)
                    onUpdateConfig { it.copy(commentIconOffsetDp = v) }
                },
                onResetSize = {
                    localSizeDp = 0f
                    onUpdateConfig { it.copy(commentIconSizeDp = 0) }
                },
                onResetOffset = {
                    localOffsetDp = 0f
                    onUpdateConfig { it.copy(commentIconOffsetDp = 0) }
                },
                onResetBoth = {
                    localSizeDp = 0f
                    localOffsetDp = 0f
                    onResetCommentIconTuning()
                }
            )
            Spacer(modifier = Modifier.height(10.dp))
        }

        item(key = "live_debug_info", contentType = "debug_info") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.BurstMode,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "宿主实测图标布局调试信息",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest
                    ) {
                        Text(
                            text = snapshot.commentIconDebugInfo.ifBlank {
                                "暂无实测规格数据：请先在抖音评论区长按一次图片，SavePanel 注入时会自动回传原生槽宽与实际边距。"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (snapshot.commentIconDebugInfo.isNotBlank()) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CommentIconAlignmentPreviewCard(
    iconSizeDp: Int,
    iconOffsetDp: Int,
    showLiveBtn: Boolean,
    showVideoBtn: Boolean,
    enabled: Boolean
) {
    val density = LocalDensity.current
    val effectivePreviewDp = if (iconSizeDp == 0) 21f else iconSizeDp.toFloat().coerceIn(10f, 38f)
    val scaleFactor = effectivePreviewDp / 21f
    val offsetPx = with(density) { iconOffsetDp.dp.toPx() }
    val animOffsetPx by animateFloatAsState(
        targetValue = offsetPx,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "preview_offset"
    )
    val animScale by animateFloatAsState(
        targetValue = scaleFactor,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "preview_scale"
    )

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "抖音长按面板实时对齐模拟",
                    style = MaterialTheme.typography.labelLargeEmphasized,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "尺寸 ${if (iconSizeDp == 0) "自动" else "${iconSizeDp}dp"} · 偏移 ${
                            when {
                                iconOffsetDp > 0 -> "+${iconOffsetDp}dp"
                                iconOffsetDp < 0 -> "${iconOffsetDp}dp"
                                else -> "0dp"
                            }
                        }",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }

            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    MockDouyinSheetRow(
                        label = "转发评论（原生基准行）",
                        icon = AppIcons.DouyinShareMock,
                        iconTint = MaterialTheme.colorScheme.onSurface,
                        isReference = true,
                        scale = 1f,
                        offsetPx = 0f,
                        enabled = true
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    MockDouyinSheetRow(
                        label = if (showLiveBtn) "保存实况图片（无水印）" else "保存无水印原图",
                        icon = if (showLiveBtn) AppIcons.LivePhotoMark else AppIcons.SaveDownloadMark,
                        iconTint = MaterialTheme.colorScheme.primary,
                        isReference = false,
                        scale = animScale,
                        offsetPx = animOffsetPx,
                        enabled = enabled
                    )
                    if (showVideoBtn) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                        MockDouyinSheetRow(
                            label = "保存实况视频（MP4）",
                            icon = Icons.Rounded.SlowMotionVideo,
                            iconTint = MaterialTheme.colorScheme.secondary,
                            isReference = false,
                            scale = animScale,
                            offsetPx = animOffsetPx,
                            enabled = enabled
                        )
                    }
                }
            }

            Text(
                text = "固定容器槽宽：图标在槽内独立缩放与平移，右侧文字起点与原生行保持像素级垂直对齐。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun MockDouyinSheetRow(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    isReference: Boolean,
    scale: Float,
    offsetPx: Float,
    enabled: Boolean
) {
    val effectiveAlpha = if (enabled) 1f else 0.4f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 11.dp)
            .graphicsLayer { alpha = effectiveAlpha },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(width = 38.dp, height = 28.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(
                    if (isReference) Color.Transparent
                    else MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier
                    .size(21.dp)
                    .graphicsLayer {
                        translationX = offsetPx
                        scaleX = scale
                        scaleY = scale
                    }
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (isReference) FontWeight.Normal else FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        if (!isReference) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    text = "注入",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                )
            }
        }
    }
}

@Composable
private fun CommentIconTuningCard(
    sizeDp: Float,
    offsetDp: Float,
    enabled: Boolean,
    onSizeChange: (Float) -> Unit,
    onSizeCommit: () -> Unit,
    onOffsetChange: (Float) -> Unit,
    onOffsetCommit: () -> Unit,
    onResetSize: () -> Unit,
    onResetOffset: () -> Unit,
    onResetBoth: () -> Unit
) {
    val sizeInteraction = remember { MutableInteractionSource() }
    val offsetInteraction = remember { MutableInteractionSource() }
    val sizeSliderState = rememberSliderState(
        value = sizeDp,
        trackRange = 0f..50f
    )
    val offsetSliderState = rememberSliderState(
        value = offsetDp,
        trackRange = -30f..30f
    )

    LaunchedEffect(sizeDp) {
        if (sizeSliderState.value != sizeDp) {
            sizeSliderState.value = sizeDp
        }
    }
    LaunchedEffect(offsetDp) {
        if (offsetSliderState.value != offsetDp) {
            offsetSliderState.value = offsetDp
        }
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PhotoSizeSelectLarge,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "图标大小",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    val sInt = sizeDp.roundToInt()
                    Text(
                        text = if (sInt == 0) "自动（量取原生）" else "${sInt} dp",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = onResetSize,
                        enabled = enabled && sInt != 0,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("自动", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Slider(
                    state = sizeSliderState,
                    onValueChange = { v ->
                        sizeSliderState.value = v
                        onSizeChange(v)
                    },
                    onValueChangeFinished = onSizeCommit,
                    enabled = enabled,
                    interactionSource = sizeInteraction,
                    thumb = {
                        SliderDefaults.Thumb(
                            interactionSource = sizeInteraction,
                            enabled = enabled
                        )
                    },
                    track = { sliderState ->
                        SliderDefaults.Track(
                            sliderState = sliderState,
                            enabled = enabled
                        )
                    },
                    modifier = Modifier.testTag("slider_comment_icon_size")
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "水平微调偏移",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    val oInt = offsetDp.roundToInt()
                    Text(
                        text = when {
                            oInt == 0 -> "0 dp（居中）"
                            oInt > 0 -> "+${oInt} dp（右移）"
                            else -> "${oInt} dp（左移）"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = onResetOffset,
                        enabled = enabled && oInt != 0,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(30.dp)
                    ) {
                        Text("归零", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Slider(
                    state = offsetSliderState,
                    onValueChange = { v ->
                        offsetSliderState.value = v
                        onOffsetChange(v)
                    },
                    onValueChangeFinished = onOffsetCommit,
                    enabled = enabled,
                    interactionSource = offsetInteraction,
                    thumb = {
                        SliderDefaults.Thumb(
                            interactionSource = offsetInteraction,
                            enabled = enabled
                        )
                    },
                    track = { sliderState ->
                        SliderDefaults.CenteredTrack(
                            sliderState = sliderState,
                            enabled = enabled
                        )
                    },
                    modifier = Modifier.testTag("slider_comment_icon_offset")
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                FilledTonalButton(
                    onClick = onResetBoth,
                    enabled = enabled && (sizeDp.roundToInt() != 0 || offsetDp.roundToInt() != 0),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("全部恢复原生默认", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 3. 防套娃内存护卫（LeakGuard）模块：分段开关组 + 栈深度 + 双水位联动滑块
// ---------------------------------------------------------------------------
@Composable
private fun LeakGuardModulesList(
    config: UiConfig,
    snapshot: UiSnapshot,
    onUpdateConfig: ((ModuleConfig) -> ModuleConfig) -> Unit,
    onSetHeapThresholds: (Int, Int) -> Unit,
    onResetLeakGuardDefaults: () -> Unit
) {
    val stackDepthOptions = remember {
        (2..5).map { depth ->
            ConnectedSegmentOption(
                value = depth,
                label = "${depth}层",
                testTag = "leak_depth_$depth"
            )
        }
    }

    var localWarnMb by remember(config.heapWarnThresholdMb) {
        mutableFloatStateOf(config.heapWarnThresholdMb.toFloat())
    }
    var localCriticalMb by remember(config.heapCriticalThresholdMb) {
        mutableFloatStateOf(config.heapCriticalThresholdMb.toFloat())
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        item(key = "leak_switches_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "防套娃内存护卫策略",
                badge = if (config.leakGuardEnabled) "护卫运行中" else "已休眠"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "leak_sw_master", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 0,
                count = 4,
                title = "启用防套娃内存护卫",
                subtitle = "主进程低开销守护：拦截小程序预热、自动回收多层套娃栈与超水位放水",
                checked = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.Memory,
                leadingTint = MaterialTheme.colorScheme.primary,
                testTag = "switch_leak_guard_enabled",
                onCheckedChange = { v -> onUpdateConfig { it.copy(leakGuardEnabled = v) } }
            )
        }

        item(key = "leak_sw_miniapp", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 1,
                count = 4,
                title = "掐断 :miniappX 后台偷跑预热",
                subtitle = "拦截后台无感预加载小程序进程任务，不影响用户主动点击打开小程序",
                checked = config.blockMiniAppPreload,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.RocketLaunch,
                leadingTint = MaterialTheme.colorScheme.secondary,
                testTag = "switch_block_miniapp_preload",
                onCheckedChange = { v -> onUpdateConfig { it.copy(blockMiniAppPreload = v) } }
            )
        }

        item(key = "leak_sw_trim_stack", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 2,
                count = 4,
                title = "搜索 / 详情套娃栈自动裁剪",
                subtitle = "限制搜索结果、视频详情与图文流无限套娃深栈，绝不误杀首页与设置页",
                checked = config.trimStackEnabled,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.Layers,
                leadingTint = MaterialTheme.colorScheme.tertiary,
                testTag = "switch_trim_stack_enabled",
                onCheckedChange = { v -> onUpdateConfig { it.copy(trimStackEnabled = v) } }
            )
        }

        item(key = "leak_sw_heap_auto", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 3,
                count = 4,
                title = "Java 堆水位自动放水阀",
                subtitle = "到达警戒或高压水位时自动清理全通道图片/View 缓存并归还 Native 物理页",
                checked = config.heapAutoTrimEnabled,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.WaterDrop,
                leadingTint = MaterialTheme.colorScheme.primary,
                testTag = "switch_heap_auto_trim",
                onCheckedChange = { v -> onUpdateConfig { it.copy(heapAutoTrimEnabled = v) } }
            )
        }

        // 极致性能瘦身（PerfTurbo v2.2.0）
        item(key = "perf_turbo_header", contentType = "header") {
            Spacer(modifier = Modifier.height(14.dp))
            ExpressiveSectionHeader(
                title = "极致性能瘦身（PerfTurbo）",
                badge = "拦 ${snapshot.perfTasksBlocked} · 剥离 ${snapshot.viewsStripped}"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "perf_sw_strip_views", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 0,
                count = 4,
                title = "僵尸页 View 树剥离 & 退后台深度放水",
                subtitle = "二级页销毁后主动拆解离屏 View/Drawable/RecyclerView 并于退后台归还 Native 堆",
                checked = config.stripDestroyedViews,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.CleaningServices,
                leadingTint = MaterialTheme.colorScheme.primary,
                testTag = "switch_strip_destroyed_views",
                onCheckedChange = { v -> onUpdateConfig { it.copy(stripDestroyedViews = v) } }
            )
        }

        item(key = "perf_sw_telemetry", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 1,
                count = 4,
                title = "屏蔽遥测监控 & 静音 ALog 写盘",
                subtitle = "拦截 Raphael/Scalpel/Runnable/CPU 监控并静音低级原生日志（保登录与设备ID）",
                checked = config.disableTelemetryMonitors,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.Memory,
                leadingTint = MaterialTheme.colorScheme.secondary,
                testTag = "switch_disable_telemetry",
                onCheckedChange = { v -> onUpdateConfig { it.copy(disableTelemetryMonitors = v) } }
            )
        }

        item(key = "perf_sw_pitaya", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 2,
                count = 4,
                title = "禁用 Pitaya 端智能 & 冷启重预载",
                subtitle = "阻止后台加载端智能 AI 引擎、冷启偷载 33MB 特效库及多闪跨端预载",
                checked = config.disablePitayaAndHeavyPreload,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.RocketLaunch,
                leadingTint = MaterialTheme.colorScheme.tertiary,
                testTag = "switch_disable_pitaya",
                onCheckedChange = { v -> onUpdateConfig { it.copy(disablePitayaAndHeavyPreload = v) } }
            )
        }

        item(key = "perf_sw_ad_lucky", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 3,
                count = 4,
                title = "拦截开屏/信息流广告预载与金币促活",
                subtitle = "掐断后台开屏广告下载、广告 Lynx 预热与 LuckyDog 金币常驻轮询任务",
                checked = config.disableAdAndLuckyPreload,
                enabled = config.leakGuardEnabled,
                leadingIcon = Icons.Rounded.Layers,
                leadingTint = MaterialTheme.colorScheme.primary,
                testTag = "switch_disable_ad_lucky",
                onCheckedChange = { v -> onUpdateConfig { it.copy(disableAdAndLuckyPreload = v) } }
            )
        }

        // 套娃最大保留层数（2~5 层物理挤压选择组）
        item(key = "leak_depth_header", contentType = "header") {
            Spacer(modifier = Modifier.height(14.dp))
            ExpressiveSectionHeader(
                title = "套娃栈保留深度",
                badge = "最多 ${config.maxNestedStackDepth} 层"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "leak_depth_card", contentType = "connected_card") {
            val depthEnabled = config.leakGuardEnabled && config.trimStackEnabled
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.CleaningServices,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "最大套娃保留层数",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "建议 3 层",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    ExpressiveConnectedSegmentedGroup(
                        options = stackDepthOptions,
                        selectedValue = config.maxNestedStackDepth,
                        onSelect = { depth ->
                            onUpdateConfig { it.copy(maxNestedStackDepth = depth) }
                        },
                        enabled = depthEnabled,
                        compact = true
                    )
                    Text(
                        text = "连续点击视频→搜索→详情超过 ${config.maxNestedStackDepth} 层时，自动 finish() 最早且不在前台的旧套娃页释放 View 树。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        }

        // Java 堆放水阈值双滑块（联动保证 critical >= warn + 40）
        item(key = "leak_threshold_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "Java 堆水位自动放水阈值",
                badge = "高压 ≥ 警戒 + 40MB"
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "leak_threshold_card", contentType = "sliders") {
            val thresholdEnabled = config.leakGuardEnabled && config.heapAutoTrimEnabled
            HeapThresholdTuningCard(
                warnMb = localWarnMb,
                criticalMb = localCriticalMb,
                enabled = thresholdEnabled,
                onWarnChange = { raw ->
                    val w = ((raw / 5f).roundToInt() * 5).coerceIn(240, 560)
                    localWarnMb = w.toFloat()
                    if (localCriticalMb < w + 40f) {
                        localCriticalMb = (w + 40).coerceAtMost(680).toFloat()
                    }
                },
                onCriticalChange = { raw ->
                    val c = ((raw / 5f).roundToInt() * 5).coerceIn(320, 680)
                    if (c - 40 < localWarnMb) {
                        val adjustedWarn = (c - 40).coerceIn(240, 560)
                        localWarnMb = adjustedWarn.toFloat()
                        localCriticalMb = maxOf(c, adjustedWarn + 40).coerceIn(320, 680).toFloat()
                    } else {
                        localCriticalMb = c.toFloat()
                    }
                },
                onCommit = {
                    val w = ((localWarnMb / 5f).roundToInt() * 5).coerceIn(240, 560)
                    val c = ((localCriticalMb / 5f).roundToInt() * 5).coerceIn(320, 680)
                    onSetHeapThresholds(w, c)
                },
                onResetDefaults = {
                    localWarnMb = 360f
                    localCriticalMb = 480f
                    onResetLeakGuardDefaults()
                }
            )
            Spacer(modifier = Modifier.height(12.dp))
        }

        // 护卫运行遥测汇总卡
        item(key = "leak_telemetry_summary", contentType = "debug_info") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Speed,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "宿主运行遥测详情（含手动放水入口说明）",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLowest
                    ) {
                        val heapStr = if (snapshot.javaHeapMaxMb > 0) {
                            "${snapshot.javaHeapUsedMb} / ${snapshot.javaHeapMaxMb} MB"
                        } else {
                            "暂未上报"
                        }
                        Text(
                            text = "Java 堆：$heapStr · 当前套娃栈：${snapshot.nestedStackDepth} 层\n" +
                                "拦预热：${snapshot.miniAppPreloadsBlocked} 次 · 裁剪旧页：${snapshot.activitiesTrimmed} 页\n" +
                                "放水次数：${snapshot.heapTrimCount} 次 · 最近释放：${snapshot.lastHeapFreedMb} MB · 累计释放：${snapshot.totalHeapFreedMb} MB",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                        )
                    }
                    Text(
                        text = "提示：如需在抖音进程内立刻执行手动清缓存放水，可前往抖音「设置 → 通用设置 → DySearchClean → 当前内存水位」点击「立即放水」。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun HeapThresholdTuningCard(
    warnMb: Float,
    criticalMb: Float,
    enabled: Boolean,
    onWarnChange: (Float) -> Unit,
    onCriticalChange: (Float) -> Unit,
    onCommit: () -> Unit,
    onResetDefaults: () -> Unit
) {
    val semantic = DyThemeTokens.semantic
    val warnInt = warnMb.roundToInt()
    val criticalInt = criticalMb.roundToInt()

    val warnInteraction = remember { MutableInteractionSource() }
    val criticalInteraction = remember { MutableInteractionSource() }

    val warnState = rememberSliderState(
        value = warnMb,
        trackRange = 240f..560f
    )
    val criticalState = rememberSliderState(
        value = criticalMb,
        trackRange = 320f..680f
    )

    LaunchedEffect(warnMb) {
        if (warnState.value != warnMb) {
            warnState.value = warnMb
        }
    }
    LaunchedEffect(criticalMb) {
        if (criticalState.value != criticalMb) {
            criticalState.value = criticalMb
        }
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 视觉比例条：展示健康区 / 警戒区 / 高压区分布
            val minTotal = 240f
            val maxTotal = 680f
            val span = maxTotal - minTotal
            val safeWeight = ((warnMb - minTotal) / span).coerceIn(0.05f, 0.85f)
            val warnWeight = ((criticalMb - warnMb) / span).coerceIn(0.08f, 0.85f)
            val critWeight = ((maxTotal - criticalMb) / span).coerceIn(0.05f, 0.85f)

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(CircleShape)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(safeWeight)
                            .height(10.dp)
                            .background(semantic.success.copy(alpha = if (enabled) 0.85f else 0.35f))
                    )
                    Box(
                        modifier = Modifier
                            .weight(warnWeight)
                            .height(10.dp)
                            .background(semantic.warning.copy(alpha = if (enabled) 0.9f else 0.35f))
                    )
                    Box(
                        modifier = Modifier
                            .weight(critWeight)
                            .height(10.dp)
                            .background(MaterialTheme.colorScheme.error.copy(alpha = if (enabled) 0.88f else 0.35f))
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "安全 < ${warnInt}M",
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.success
                    )
                    Text(
                        text = "警戒 ${warnInt}~${criticalInt}M",
                        style = MaterialTheme.typography.labelSmall,
                        color = semantic.warning
                    )
                    Text(
                        text = "高压 ≥ ${criticalInt}M",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            // 滑块 1：警戒放水线 (240..560 MB)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = semantic.warning,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "警戒放水线（240~560 MB）",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "$warnInt MB",
                        style = MaterialTheme.typography.labelLargeEmphasized,
                        color = semantic.warning
                    )
                }
                Text(
                    text = "达此线清理 Fresco 位图缓存并温和通知系统回收（冷却 ≥ 15s）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    state = warnState,
                    onValueChange = { v ->
                        warnState.value = v
                        onWarnChange(v)
                    },
                    onValueChangeFinished = onCommit,
                    enabled = enabled,
                    interactionSource = warnInteraction,
                    thumb = {
                        SliderDefaults.Thumb(
                            interactionSource = warnInteraction,
                            enabled = enabled
                        )
                    },
                    track = { sliderState ->
                        SliderDefaults.Track(
                            sliderState = sliderState,
                            enabled = enabled
                        )
                    },
                    modifier = Modifier.testTag("slider_heap_warn")
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

            // 滑块 2：高压强裁线 (320..680 MB)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WaterDrop,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "高压放水线（320~680 MB）",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "$criticalInt MB",
                        style = MaterialTheme.typography.labelLargeEmphasized,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    text = "达此线全清内存缓存、高强度 TrimMemory 并额外回收最老 1 层套娃页",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    state = criticalState,
                    onValueChange = { v ->
                        criticalState.value = v
                        onCriticalChange(v)
                    },
                    onValueChangeFinished = onCommit,
                    enabled = enabled,
                    interactionSource = criticalInteraction,
                    thumb = {
                        SliderDefaults.Thumb(
                            interactionSource = criticalInteraction,
                            enabled = enabled
                        )
                    },
                    track = { sliderState ->
                        SliderDefaults.Track(
                            sliderState = sliderState,
                            enabled = enabled
                        )
                    },
                    modifier = Modifier.testTag("slider_heap_critical")
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                FilledTonalButton(
                    onClick = onResetDefaults,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("btn_reset_leak_guard")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("恢复默认护卫阈值", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
