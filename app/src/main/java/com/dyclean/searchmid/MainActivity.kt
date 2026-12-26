@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package com.dyclean.searchmid

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.FloatingToolbarExitDirection
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dyclean.searchmid.ui.MainUiState
import com.dyclean.searchmid.ui.MainViewModel
import com.dyclean.searchmid.ui.components.ExpressiveFloatingNavToolbar
import com.dyclean.searchmid.ui.components.FloatingNavDestination
import com.dyclean.searchmid.ui.screens.DashboardScreen
import com.dyclean.searchmid.ui.screens.DiagnosticsScreen
import com.dyclean.searchmid.ui.screens.ModulesScreen
import com.dyclean.searchmid.ui.screens.ModulesSubTab
import com.dyclean.searchmid.ui.screens.PreferencesScreen
import com.dyclean.searchmid.ui.theme.DyCleanTheme
import com.dyclean.searchmid.ui.theme.DyThemeTokens
import com.dyclean.searchmid.ui.theme.resolveDarkTheme

private enum class AppSection(
    val title: String,
    val testTag: String
) {
    DASHBOARD("概览", "nav_tab_dashboard"),
    MODULES("功能", "nav_tab_modules"),
    DIAGNOSTICS("日志", "nav_tab_diagnostics"),
    PREFERENCES("偏好", "nav_tab_preferences")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val viewModel: MainViewModel = viewModel()
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val isDark = resolveDarkTheme(uiState.config.darkThemeMode)

            LaunchedEffect(isDark) {
                val style = if (isDark) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }

            DyCleanTheme(
                palette = uiState.config.themePalette,
                darkThemeMode = uiState.config.darkThemeMode,
                useDynamicColor = uiState.config.useDynamicColor,
                useExpressiveMotion = uiState.config.useExpressiveMotion
            ) {
                DyCleanExpressiveApp(
                    uiState = uiState,
                    viewModel = viewModel
                )
            }
        }
    }
}

