package com.dyclean.searchmid.ui

import androidx.compose.runtime.Immutable
import com.dyclean.searchmid.model.DarkThemeMode
import com.dyclean.searchmid.model.FloatingMode
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.HookNodeState
import com.dyclean.searchmid.model.LogEntry
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.model.ModuleConfig
import com.dyclean.searchmid.model.RuntimeSnapshot
import com.dyclean.searchmid.model.ThemePalette
import com.dyclean.searchmid.root.RootTelemetrySnapshot

/**
 * 传给 Composable 的全量不可变 UI 配置模型（v2.1.0 含防套娃内存护卫）。
 * 与 model.ModuleConfig 保持 1:1 字段映射，确保 Compose StrongSkipping 与稳定性检查 100% 通过。
 */
@Immutable
data class UiConfig(
    val masterEnabled: Boolean = true,
    val hookAllNativeSwitch: Boolean = true,
    val hookRenderGate: Boolean = true,
    val hookConfigLoaders: Boolean = true,
    val hookBlockGuessPrefetch: Boolean = true,
    val hookGlobalDowngrade: Boolean = true,
    val hookFallbackCards: Boolean = true,
    val hookDisablePullRefresh: Boolean = true,
    val floatingMode: FloatingMode = FloatingMode.SEARCH_ONLY,
    val debugToastEnabled: Boolean = true,
    val verboseLogEnabled: Boolean = true,
    val forceRescanToken: Long = 0L,
    // 评论实况保存
    val commentSaveEnabled: Boolean = true,
    val commentShowLiveBtn: Boolean = true,
    val commentShowVideoBtn: Boolean = true,
    val commentIconSizeDp: Int = 0,
    val commentIconOffsetDp: Int = 0,
    // 防套娃内存护卫（LeakGuard）
    val leakGuardEnabled: Boolean = true,
    val blockMiniAppPreload: Boolean = true,
    val trimStackEnabled: Boolean = true,
    val maxNestedStackDepth: Int = 3,
    val heapAutoTrimEnabled: Boolean = true,
    val heapWarnThresholdMb: Int = 360,
    val heapCriticalThresholdMb: Int = 480,
    // 极致性能瘦身（PerfTurbo v2.2.0）
    val stripDestroyedViews: Boolean = true,
    val disableTelemetryMonitors: Boolean = true,
    val disablePitayaAndHeavyPreload: Boolean = true,
    val disableAdAndLuckyPreload: Boolean = true,
    val rootAssistEnabled: Boolean = true,
    // 本体 Expressive 外观
    val themePalette: ThemePalette = ThemePalette.EMERALD,
    val darkThemeMode: DarkThemeMode = DarkThemeMode.SYSTEM,
    val useDynamicColor: Boolean = true,
    val useExpressiveMotion: Boolean = true
) {
    fun isNodeEnabled(nodeId: HookNodeId): Boolean = when (nodeId) {
        HookNodeId.ALL_NATIVE_SWITCH -> hookAllNativeSwitch
        HookNodeId.RENDER_GATE -> hookRenderGate
        HookNodeId.CONFIG_LOADERS -> hookConfigLoaders
        HookNodeId.GUESS_PREFETCH_BLOCK -> hookBlockGuessPrefetch
        HookNodeId.GLOBAL_DOWNGRADE -> hookGlobalDowngrade
        HookNodeId.FALLBACK_CARDS -> hookFallbackCards
        HookNodeId.DISABLE_PULL_REFRESH -> hookDisablePullRefresh
    }

    val enabledSearchNodeCount: Int
        get() = HookNodeId.entries.count { isNodeEnabled(it) }

    fun toModuleConfig(): ModuleConfig = ModuleConfig(
        masterEnabled = masterEnabled,
        hookAllNativeSwitch = hookAllNativeSwitch,
        hookRenderGate = hookRenderGate,
        hookConfigLoaders = hookConfigLoaders,
        hookBlockGuessPrefetch = hookBlockGuessPrefetch,
        hookGlobalDowngrade = hookGlobalDowngrade,
        hookFallbackCards = hookFallbackCards,
        hookDisablePullRefresh = hookDisablePullRefresh,
        floatingMode = floatingMode,
        debugToastEnabled = debugToastEnabled,
        verboseLogEnabled = verboseLogEnabled,
        forceRescanToken = forceRescanToken,
        commentSaveEnabled = commentSaveEnabled,
        commentShowLiveBtn = commentShowLiveBtn,
        commentShowVideoBtn = commentShowVideoBtn,
        commentIconSizeDp = commentIconSizeDp,
        commentIconOffsetDp = commentIconOffsetDp,
        leakGuardEnabled = leakGuardEnabled,
        blockMiniAppPreload = blockMiniAppPreload,
        trimStackEnabled = trimStackEnabled,
        maxNestedStackDepth = maxNestedStackDepth,
        heapAutoTrimEnabled = heapAutoTrimEnabled,
        heapWarnThresholdMb = heapWarnThresholdMb,
        heapCriticalThresholdMb = heapCriticalThresholdMb,
        stripDestroyedViews = stripDestroyedViews,
        disableTelemetryMonitors = disableTelemetryMonitors,
        disablePitayaAndHeavyPreload = disablePitayaAndHeavyPreload,
        disableAdAndLuckyPreload = disableAdAndLuckyPreload,
        rootAssistEnabled = rootAssistEnabled,
        themePalette = themePalette,
        darkThemeMode = darkThemeMode,
        useDynamicColor = useDynamicColor,
        useExpressiveMotion = useExpressiveMotion
    ).normalized()

    companion object {
        fun from(raw: ModuleConfig): UiConfig {
            val cfg = raw.normalized()
            return UiConfig(
                masterEnabled = cfg.masterEnabled,
                hookAllNativeSwitch = cfg.hookAllNativeSwitch,
                hookRenderGate = cfg.hookRenderGate,
                hookConfigLoaders = cfg.hookConfigLoaders,
                hookBlockGuessPrefetch = cfg.hookBlockGuessPrefetch,
                hookGlobalDowngrade = cfg.hookGlobalDowngrade,
                hookFallbackCards = cfg.hookFallbackCards,
                hookDisablePullRefresh = cfg.hookDisablePullRefresh,
                floatingMode = cfg.floatingMode,
                debugToastEnabled = cfg.debugToastEnabled,
                verboseLogEnabled = cfg.verboseLogEnabled,
                forceRescanToken = cfg.forceRescanToken,
                commentSaveEnabled = cfg.commentSaveEnabled,
                commentShowLiveBtn = cfg.commentShowLiveBtn,
                commentShowVideoBtn = cfg.commentShowVideoBtn,
                commentIconSizeDp = cfg.commentIconSizeDp,
                commentIconOffsetDp = cfg.commentIconOffsetDp,
                leakGuardEnabled = cfg.leakGuardEnabled,
                blockMiniAppPreload = cfg.blockMiniAppPreload,
                trimStackEnabled = cfg.trimStackEnabled,
                maxNestedStackDepth = cfg.maxNestedStackDepth,
                heapAutoTrimEnabled = cfg.heapAutoTrimEnabled,
                heapWarnThresholdMb = cfg.heapWarnThresholdMb,
                heapCriticalThresholdMb = cfg.heapCriticalThresholdMb,
                stripDestroyedViews = cfg.stripDestroyedViews,
                disableTelemetryMonitors = cfg.disableTelemetryMonitors,
                disablePitayaAndHeavyPreload = cfg.disablePitayaAndHeavyPreload,
                disableAdAndLuckyPreload = cfg.disableAdAndLuckyPreload,
                rootAssistEnabled = cfg.rootAssistEnabled,
                themePalette = cfg.themePalette,
                darkThemeMode = cfg.darkThemeMode,
                useDynamicColor = cfg.useDynamicColor,
                useExpressiveMotion = cfg.useExpressiveMotion
            )
        }
    }
}

