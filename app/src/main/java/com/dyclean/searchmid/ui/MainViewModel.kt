package com.dyclean.searchmid.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dyclean.searchmid.model.DarkThemeMode
import com.dyclean.searchmid.model.FloatingMode
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.HookNodeState
import com.dyclean.searchmid.model.LogEntry
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.model.ModuleConfig
import com.dyclean.searchmid.model.RuntimeSnapshot
import com.dyclean.searchmid.model.ThemePalette
import com.dyclean.searchmid.provider.ModuleRepository
import com.dyclean.searchmid.root.RootAssistEngine
import com.dyclean.searchmid.root.RootTelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    @Volatile
    private var rawConfig: ModuleConfig = ModuleConfig()

    @Volatile
    private var rawSnapshot: RuntimeSnapshot = RuntimeSnapshot()

    @Volatile
    private var rawLogs: List<LogEntry> = emptyList()

    init {
        refreshAll(showIndicator = false)
    }

    fun refreshAll(showIndicator: Boolean = true) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            if (showIndicator) {
                _uiState.update { it.copy(isSyncing = true) }
            }
            val cfg = ModuleRepository.loadConfig(ctx).normalized()
            val snap = ModuleRepository.loadStatus(ctx)
            val logs = ModuleRepository.readLogs(ctx)
            rawConfig = cfg
            rawSnapshot = snap
            rawLogs = logs
            val prevRoot = _uiState.value.rootTelemetry
            val prevBusy = _uiState.value.isRootActionRunning
            val mapped = buildMainUiState(
                cfg = cfg,
                snap = snap,
                logs = logs,
                selectedFilter = _uiState.value.selectedLogFilter,
                isSyncing = showIndicator
            ).copy(
                rootTelemetry = prevRoot,
                isRootActionRunning = prevBusy
            )
            _uiState.value = mapped
            val freshRoot = RootAssistEngine.probeTelemetry()
            _uiState.update { it.copy(rootTelemetry = freshRoot) }
            if (showIndicator) {
                delay(420L)
                _uiState.update { it.copy(isSyncing = false) }
            }
        }
    }

    fun updateConfig(transform: (ModuleConfig) -> ModuleConfig) {
        val ctx = getApplication<Application>()
        val updated = transform(rawConfig).normalized()
        rawConfig = updated
        // 立即乐观更新 UI 保证 120fps 跟手交互，写盘异步落盘
        val snap = rawSnapshot
        _uiState.update { current ->
            val uiCfg = UiConfig.from(updated)
            val (core, fallback) = buildHookLists(uiCfg, snap)
            current.copy(
                config = uiCfg,
                coreNodes = core,
                fallbackNodes = fallback
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            ModuleRepository.saveConfig(ctx, updated)
        }
    }

    fun toggleHookNode(nodeId: HookNodeId, enabled: Boolean) {
        updateConfig { cfg ->
            when (nodeId) {
                HookNodeId.ALL_NATIVE_SWITCH -> cfg.copy(hookAllNativeSwitch = enabled)
                HookNodeId.RENDER_GATE -> cfg.copy(hookRenderGate = enabled)
                HookNodeId.CONFIG_LOADERS -> cfg.copy(hookConfigLoaders = enabled)
                HookNodeId.GUESS_PREFETCH_BLOCK -> cfg.copy(hookBlockGuessPrefetch = enabled)
                HookNodeId.GLOBAL_DOWNGRADE -> cfg.copy(hookGlobalDowngrade = enabled)
                HookNodeId.FALLBACK_CARDS -> cfg.copy(hookFallbackCards = enabled)
                HookNodeId.DISABLE_PULL_REFRESH -> cfg.copy(hookDisablePullRefresh = enabled)
            }
        }
    }

    fun applySearchNodePreset(enableAll: Boolean) {
        updateConfig { cfg ->
            cfg.copy(
                hookAllNativeSwitch = true,
                hookRenderGate = true,
                hookConfigLoaders = true,
                hookBlockGuessPrefetch = true,
                hookGlobalDowngrade = enableAll,
                hookFallbackCards = enableAll,
                hookDisablePullRefresh = enableAll
            )
        }
    }

    fun setFloatingMode(mode: FloatingMode) {
        updateConfig { it.copy(floatingMode = mode) }
    }

    fun setThemePalette(palette: ThemePalette) {
        updateConfig { it.copy(themePalette = palette) }
    }

    fun setDarkThemeMode(mode: DarkThemeMode) {
        updateConfig { it.copy(darkThemeMode = mode) }
    }

    fun resetCommentIconTuning() {
        updateConfig { it.copy(commentIconSizeDp = 0, commentIconOffsetDp = 0) }
    }

    /**
     * 调整警戒水位（240..560 MB），并联动保障高压水位 >= 警戒水位 + 40 MB。
     */
    fun setHeapThresholds(warnMb: Int, criticalMb: Int) {
        updateConfig { cfg ->
            val safeWarn = warnMb.coerceIn(240, 560)
            val safeCritical = maxOf(criticalMb, safeWarn + 40).coerceIn(320, 680)
            cfg.copy(
                heapWarnThresholdMb = safeWarn,
                heapCriticalThresholdMb = safeCritical
            )
        }
    }

    fun resetLeakGuardDefaults() {
        updateConfig { cfg ->
            cfg.copy(
                leakGuardEnabled = true,
                blockMiniAppPreload = true,
                trimStackEnabled = true,
                maxNestedStackDepth = 3,
                heapAutoTrimEnabled = true,
                heapWarnThresholdMb = 360,
                heapCriticalThresholdMb = 480,
                stripDestroyedViews = true,
                disableTelemetryMonitors = true,
                disablePitayaAndHeavyPreload = true,
                disableAdAndLuckyPreload = true
            )
        }
    }

    fun refreshRootTelemetry() {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isRootActionRunning = true) }
            val snap = RootAssistEngine.probeTelemetry()
            _uiState.update { it.copy(rootTelemetry = snap, isRootActionRunning = false) }
        }
    }

    fun runRootDeepTrim(onFinished: (String) -> Unit = {}) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isRootActionRunning = true) }
            val outcome = RootAssistEngine.executeAssistTrim(ctx, reason = "手动触发", bypassCooldown = true)
            val snap = RootAssistEngine.probeTelemetry()
            _uiState.update { it.copy(rootTelemetry = snap, isRootActionRunning = false) }
            refreshAll(showIndicator = false)
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onFinished(outcome.message)
            }
        }
    }

    fun fixSystemBridgeWhitelist(onFinished: (Boolean) -> Unit = {}) {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isRootActionRunning = true) }
            val ok = RootAssistEngine.whitelistBridgeForSystem(ctx)
            val snap = RootAssistEngine.probeTelemetry()
            _uiState.update { it.copy(rootTelemetry = snap, isRootActionRunning = false) }
            refreshAll(showIndicator = false)
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onFinished(ok)
            }
        }
    }

    fun restartDouyinViaRoot(onFinished: (Boolean) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isRootActionRunning = true) }
            val ok = RootAssistEngine.restartDouyin()
            delay(1200L)
            val snap = RootAssistEngine.probeTelemetry()
            _uiState.update { it.copy(rootTelemetry = snap, isRootActionRunning = false) }
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                onFinished(ok)
            }
        }
    }

    fun resetAllDefaults() {
        updateConfig { ModuleConfig() }
    }

    fun scheduleFeatureRescan() {
        updateConfig { it.copy(forceRescanToken = System.currentTimeMillis()) }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isSyncing = true) }
            delay(650L)
            _uiState.update { it.copy(isSyncing = false) }
        }
    }

    fun setLogFilter(filter: LogLevel?) {
        _uiState.update { it.copy(selectedLogFilter = filter) }
    }

    fun clearLogs() {
        val ctx = getApplication<Application>()
        rawLogs = emptyList()
        _uiState.update {
            it.copy(
                logs = UiLogList(emptyList()),
                logCounts = UiLogCounts()
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            ModuleRepository.clearLogs(ctx)
        }
    }

    fun buildShareableLogReport(): String {
        val cfg = rawConfig
        val snap = rawSnapshot
        val logs = rawLogs
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
        return buildString {
            appendLine("=== DySearchClean 运行报告 ===")
            if (snap.lastHeartbeat > 0L) {
                appendLine("目标抖音: ${snap.hostPackage} ${snap.hostVersionName} (${snap.hostVersionCode})")
                appendLine("定位方式: ${snap.resolveSource}")
                appendLine(
                    "统计: 净化命中=${snap.purifyHits} | 拦预请求=${snap.blockedPrefetches} | " +
                        "实况保存=${snap.mediaSaveHits} | 报错=${snap.errorCount}"
                )
                appendLine(
                    "内存优化: Java堆=${snap.javaHeapUsedMb}/${snap.javaHeapMaxMb}MB | " +
                        "页面层数=${snap.nestedStackDepth}层 | 拦预热=${snap.miniAppPreloadsBlocked} | " +
                        "拦截后台任务=${snap.perfTasksBlocked} | 已清理视图=${snap.viewsStripped} | " +
                        "裁页=${snap.activitiesTrimmed} | 清理=${snap.heapTrimCount}次(累计${snap.totalHeapFreedMb}MB)"
                )
                if (snap.lastContainer.isNotBlank()) {
                    appendLine("最近搜索页: ${snap.lastContainer} | 原卡片=${snap.lastOriginalCards}")
                }
                if (snap.commentIconDebugInfo.isNotBlank()) {
                    appendLine("评论图标调试: ${snap.commentIconDebugInfo}")
                }
            } else {
                appendLine("状态: 暂未收到抖音启动上报（请确认已在 LSPosed / LSPatch 中勾选本模块并重启抖音）")
            }
            appendLine(
                "功能开关: 搜索净化=${if (cfg.masterEnabled) "开" else "关"} | " +
                    "实况保存=${if (cfg.commentSaveEnabled) "开" else "关"}(实况=${cfg.commentShowLiveBtn}, 视频=${cfg.commentShowVideoBtn}, " +
                    "尺寸=${cfg.commentIconSizeDp}dp, 偏移=${cfg.commentIconOffsetDp}dp) | " +
                    "内存优化=${if (cfg.leakGuardEnabled) "开" else "关"}(断预热=${cfg.blockMiniAppPreload}, " +
                    "限深=${cfg.maxNestedStackDepth}层, 清理=${cfg.heapWarnThresholdMb}/${cfg.heapCriticalThresholdMb}MB)"
            )
            appendLine("--- 搜索净化 7 节点状态 ---")
            HookNodeId.entries.forEach { id ->
                val st = snap.nodeStatuses[id]
                val sw = isNodeEnabled(cfg, id)
                appendLine("${id.title}: 开关=${if (sw) "开" else "关"}, 状态=${st?.state?.label ?: "待上报"}, 符号=${st?.symbol.orEmpty()}")
            }
            appendLine("--- 最近日志 (${logs.size} 条) ---")
            logs.forEach { entry ->
                val ts = fmt.format(Date(entry.timestamp))
                appendLine("[$ts][${entry.level.label}][${entry.tag}] ${entry.summary}" + if (entry.detail.isNotBlank()) " | ${entry.detail}" else "")
            }
        }
    }

    private fun buildMainUiState(
        cfg: ModuleConfig,
        snap: RuntimeSnapshot,
        logs: List<LogEntry>,
        selectedFilter: LogLevel?,
        isSyncing: Boolean
    ): MainUiState {
        val uiCfg = UiConfig.from(cfg)
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val hbTime = if (snap.lastHeartbeat > 0L) timeFmt.format(Date(snap.lastHeartbeat)) else ""
        val uiSnap = snap.toUiSnapshot(hbTime)
        val (core, fallback) = buildHookLists(uiCfg, snap)

        var hitCount = 0
        var infoCount = 0
        var warnCount = 0
        var errorCount = 0
        val uiLogs = logs.mapIndexed { idx, entry ->
            when (entry.level) {
                LogLevel.HIT -> hitCount++
                LogLevel.INFO -> infoCount++
                LogLevel.WARN -> warnCount++
                LogLevel.ERROR -> errorCount++
            }
            entry.toUiLogItem(idx, timeFmt.format(Date(entry.timestamp)))
        }

        return MainUiState(
            config = uiCfg,
            snapshot = uiSnap,
            coreNodes = core,
            fallbackNodes = fallback,
            logs = UiLogList(uiLogs),
            logCounts = UiLogCounts(
                total = logs.size,
                hit = hitCount,
                info = infoCount,
                warn = warnCount,
                error = errorCount
            ),
            selectedLogFilter = selectedFilter,
            isSyncing = isSyncing
        )
    }

    private fun buildHookLists(
        uiCfg: UiConfig,
        snap: RuntimeSnapshot
    ): Pair<UiHookNodeList, UiHookNodeList> {
        val core = mutableListOf<UiHookNodeItem>()
        val fallback = mutableListOf<UiHookNodeItem>()
        HookNodeId.entries.forEach { id ->
            val st = snap.nodeStatuses[id]
            val item = UiHookNodeItem(
                nodeId = id,
                enabled = uiCfg.isNodeEnabled(id),
                state = st?.state ?: HookNodeState.PENDING,
                symbol = st?.symbol?.takeIf { it.isNotBlank() } ?: id.anchorDesc,
                note = st?.note.orEmpty()
            )
            if (id.isCore) core.add(item) else fallback.add(item)
        }
        return UiHookNodeList(core) to UiHookNodeList(fallback)
    }

    companion object {
        fun isNodeEnabled(cfg: ModuleConfig, nodeId: HookNodeId): Boolean = when (nodeId) {
            HookNodeId.ALL_NATIVE_SWITCH -> cfg.hookAllNativeSwitch
            HookNodeId.RENDER_GATE -> cfg.hookRenderGate
            HookNodeId.CONFIG_LOADERS -> cfg.hookConfigLoaders
            HookNodeId.GUESS_PREFETCH_BLOCK -> cfg.hookBlockGuessPrefetch
            HookNodeId.GLOBAL_DOWNGRADE -> cfg.hookGlobalDowngrade
            HookNodeId.FALLBACK_CARDS -> cfg.hookFallbackCards
            HookNodeId.DISABLE_PULL_REFRESH -> cfg.hookDisablePullRefresh
        }
    }
}