@Composable
private fun DyCleanExpressiveApp(
    uiState: MainUiState,
    viewModel: MainViewModel
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val semantic = DyThemeTokens.semantic

    var currentSection by rememberSaveable { mutableStateOf(AppSection.DASHBOARD) }
    var modulesSubTab by rememberSaveable { mutableStateOf(ModulesSubTab.SEARCH_CLEAN) }

    val topBarScrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val toolbarScrollBehavior = FloatingToolbarDefaults.exitAlwaysScrollBehavior(
        exitDirection = FloatingToolbarExitDirection.Bottom
    )

    val destinations = remember {
        listOf(
            FloatingNavDestination(
                route = AppSection.DASHBOARD,
                label = AppSection.DASHBOARD.title,
                icon = Icons.Rounded.Dashboard,
                testTag = AppSection.DASHBOARD.testTag
            ),
            FloatingNavDestination(
                route = AppSection.MODULES,
                label = AppSection.MODULES.title,
                icon = Icons.Rounded.Tune,
                testTag = AppSection.MODULES.testTag
            ),
            FloatingNavDestination(
                route = AppSection.DIAGNOSTICS,
                label = AppSection.DIAGNOSTICS.title,
                icon = Icons.Rounded.Terminal,
                testTag = AppSection.DIAGNOSTICS.testTag
            ),
            FloatingNavDestination(
                route = AppSection.PREFERENCES,
                label = AppSection.PREFERENCES.title,
                icon = Icons.Rounded.Palette,
                testTag = AppSection.PREFERENCES.testTag
            )
        )
    }

    // 切换页面时确保悬浮导航栏复位显示
    LaunchedEffect(currentSection) {
        toolbarScrollBehavior.state.offset = 0f
        topBarScrollBehavior.state.heightOffset = 0f
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshAll(showIndicator = false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (currentSection != AppSection.DASHBOARD) {
        BackHandler { currentSection = AppSection.DASHBOARD }
    }

    val topTitle = when (currentSection) {
        AppSection.DASHBOARD -> stringResource(R.string.app_name)
        AppSection.MODULES -> "功能引擎控制"
        AppSection.DIAGNOSTICS -> "实时诊断日志"
        AppSection.PREFERENCES -> "外观与系统偏好"
    }

    val topSubtitle = when (currentSection) {
        AppSection.DASHBOARD -> if (uiState.snapshot.isConnected) {
            "v${BuildConfig.VERSION_NAME} · 抖音 ${uiState.snapshot.hostVersionName} 已连接"
        } else {
            "v${BuildConfig.VERSION_NAME} · 搜索净化 × 实况保存 × 内存护卫"
        }
        AppSection.MODULES -> "搜索 ${uiState.config.enabledSearchNodeCount}/7 · 实况${if (uiState.config.commentSaveEnabled) "开" else "关"} · 护卫${if (uiState.config.leakGuardEnabled) "开" else "关"}"
        AppSection.DIAGNOSTICS -> "共 ${uiState.logCounts.total} 条 · 命中 ${uiState.logCounts.hit} · 放水 ${uiState.snapshot.totalHeapFreedMb}M"
        AppSection.PREFERENCES -> "${uiState.config.themePalette.label} · ${uiState.config.darkThemeMode.label}"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(topBarScrollBehavior.nestedScrollConnection)
            .nestedScroll(toolbarScrollBehavior)
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(
                WindowInsetsSides.Horizontal + WindowInsetsSides.Top
            ),
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                LargeFlexibleTopAppBar(
                    title = {
                        Text(
                            text = topTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    subtitle = {
                        Text(
                            text = topSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    actions = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(end = 6.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (uiState.snapshot.isConnected) {
                                    semantic.successContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHighest
                                }
                            ) {
                                Text(
                                    text = if (uiState.snapshot.isConnected) "运行中" else "待机",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (uiState.snapshot.isConnected) {
                                        semantic.onSuccessContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                )
                            }
                            FilledTonalIconButton(
                                onClick = { viewModel.refreshAll(showIndicator = true) },
                                modifier = Modifier
                                    .size(36.dp)
                                    .testTag("topbar_refresh_btn")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = stringResource(R.string.action_refresh),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        subtitleContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    scrollBehavior = topBarScrollBehavior
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 720.dp)
                ) {
                    Crossfade(
                        targetState = currentSection,
                        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
                        label = "section_crossfade"
                    ) { section ->
                        when (section) {
                            AppSection.DASHBOARD -> DashboardScreen(
                                config = uiState.config,
                                snapshot = uiState.snapshot,
                                rootTelemetry = uiState.rootTelemetry,
                                isRootBusy = uiState.isRootActionRunning,
                                isSyncing = uiState.isSyncing,
                                onToggleMaster = { v ->
                                    viewModel.updateConfig { it.copy(masterEnabled = v) }
                                },
                                onToggleCommentSave = { v ->
                                    viewModel.updateConfig { it.copy(commentSaveEnabled = v) }
                                },
                                onToggleLeakGuard = { v ->
                                    viewModel.updateConfig { it.copy(leakGuardEnabled = v) }
                                },
                                onToggleRootAssist = { v ->
                                    viewModel.updateConfig { it.copy(rootAssistEnabled = v) }
                                },
                                onRootDeepTrim = {
                                    viewModel.runRootDeepTrim { msg ->
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    }
                                },
                                onRootFixBridge = {
                                    viewModel.fixSystemBridgeWhitelist { ok ->
                                        Toast.makeText(
                                            context,
                                            if (ok) "已放行系统后台桥接白名单" else "未获得 Root 授权，放行失败",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                onRootRestartDouyin = {
                                    viewModel.restartDouyinViaRoot { ok ->
                                        Toast.makeText(
                                            context,
                                            if (ok) "已安全重启抖音" else "未获得 Root 授权，重启失败",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                onOpenModulesSearch = {
                                    modulesSubTab = ModulesSubTab.SEARCH_CLEAN
                                    currentSection = AppSection.MODULES
                                },
                                onOpenModulesLive = {
                                    modulesSubTab = ModulesSubTab.COMMENT_LIVE
                                    currentSection = AppSection.MODULES
                                },
                                onOpenModulesLeakGuard = {
                                    modulesSubTab = ModulesSubTab.LEAK_GUARD
                                    currentSection = AppSection.MODULES
                                }
                            )

                            AppSection.MODULES -> ModulesScreen(
                                config = uiState.config,
                                snapshot = uiState.snapshot,
                                coreNodes = uiState.coreNodes,
                                fallbackNodes = uiState.fallbackNodes,
                                activeSubTab = modulesSubTab,
                                onSelectSubTab = { modulesSubTab = it },
                                onToggleNode = viewModel::toggleHookNode,
                                onScheduleRescan = {
                                    viewModel.scheduleFeatureRescan()
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.toast_cache_reset_scheduled),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                onApplySearchPreset = viewModel::applySearchNodePreset,
                                onUpdateConfig = viewModel::updateConfig,
                                onResetCommentIconTuning = {
                                    viewModel.resetCommentIconTuning()
                                    Toast.makeText(context, "已恢复图标原生尺寸与居中对齐", Toast.LENGTH_SHORT).show()
                                },
                                onSetHeapThresholds = viewModel::setHeapThresholds,
                                onResetLeakGuardDefaults = {
                                    viewModel.resetLeakGuardDefaults()
                                    Toast.makeText(context, "已恢复内存护卫默认阈值", Toast.LENGTH_SHORT).show()
                                }
                            )

                            AppSection.DIAGNOSTICS -> DiagnosticsScreen(
                                snapshot = uiState.snapshot,
                                logs = uiState.logs,
                                logCounts = uiState.logCounts,
                                selectedFilter = uiState.selectedLogFilter,
                                onSelectFilter = viewModel::setLogFilter,
                                onRefresh = { viewModel.refreshAll(showIndicator = true) },
                                onCopyLogs = {
                                    val report = viewModel.buildShareableLogReport()
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("dy_search_clean_logs", report))
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.toast_logs_copied),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                onClearLogs = viewModel::clearLogs
                            )

                            AppSection.PREFERENCES -> PreferencesScreen(
                                config = uiState.config,
                                onUpdateConfig = viewModel::updateConfig,
                                onSelectPalette = viewModel::setThemePalette,
                                onSelectDarkMode = viewModel::setDarkThemeMode,
                                onSelectFloatingMode = viewModel::setFloatingMode,
                                onResetAllDefaults = {
                                    viewModel.resetAllDefaults()
                                    Toast.makeText(context, "已恢复全部出厂默认配置", Toast.LENGTH_SHORT).show()
                                }
                            )
                        }
                    }
                }
            }
        }

        // 悬浮在底部的 M3 Expressive 胶囊工具栏
        ExpressiveFloatingNavToolbar(
            destinations = destinations,
            currentRoute = currentSection,
            onSelectRoute = { section ->
                currentSection = section
                viewModel.refreshAll(showIndicator = false)
            },
            onRefreshClick = { viewModel.refreshAll(showIndicator = true) },
            isSyncing = uiState.isSyncing,
            scrollBehavior = toolbarScrollBehavior,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = FloatingToolbarDefaults.ScreenOffset)
        )
    }
}
