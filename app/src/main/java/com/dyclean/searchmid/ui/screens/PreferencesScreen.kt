@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.dyclean.searchmid.ui.screens

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.material.icons.rounded.Animation
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dyclean.searchmid.BuildConfig
import com.dyclean.searchmid.model.DarkThemeMode
import com.dyclean.searchmid.model.FloatingMode
import com.dyclean.searchmid.model.ModuleConfig
import com.dyclean.searchmid.model.ThemePalette
import com.dyclean.searchmid.ui.UiConfig
import com.dyclean.searchmid.ui.components.BentoInteractiveCard
import com.dyclean.searchmid.ui.components.ConnectedSegmentOption
import com.dyclean.searchmid.ui.components.ExpressiveConnectedSegmentedGroup
import com.dyclean.searchmid.ui.components.ExpressiveSectionHeader
import com.dyclean.searchmid.ui.components.ExpressiveSegmentedSwitchItem
import com.dyclean.searchmid.ui.theme.DyThemeTokens
import com.dyclean.searchmid.ui.theme.paletteSwatch

@Composable
fun PreferencesScreen(
    config: UiConfig,
    onUpdateConfig: ((ModuleConfig) -> ModuleConfig) -> Unit,
    onSelectPalette: (ThemePalette) -> Unit,
    onSelectDarkMode: (DarkThemeMode) -> Unit,
    onSelectFloatingMode: (FloatingMode) -> Unit,
    onResetAllDefaults: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = DyThemeTokens.semantic.isDark
    val supportsDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    var showResetConfirm by remember { mutableStateOf(false) }

    val darkModeOptions = remember {
        listOf(
            ConnectedSegmentOption(DarkThemeMode.SYSTEM, "系统", Icons.Rounded.Contrast, "dark_mode_system"),
            ConnectedSegmentOption(DarkThemeMode.LIGHT, "浅色", Icons.Rounded.LightMode, "dark_mode_light"),
            ConnectedSegmentOption(DarkThemeMode.DARK, "深色", Icons.Rounded.DarkMode, "dark_mode_dark"),
            ConnectedSegmentOption(DarkThemeMode.AMOLED, "纯黑", null, "dark_mode_amoled")
        )
    }

    val floatingOptions = remember {
        listOf(
            ConnectedSegmentOption(FloatingMode.OFF, "关闭", null, "floating_mode_off"),
            ConnectedSegmentOption(FloatingMode.SEARCH_ONLY, "仅搜索页", null, "floating_mode_search_only"),
            ConnectedSegmentOption(FloatingMode.ALWAYS, "抖音常驻", null, "floating_mode_always")
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("恢复默认配置") },
            text = { Text("将重置搜索净化、评论实况保存与外观主题为初始默认状态，是否继续？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirm = false
                        onResetAllDefaults()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("确认恢复")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text("取消")
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        // 1. Expressive 主题调色板预览网格
        item(key = "pref_palette_header", contentType = "header") {
            ExpressiveSectionHeader(
                title = "Expressive 主题调色板",
                badge = if (config.useDynamicColor && supportsDynamicColor) "动态取色优先" else config.themePalette.label
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "pref_palette_grid", contentType = "palette_grid") {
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
                    AnimatedVisibility(visible = config.useDynamicColor && supportsDynamicColor) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "当前已开启壁纸动态取色，点击下方色盘将切换为对应自定义调色板",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }

                    val palettes = ThemePalette.entries
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PaletteSwatchCard(
                            palette = palettes[0],
                            selected = !config.useDynamicColor && config.themePalette == palettes[0],
                            isDark = isDark,
                            onClick = {
                                if (config.useDynamicColor) {
                                    onUpdateConfig { it.copy(useDynamicColor = false, themePalette = palettes[0]) }
                                } else {
                                    onSelectPalette(palettes[0])
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        PaletteSwatchCard(
                            palette = palettes[1],
                            selected = !config.useDynamicColor && config.themePalette == palettes[1],
                            isDark = isDark,
                            onClick = {
                                if (config.useDynamicColor) {
                                    onUpdateConfig { it.copy(useDynamicColor = false, themePalette = palettes[1]) }
                                } else {
                                    onSelectPalette(palettes[1])
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PaletteSwatchCard(
                            palette = palettes[2],
                            selected = !config.useDynamicColor && config.themePalette == palettes[2],
                            isDark = isDark,
                            onClick = {
                                if (config.useDynamicColor) {
                                    onUpdateConfig { it.copy(useDynamicColor = false, themePalette = palettes[2]) }
                                } else {
                                    onSelectPalette(palettes[2])
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        PaletteSwatchCard(
                            palette = palettes[3],
                            selected = !config.useDynamicColor && config.themePalette == palettes[3],
                            isDark = isDark,
                            onClick = {
                                if (config.useDynamicColor) {
                                    onUpdateConfig { it.copy(useDynamicColor = false, themePalette = palettes[3]) }
                                } else {
                                    onSelectPalette(palettes[3])
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        // 2. 外观与动效开关组
        item(key = "pref_appearance_header", contentType = "header") {
            ExpressiveSectionHeader(title = "外观、深色模式与物理动效")
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "pref_sw_dynamic_color", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 0,
                count = 2,
                title = "Material You 壁纸动态取色",
                subtitle = if (supportsDynamicColor) {
                    "自动提取当前手机壁纸主色调生成 Material 3 Expressive 色彩系统"
                } else {
                    "需要 Android 12 及以上系统支持，当前设备将使用内置精选色盘"
                },
                checked = config.useDynamicColor && supportsDynamicColor,
                enabled = supportsDynamicColor,
                leadingIcon = Icons.Rounded.Palette,
                leadingTint = MaterialTheme.colorScheme.primary,
                testTag = "switch_dynamic_color",
                onCheckedChange = { v -> onUpdateConfig { it.copy(useDynamicColor = v) } }
            )
        }

        item(key = "pref_sw_expressive_motion", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 1,
                count = 2,
                title = "Expressive 弹性物理动效",
                subtitle = "开启后使用 MotionScheme.expressive() 弹簧过冲反馈；关闭则切换标准阻尼",
                checked = config.useExpressiveMotion,
                leadingIcon = Icons.Rounded.Animation,
                leadingTint = MaterialTheme.colorScheme.secondary,
                testTag = "switch_expressive_motion",
                onCheckedChange = { v -> onUpdateConfig { it.copy(useExpressiveMotion = v) } }
            )
        }

        item(key = "pref_dark_mode_group", contentType = "connected_card") {
            Spacer(modifier = Modifier.height(8.dp))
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
                    Text(
                        text = "明暗显示模式",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    ExpressiveConnectedSegmentedGroup(
                        options = darkModeOptions,
                        selectedValue = config.darkThemeMode,
                        onSelect = onSelectDarkMode,
                        compact = true
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        }

        // 3. 抖音宿主调试与悬浮球设置
        item(key = "pref_host_debug_header", contentType = "header") {
            ExpressiveSectionHeader(title = "抖音宿主内调试与运行偏好")
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "pref_floating_mode_group", contentType = "connected_card") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Widgets,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "抖音内调试悬浮球",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = "无需系统悬浮窗权限，直接在抖音页面内显示可拖动小圆球，点开可实时查看日志与热切开关",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ExpressiveConnectedSegmentedGroup(
                        options = floatingOptions,
                        selectedValue = config.floatingMode,
                        onSelect = onSelectFloatingMode,
                        compact = true
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        item(key = "pref_sw_debug_toast", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 0,
                count = 2,
                title = "命中净化或保存时弹 Toast 提示",
                subtitle = "已做主线程保护与防刷屏节流，日常稳定使用后可按需关闭",
                checked = config.debugToastEnabled,
                leadingIcon = Icons.Rounded.Notifications,
                leadingTint = MaterialTheme.colorScheme.tertiary,
                testTag = "switch_debug_toast",
                onCheckedChange = { v -> onUpdateConfig { it.copy(debugToastEnabled = v) } }
            )
        }

        item(key = "pref_sw_verbose_log", contentType = "switch_row") {
            ExpressiveSegmentedSwitchItem(
                index = 1,
                count = 2,
                title = "记录详细诊断日志",
                subtitle = "保存版本定位路径、容器进入事件等细节，排查漏生效时建议保持开启",
                checked = config.verboseLogEnabled,
                leadingIcon = Icons.Rounded.BugReport,
                leadingTint = MaterialTheme.colorScheme.secondary,
                testTag = "switch_verbose_log",
                onCheckedChange = { v -> onUpdateConfig { it.copy(verboseLogEnabled = v) } }
            )
        }

        // 4. 系统维护与关于
        item(key = "pref_about_header", contentType = "header") {
            Spacer(modifier = Modifier.height(14.dp))
            ExpressiveSectionHeader(title = "维护与版本信息")
            Spacer(modifier = Modifier.height(6.dp))
        }

        item(key = "pref_reset_defaults", contentType = "action_row") {
            SegmentedListItem(
                onClick = { showResetConfirm = true },
                shapes = ListItemDefaults.segmentedShapes(index = 0, count = 2),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.error,
                    leadingContentColor = MaterialTheme.colorScheme.error,
                    supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                leadingContent = {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.RestartAlt,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                },
                supportingContent = {
                    Text(
                        text = "恢复全部模块开关、图标尺寸偏移与主题外观为出厂默认",
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                modifier = Modifier.testTag("btn_reset_all_defaults")
            ) {
                Text(
                    text = "恢复全部默认配置",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        item(key = "pref_about_info", contentType = "action_row") {
            SegmentedListItem(
                shapes = ListItemDefaults.segmentedShapes(index = 1, count = 2),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    supportingContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                leadingContent = {
                    Surface(
                        shape = MaterialShapes.Cookie9Sided.toShape(),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                },
                supportingContent = {
                    Text(
                        text = "版本 v${BuildConfig.VERSION_NAME} · Material 3 1.5.0 Expressive · 支持在抖音「设置 → 通用设置」内直接打开寄生原生设置页",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            ) {
                Text(
                    text = "DySearchClean 三合一净化与内存护卫",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun PaletteSwatchCard(
    palette: ThemePalette,
    selected: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val swatch = remember(palette, isDark) { paletteSwatch(palette, isDark) }
    val bg by animateColorAsState(
        targetValue = if (selected) swatch.container else MaterialTheme.colorScheme.surfaceContainerHigh,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "swatch_bg"
    )

    BentoInteractiveCard(
        onClick = onClick,
        containerColor = bg,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) swatch.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        ),
        modifier = modifier.testTag("palette_card_${palette.value}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                // 三色复合色轮圆点
                Box(
                    modifier = Modifier.size(30.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(MaterialShapes.Cookie7Sided.toShape())
                            .background(swatch.primary)
                    )
                    Row(
                        modifier = Modifier.align(Alignment.BottomEnd),
                        horizontalArrangement = Arrangement.spacedBy((-4).dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(11.dp)
                                .clip(CircleShape)
                                .background(swatch.secondary)
                        )
                        Box(
                            modifier = Modifier
                                .size(11.dp)
                                .clip(CircleShape)
                                .background(swatch.tertiary)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = palette.label,
                    style = MaterialTheme.typography.labelLargeEmphasized,
                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (selected) {
                Surface(
                    shape = MaterialShapes.Cookie7Sided.toShape(),
                    color = swatch.primary,
                    modifier = Modifier.size(22.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "已选中",
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                }
            }
        }
    }
}