@Immutable
data class UiSnapshot(
    val hostPackage: String = "",
    val hostVersionName: String = "",
    val hostVersionCode: Long = 0L,
    val resolveSource: String = "",
    val lastHeartbeat: Long = 0L,
    val lastHeartbeatFormatted: String = "",
    val purifyHits: Int = 0,
    val blockedPrefetches: Int = 0,
    val mediaSaveHits: Int = 0,
    val errorCount: Int = 0,
    val lastContainer: String = "",
    val lastOriginalCards: String = "",
    val commentIconDebugInfo: String = "",
    // 防套娃内存护卫（LeakGuard）遥测
    val javaHeapUsedMb: Int = 0,
    val javaHeapMaxMb: Int = 0,
    val nestedStackDepth: Int = 0,
    val miniAppPreloadsBlocked: Int = 0,
    val activitiesTrimmed: Int = 0,
    val heapTrimCount: Int = 0,
    val lastHeapFreedMb: Int = 0,
    val totalHeapFreedMb: Int = 0,
    val perfTasksBlocked: Int = 0,
    val viewsStripped: Int = 0,
    val hookedNodeCount: Int = 0,
    val totalNodeCount: Int = HookNodeId.entries.size
) {
    val isConnected: Boolean get() = lastHeartbeat > 0L
}

