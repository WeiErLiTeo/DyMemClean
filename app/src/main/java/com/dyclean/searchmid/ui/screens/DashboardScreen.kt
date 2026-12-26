@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.dyclean.searchmid.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BurstMode
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.WaterDrop
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.dyclean.searchmid.root.RootTelemetrySnapshot
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dyclean.searchmid.ui.UiConfig
import com.dyclean.searchmid.ui.UiSnapshot
import com.dyclean.searchmid.ui.components.BentoInteractiveCard
import com.dyclean.searchmid.ui.components.ExpressiveAnimatedNumber
import com.dyclean.searchmid.ui.components.ExpressiveMorphBadge
import com.dyclean.searchmid.ui.components.ExpressiveSectionHeader
import com.dyclean.searchmid.ui.components.ExpressiveSwitch
import com.dyclean.searchmid.ui.theme.AppIcons
import com.dyclean.searchmid.ui.theme.DyThemeTokens

@Composable
fun DashboardScreen(
    config: UiConfig,
    snapshot: UiSnapshot,
    rootTelemetry: RootTelemetrySnapshot = RootTelemetrySnapshot(),
    isRootBusy: Boolean = false,
    isSyncing: Boolean,
    onToggleMaster: (Boolean) -> Unit,
    onToggleCommentSave: (Boolean) -> Unit,
    onToggleLeakGuard: (Boolean) -> Unit,
    onToggleRootAssist: (Boolean) -> Unit = {},
    onRootDeepTrim: () -> Unit = {},
    onRootFixBridge: () -> Unit = {},
    onRootRestartDouyin: () -> Unit = {},
    onOpenModulesSearch: () -> Unit,
    onOpenModulesLive: () -> Unit,
    onOpenModulesLeakGuard: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = DyThemeTokens.semantic
    val anyEngineEnabled = config.masterEnabled || config.commentSaveEnabled || config.leakGuardEnabled

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Hero 表现力中枢卡片
        item(key = "dash_hero", contentType = "hero") {
            DashboardHeroCard(
                snapshot = snapshot,
                isSyncing = isSyncing,
                anyEngineEnabled = anyEngineEnabled
            )
        }

        // 2. 主要功能 Bento 开关卡片
        item(key = "dash_controls_header", contentType = "header") {
            val activeCount = listOf(
                config.masterEnabled,
                config.commentSaveEnabled,
                config.leakGuardEnabled
            ).count { it }
            ExpressiveSectionHeader(
                title = "主要功能",
                badge = if (activeCount > 0) "$activeCount / 3 运行中" else "全部关闭"
            )
        }

        item(key = "dash_dual_master", contentType = "dual_master") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                DualEngineControlCard(
                    title = "搜索页净化",
                    subtitle = if (config.masterEnabled) {
                        "${config.enabledSearchNodeCount}/7 节点启用"
                    } else {
                        "已关闭"
                    },
                    checked = config.masterEnabled,
                    icon = AppIcons.ShieldClean,
                    accentColor = MaterialTheme.colorScheme.primary,
                    activeContainer = MaterialTheme.colorScheme.primaryContainer,
                    activeContent = MaterialTheme.colorScheme.onPrimaryContainer,
                    testTag = "dash_switch_search_master",
                    onCheckedChange = onToggleMaster,
                    onDetailClick = onOpenModulesSearch,
                    modifier = Modifier.weight(1f)
                )
                DualEngineControlCard(
                    title = "实况与原图",
                    subtitle = if (config.commentSaveEnabled) {
                        buildString {
                            if (config.commentShowLiveBtn) append("实况")
                            if (config.commentShowLiveBtn && config.commentShowVideoBtn) append(" · ")
                            if (config.commentShowVideoBtn) append("视频")
                            if (!config.commentShowLiveBtn && !config.commentShowVideoBtn) append("仅长按面板")
                        }
                    } else {
                        "已关闭"
                    },
                    checked = config.commentSaveEnabled,
                    icon = AppIcons.LivePhotoMark,
                    accentColor = MaterialTheme.colorScheme.secondary,
                    activeContainer = MaterialTheme.colorScheme.secondaryContainer,
                    activeContent = MaterialTheme.colorScheme.onSecondaryContainer,
                    testTag = "dash_switch_comment_save",
                    onCheckedChange = onToggleCommentSave,
                    onDetailClick = onOpenModulesLive,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 第 3 大引擎主控形变开关卡片：内存优化
        item(key = "dash_leak_guard_master", contentType = "wide_master") {
            LeakGuardMasterControlCard(
                config = config,
                onCheckedChange = onToggleLeakGuard,
                onDetailClick = onOpenModulesLeakGuard
            )
        }

        // 3. Java 堆水位实时监控卡片
        item(key = "dash_heap_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "内存占用",
                badge = if (snapshot.javaHeapMaxMb > 0) "${snapshot.javaHeapUsedMb}/${snapshot.javaHeapMaxMb} MB" else "等待数据"
            )
        }

        item(key = "dash_heap_monitor", contentType = "heap_monitor") {
            JavaHeapMonitorCard(
                config = config,
                snapshot = snapshot
            )
        }

        // 3.5 Root 辅助清理卡片（v6.8.0）
        item(key = "dash_root_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "Root 辅助清理",
                badge = when {
                    !rootTelemetry.checked -> "检测中"
                    rootTelemetry.rootGranted -> "Root 已授权"
                    else -> "未授权"
                }
            )
        }

        item(key = "dash_root_card", contentType = "root_assist") {
            RootAssistControlCard(
                enabled = config.rootAssistEnabled,
                telemetry = rootTelemetry,
                isBusy = isRootBusy,
                onToggleEnabled = onToggleRootAssist,
                onDeepTrim = onRootDeepTrim,
                onFixBridge = onRootFixBridge,
                onRestartDouyin = onRootRestartDouyin
            )
        }

        // 4. Bento 2x2 统计网格
        item(key = "dash_stats_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "拦截与合成数据",
                badge = if (snapshot.isConnected) "实时同步" else "等待连接"
            )
        }

        item(key = "dash_bento_grid_row1", contentType = "bento_row") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BentoMetricCard(
                    label = "搜索净化命中",
                    value = snapshot.purifyHits,
                    caption = "已裁剪中间页推荐",
                    icon = Icons.Rounded.Verified,
                    accentColor = semantic.success,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    decoShape = MaterialShapes.SoftBurst.toShape(),
                    modifier = Modifier.weight(1f)
                )
                BentoMetricCard(
                    label = "拦截后台预取",
                    value = snapshot.blockedPrefetches,
                    caption = "拦截后台热词预加载",
                    icon = Icons.Rounded.Bolt,
                    accentColor = semantic.info,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    decoShape = MaterialShapes.Flower.toShape(),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        item(key = "dash_bento_grid_row2", contentType = "bento_row") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                BentoMetricCard(
                    label = "实况与原图保存",
                    value = snapshot.mediaSaveHits,
                    caption = "评论区无水印合辑",
                    icon = Icons.Rounded.PhotoLibrary,
                    accentColor = MaterialTheme.colorScheme.tertiary,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    decoShape = MaterialShapes.Clover4Leaf.toShape(),
                    modifier = Modifier.weight(1f)
                )
                BentoMetricCard(
                    label = "捕获异常报错",
                    value = snapshot.errorCount,
                    caption = if (snapshot.errorCount == 0) "宿主零崩溃运行" else "请前往日志查看",
                    icon = Icons.Rounded.ErrorOutline,
                    accentColor = if (snapshot.errorCount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    containerColor = if (snapshot.errorCount > 0) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                    decoShape = MaterialShapes.Gem.toShape(),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 5. 最近命中上下文与实况图标诊断切片
        if (snapshot.lastContainer.isNotBlank() || snapshot.commentIconDebugInfo.isNotBlank()) {
            item(key = "dash_context_header", contentType = "header") {
                ExpressiveSectionHeader(title = "最近一次上下文快照")
            }
            item(key = "dash_context_card", contentType = "context") {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (snapshot.lastContainer.isNotBlank()) {
                            ContextDetailBlock(
                                icon = Icons.Rounded.Radar,
                                title = "搜索容器 · ${snapshot.lastContainer}",
                                detail = if (snapshot.lastOriginalCards.isNotBlank()) {
                                    "原始下发卡片：${snapshot.lastOriginalCards} → 已净化仅留 758327"
                                } else {
                                    "已接入单卡历史净化流水线"
                                },
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (snapshot.commentIconDebugInfo.isNotBlank()) {
                            ContextDetailBlock(
                                icon = Icons.Rounded.BurstMode,
                                title = "评论长按面板实测规格",
                                detail = snapshot.commentIconDebugInfo,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardHeroCard(
    snapshot: UiSnapshot,
    isSyncing: Boolean,
    anyEngineEnabled: Boolean
) {
    val semantic = DyThemeTokens.semantic
    val badgeBg: Color
    val badgeFg: Color
    val headlineText: String
    val statusBadgeText: String

    when {
        !anyEngineEnabled -> {
            badgeBg = MaterialTheme.colorScheme.surfaceContainerHighest
            badgeFg = MaterialTheme.colorScheme.onSurfaceVariant
            headlineText = "所有功能已关闭"
            statusBadgeText = "已休眠"
        }
        snapshot.errorCount > 0 && !snapshot.isConnected -> {
            badgeBg = MaterialTheme.colorScheme.errorContainer
            badgeFg = MaterialTheme.colorScheme.onErrorContainer
            headlineText = "检测到运行异常"
            statusBadgeText = "需排查"
        }
        snapshot.isConnected -> {
            badgeBg = MaterialTheme.colorScheme.primaryContainer
            badgeFg = MaterialTheme.colorScheme.onPrimaryContainer
            headlineText = "模块已生效"
            statusBadgeText = "${snapshot.hookedNodeCount}/${snapshot.totalNodeCount} 节点就绪"
        }
        else -> {
            badgeBg = MaterialTheme.colorScheme.secondaryContainer
            badgeFg = MaterialTheme.colorScheme.onSecondaryContainer
            headlineText = "等待抖音宿主上报"
            statusBadgeText = "待连接"
        }
    }

    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            width = 1.dp,
            color = if (snapshot.isConnected && anyEngineEnabled) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ExpressiveMorphBadge(
                    isActive = anyEngineEnabled,
                    isConnected = snapshot.isConnected,
                    containerColor = badgeBg,
                    contentColor = badgeFg,
                    icon = if (snapshot.isConnected) Icons.Rounded.AutoAwesome else Icons.Rounded.Hub,
                    size = 60.dp,
                    rotateWhenActive = anyEngineEnabled
                )
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = headlineText,
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (snapshot.isConnected) {
                        Text(
                            text = "抖音 ${snapshot.hostVersionName.ifBlank { "未知" }} (${snapshot.hostVersionCode}) · ${snapshot.resolveSource.ifBlank { "已定位" }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = semantic.successContainer
                            ) {
                                Text(
                                    text = statusBadgeText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = semantic.onSuccessContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                            if (snapshot.lastHeartbeatFormatted.isNotBlank()) {
                                Text(
                                    text = "同步于 ${snapshot.lastHeartbeatFormatted}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        Text(
                            text = "LSPosed / LSPatch 双环境自适应 · 三合一免多挂",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                AnimatedVisibility(
                    visible = isSyncing,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    LoadingIndicator(
                        modifier = Modifier.size(34.dp),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            AnimatedVisibility(
                visible = isSyncing || (anyEngineEnabled && !snapshot.isConnected),
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearWavyProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = if (isSyncing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                    )
                    Text(
                        text = if (isSyncing) {
                            "正在同步最新状态..."
                        } else {
                            "待机侦听中：打开抖音切页、点击搜索或长按评论图片后即刻回传"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AnimatedVisibility(
                visible = !snapshot.isConnected,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "三合一启用指南（亦可在抖音「设置 → 通用设置」内直达）",
                                style = MaterialTheme.typography.labelMediumEmphasized,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = "1. 在 LSPosed / LSPatch / FPA 中为「抖音」勾选 DySearchClean",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "2. 彻底结束抖音进程并重新冷启动",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "3. 点一次搜索框、评论图片或进出详情页，点击右下角刷新查看数据",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DualEngineControlCard(
    title: String,
    subtitle: String,
    checked: Boolean,
    icon: ImageVector,
    accentColor: Color,
    activeContainer: Color,
    activeContent: Color,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit,
    onDetailClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val container = if (checked) activeContainer else MaterialTheme.colorScheme.surfaceContainerLow
    val content = if (checked) activeContent else MaterialTheme.colorScheme.onSurface

    BentoInteractiveCard(
        onClick = { onCheckedChange(!checked) },
        containerColor = container,
        contentColor = content,
        shape = if (checked) MaterialTheme.shapes.largeIncreased else MaterialTheme.shapes.medium,
        border = if (checked) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = if (checked) MaterialShapes.Cookie6Sided.toShape() else CircleShape,
                    color = if (checked) accentColor.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (checked) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                ExpressiveSwitch(
                    checked = checked,
                    onCheckedChange = onCheckedChange
                )
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (checked) content.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Surface(
                onClick = onDetailClick,
                shape = CircleShape,
                color = if (checked) content.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Text(
                    text = "细项配置 →",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (checked) content else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * 第 3 大引擎主控形变卡片：内存优化
 */
@Composable
private fun LeakGuardMasterControlCard(
    config: UiConfig,
    onCheckedChange: (Boolean) -> Unit,
    onDetailClick: () -> Unit
) {
    val checked = config.leakGuardEnabled
    val container = if (checked) {
        MaterialTheme.colorScheme.tertiaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val content = if (checked) {
        MaterialTheme.colorScheme.onTertiaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val accent = MaterialTheme.colorScheme.tertiary

    val statusText = if (checked) {
        val stackPart = if (config.trimStackEnabled) "限深 ${config.maxNestedStackDepth} 层" else "不裁栈"
        val trimPart = if (config.heapAutoTrimEnabled) {
            "${config.heapWarnThresholdMb}/${config.heapCriticalThresholdMb}M 自动清理"
        } else {
            "手动清理"
        }
        val miniPart = if (config.blockMiniAppPreload) "断小程序预热" else "放行预热"
        "$miniPart · $stackPart · $trimPart"
    } else {
        "内存优化已关闭"
    }

    BentoInteractiveCard(
        onClick = { onCheckedChange(!checked) },
        containerColor = container,
        contentColor = content,
        shape = if (checked) MaterialTheme.shapes.largeIncreased else MaterialTheme.shapes.medium,
        border = if (checked) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("dash_switch_leak_guard")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = if (checked) MaterialShapes.Cookie7Sided.toShape() else CircleShape,
                color = if (checked) accent.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = if (checked) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "内存优化",
                    style = MaterialTheme.typography.titleMediumEmphasized,
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (checked) content.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    onClick = onDetailClick,
                    shape = CircleShape,
                    color = if (checked) content.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        text = "内存设置 →",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (checked) content else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            ExpressiveSwitch(
                checked = checked,
                onCheckedChange = onCheckedChange
            )
        }
    }
}

/**
 * Java 堆水位实时监控卡片：LinearWavyProgressIndicator + 安全/警戒/高压动态变色 + 4 格遥测
 */
@Composable
private fun JavaHeapMonitorCard(
    config: UiConfig,
    snapshot: UiSnapshot
) {
    val semantic = DyThemeTokens.semantic
    val usedMb = snapshot.javaHeapUsedMb.coerceAtLeast(0)
    val maxMb = snapshot.javaHeapMaxMb.coerceAtLeast(0)
    val hasHeapData = maxMb > 0

    val targetFraction = if (hasHeapData) {
        (usedMb.toFloat() / maxMb.toFloat()).coerceIn(0.02f, 1f)
    } else {
        0f
    }
    val animatedFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "heap_wave_fraction"
    )

    val isCritical = hasHeapData && usedMb >= config.heapCriticalThresholdMb
    val isWarn = hasHeapData && !isCritical && usedMb >= config.heapWarnThresholdMb

    val statusColor by animateColorAsState(
        targetValue = when {
            !hasHeapData -> MaterialTheme.colorScheme.onSurfaceVariant
            isCritical -> MaterialTheme.colorScheme.error
            isWarn -> semantic.warning
            else -> semantic.success
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "heap_status_color"
    )
    val statusBadgeBg = when {
        !hasHeapData -> MaterialTheme.colorScheme.surfaceContainerHighest
        isCritical -> MaterialTheme.colorScheme.errorContainer
        isWarn -> semantic.warningContainer
        else -> semantic.successContainer
    }
    val statusLabel = when {
        !hasHeapData -> "等待数据"
        isCritical -> "内存偏高"
        isWarn -> "接近上限"
        else -> "正常"
    }

    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (isCritical) MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        )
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
                        text = "Java 内存占用",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "轻度清理 ${config.heapWarnThresholdMb} MB · 深度清理 ${config.heapCriticalThresholdMb} MB",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = statusBadgeBg
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = statusColor,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = if (hasHeapData) usedMb.toString() else "--",
                        style = MaterialTheme.typography.displaySmallEmphasized,
                        color = statusColor
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (hasHeapData) "/ $maxMb MB" else "MB（等待宿主切页上报）",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                }
                if (hasHeapData) {
                    val pct = ((usedMb * 100f) / maxMb).toInt().coerceIn(0, 100)
                    Text(
                        text = "$pct%",
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        color = statusColor
                    )
                }
            }

            // M3 Expressive 确定进度波浪指示器
            LinearWavyProgressIndicator(
                progress = { animatedFraction },
                modifier = Modifier.fillMaxWidth(),
                color = statusColor,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )

            // 4 格实时护卫遥测指标
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HeapTelemetryMiniChip(
                    icon = Icons.Rounded.Layers,
                    label = "页面层数",
                    value = "${snapshot.nestedStackDepth}/${config.maxNestedStackDepth}",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
                HeapTelemetryMiniChip(
                    icon = Icons.Rounded.RocketLaunch,
                    label = "拦小程序",
                    value = "${snapshot.miniAppPreloadsBlocked}次",
                    tint = semantic.info,
                    modifier = Modifier.weight(1f)
                )
                HeapTelemetryMiniChip(
                    icon = Icons.Rounded.CleaningServices,
                    label = "裁剪页数",
                    value = "${snapshot.activitiesTrimmed}页",
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.weight(1f)
                )
                HeapTelemetryMiniChip(
                    icon = Icons.Rounded.WaterDrop,
                    label = "已释放",
                    value = "${snapshot.totalHeapFreedMb}M",
                    tint = semantic.success,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HeapTelemetryMiniChip(
                    icon = Icons.Rounded.RocketLaunch,
                    label = "拦截后台任务",
                    value = "${snapshot.perfTasksBlocked}次",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.weight(1f)
                )
                HeapTelemetryMiniChip(
                    icon = Icons.Rounded.CleaningServices,
                    label = "已清理视图",
                    value = "${snapshot.viewsStripped}个",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun HeapTelemetryMiniChip(
    icon: ImageVector,
    label: String,
    value: String,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelLargeEmphasized,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun BentoMetricCard(
    label: String,
    value: Int,
    caption: String,
    icon: ImageVector,
    accentColor: Color,
    containerColor: Color,
    decoShape: Shape,
    modifier: Modifier = Modifier
) {
    BentoInteractiveCard(
        containerColor = containerColor,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(44.dp)
                    .clip(decoShape)
                    .background(accentColor.copy(alpha = 0.13f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 48.dp)
                )
                ExpressiveAnimatedNumber(
                    value = value,
                    color = accentColor
                )
                Text(
                    text = caption,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ContextDetailBlock(
    icon: ImageVector,
    title: String,
    detail: String,
    tint: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top
    ) {
        Surface(
            shape = CircleShape,
            color = tint.copy(alpha = 0.14f),
            modifier = Modifier.size(32.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun RootAssistControlCard(
    enabled: Boolean,
    telemetry: RootTelemetrySnapshot,
    isBusy: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onDeepTrim: () -> Unit,
    onFixBridge: () -> Unit,
    onRestartDouyin: () -> Unit
) {
    val semantic = DyThemeTokens.semantic
    BentoInteractiveCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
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
                        text = "切后台自动清理",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = if (telemetry.rootGranted) {
                            "内核 ${telemetry.kernelVersion.ifBlank { "Linux" }} · 仅在本应用内调用 Root，不干扰抖音"
                        } else if (telemetry.checked) {
                            "未检测到 Root 授权，请在 Magisk / KernelSU 放行 DySearchClean"
                        } else {
                            "正在检测 Root 权限与内存信息..."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                ExpressiveSwitch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled
                )
            }

            if (telemetry.rootGranted) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (telemetry.douyinPid > 0) {
                            Text(
                                text = "抖音主进程 PID ${telemetry.douyinPid} · 真实 PSS ${telemetry.pssMb} MB",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = semantic.success
                            )
                            Text(
                                text = "物理脏页 ${telemetry.privateDirtyMb} MB · ZRAM ${telemetry.swapPssMb} MB · Java ${telemetry.javaHeapMb} MB · Native ${telemetry.nativeHeapMb} MB",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "视图 Views ${telemetry.viewsCount} · 页面 Activities ${telemetry.activitiesCount} · 后台子进程 ${telemetry.auxProcessCount} 个 (${telemetry.auxProcessPssMb} MB)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = "抖音当前未运行（打开抖音后下拉刷新即可查看内存信息）",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (telemetry.lastActionSummary.isNotBlank()) {
                            Text(
                                text = "最近执行：${telemetry.lastActionSummary}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilledTonalButton(
                    onClick = onDeepTrim,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1.3f)
                ) {
                    Text(
                        text = if (isBusy) "执行中..." else "立即清理内存",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = onFixBridge,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "放行桥接",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = onRestartDouyin,
                    enabled = !isBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "重启抖音",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