@Immutable
data class UiHookNodeItem(
    val nodeId: HookNodeId,
    val enabled: Boolean,
    val state: HookNodeState,
    val symbol: String,
    val note: String
)

@Immutable
data class UiHookNodeList(
    val items: List<UiHookNodeItem> = emptyList()
)

@Immutable
data class UiLogItem(
    val stableKey: String,
    val timestamp: Long,
    val timeText: String,
    val level: LogLevel,
    val tag: String,
    val summary: String,
    val detail: String
)

@Immutable
data class UiLogList(
    val items: List<UiLogItem> = emptyList()
)

@Immutable
data class UiLogCounts(
    val total: Int = 0,
    val hit: Int = 0,
    val info: Int = 0,
    val warn: Int = 0,
    val error: Int = 0
)

@Immutable
data class MainUiState(
    val config: UiConfig = UiConfig(),
    val snapshot: UiSnapshot = UiSnapshot(),
    val coreNodes: UiHookNodeList = UiHookNodeList(),
    val fallbackNodes: UiHookNodeList = UiHookNodeList(),
    val logs: UiLogList = UiLogList(),
    val logCounts: UiLogCounts = UiLogCounts(),
    val selectedLogFilter: LogLevel? = null,
    val isSyncing: Boolean = false,
    val rootTelemetry: RootTelemetrySnapshot = RootTelemetrySnapshot(),
    val isRootActionRunning: Boolean = false
)

internal fun RuntimeSnapshot.toUiSnapshot(timeText: String): UiSnapshot = UiSnapshot(
    hostPackage = hostPackage,
    hostVersionName = hostVersionName,
    hostVersionCode = hostVersionCode,
    resolveSource = resolveSource,
    lastHeartbeat = lastHeartbeat,
    lastHeartbeatFormatted = timeText,
    purifyHits = purifyHits,
    blockedPrefetches = blockedPrefetches,
    mediaSaveHits = mediaSaveHits,
    errorCount = errorCount,
    lastContainer = lastContainer,
    lastOriginalCards = lastOriginalCards,
    commentIconDebugInfo = commentIconDebugInfo,
    javaHeapUsedMb = javaHeapUsedMb,
    javaHeapMaxMb = javaHeapMaxMb,
    nestedStackDepth = nestedStackDepth,
    miniAppPreloadsBlocked = miniAppPreloadsBlocked,
    activitiesTrimmed = activitiesTrimmed,
    heapTrimCount = heapTrimCount,
    lastHeapFreedMb = lastHeapFreedMb,
    totalHeapFreedMb = totalHeapFreedMb,
    perfTasksBlocked = perfTasksBlocked,
    viewsStripped = viewsStripped,
    hookedNodeCount = nodeStatuses.values.count { it.state == HookNodeState.HOOKED },
    totalNodeCount = HookNodeId.entries.size
)

internal fun LogEntry.toUiLogItem(index: Int, timeText: String): UiLogItem = UiLogItem(
    stableKey = "${timestamp}_${level.code}_${tag}_${summary.hashCode()}_$index",
    timestamp = timestamp,
    timeText = timeText,
    level = level,
    tag = tag,
    summary = summary,
    detail = detail
)
