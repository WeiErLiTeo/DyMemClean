package com.dyclean.searchmid.hostui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dyclean.searchmid.hook.HostRuntime
import com.dyclean.searchmid.hook.SafeToast
import com.dyclean.searchmid.model.FloatingMode
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.ModuleConfig
import java.lang.ref.WeakReference
import kotlin.math.abs

/**
 * 抖音寄生全屏沉浸式二级设置页（100% 复刻抖音原生设置页面质感）。
 *
 * - 无边框 MATCH_PARENT × MATCH_PARENT 全屏窗口，继承宿主状态栏/导航栏颜色与亮暗图标位；
 * - 右侧滑入/滑出转场动画 + 左侧边缘右滑手势关闭 + 物理返回关闭；
 * - 全部控件优先使用宿主原生 DuxTextTitleBar/TextTitleBar 与 CommonItemView，并从当前 Activity 实时采样皮肤与卡片样式。
 */
internal object DouyinSettingsPage {

    private const val TAG = "HOSTUI_PAGE"
    private var showingRef: WeakReference<SlidePageDialog>? = null
    private var subShowingRef: WeakReference<SlidePageDialog>? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun show(activity: Activity, onDismissed: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val existing = showingRef?.get()
        if (existing != null && existing.isShowing) return

        runCatching {
            val style = DouyinStyleSampler.sample(activity)
            val dialog = SlidePageDialog(activity, style, title = "DySearchClean")
            var runtimeListener: (() -> Unit)? = null

            val rootColumn = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            // ---- 状态句柄集合（用于增量刷新） ----
            lateinit var searchMasterSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var hookSubpageRow: DouyinStyleSampler.NavRowHandle
            lateinit var rescanRow: DouyinStyleSampler.NavRowHandle

            lateinit var commentMasterSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var commentLiveSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var commentVideoSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var iconTunerRow: DouyinStyleSampler.NavRowHandle
            lateinit var debugInfoRow: DouyinStyleSampler.NavRowHandle

            lateinit var leakStatusRow: DouyinStyleSampler.NavRowHandle
            lateinit var leakMasterSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakBlockMiniAppSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakTrimStackSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakHeapAutoSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakStripViewsSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakTelemetrySwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakPitayaSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakAdLuckySwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var leakThresholdRow: DouyinStyleSampler.NavRowHandle

            lateinit var floatingModeRow: DouyinStyleSampler.NavRowHandle
            lateinit var debugToastSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var verboseLogSwitch: DouyinStyleSampler.SwitchRowHandle
            lateinit var footerTv: TextView

            fun refreshUi() {
                runCatching {
                    val cfg = HostRuntime.config
                    val snap = HostRuntime.currentSnapshot()

                    searchMasterSwitch.setChecked(cfg.masterEnabled, animate = false)
                    val enabledHookCount = HookNodeId.entries.count { isNodeEnabled(cfg, it) }
                    hookSubpageRow.setRightText(
                        if (cfg.masterEnabled) "$enabledHookCount/${HookNodeId.entries.size} 启用"
                        else "总开关已暂停"
                    )
                    hookSubpageRow.setEnabledVisual(cfg.masterEnabled)
                    rescanRow.setRightText(snap.resolveSource.ifBlank { "点击重扫" })

                    commentMasterSwitch.setChecked(cfg.commentSaveEnabled, animate = false)
                    commentLiveSwitch.setChecked(cfg.commentShowLiveBtn, animate = false)
                    commentVideoSwitch.setChecked(cfg.commentShowVideoBtn, animate = false)
                    commentLiveSwitch.setEnabledVisual(cfg.commentSaveEnabled)
                    commentVideoSwitch.setEnabledVisual(cfg.commentSaveEnabled)
                    iconTunerRow.setEnabledVisual(cfg.commentSaveEnabled)
                    iconTunerRow.setRightText(formatIconTunerSummary(cfg))

                    val hasDebugInfo = snap.commentIconDebugInfo.isNotBlank()
                    debugInfoRow.setRightText(if (hasDebugInfo) "查看详情" else "暂无数据")

                    val (usedMb, maxMb) = resolveHeapMb(snap.javaHeapUsedMb, snap.javaHeapMaxMb)
                    leakStatusRow.setDescText(
                        "Java 堆 $usedMb/$maxMb MB · 拦预热 ${snap.miniAppPreloadsBlocked} · " +
                            "拦遥测/AI ${snap.perfTasksBlocked} · 剥离View ${snap.viewsStripped}"
                    )
                    leakMasterSwitch.setChecked(cfg.leakGuardEnabled, animate = false)
                    leakBlockMiniAppSwitch.setChecked(cfg.blockMiniAppPreload, animate = false)
                    leakTrimStackSwitch.setChecked(cfg.trimStackEnabled, animate = false)
                    leakHeapAutoSwitch.setChecked(cfg.heapAutoTrimEnabled, animate = false)
                    leakStripViewsSwitch.setChecked(cfg.stripDestroyedViews, animate = false)
                    leakTelemetrySwitch.setChecked(cfg.disableTelemetryMonitors, animate = false)
                    leakPitayaSwitch.setChecked(cfg.disablePitayaAndHeavyPreload, animate = false)
                    leakAdLuckySwitch.setChecked(cfg.disableAdAndLuckyPreload, animate = false)
                    leakBlockMiniAppSwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakTrimStackSwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakHeapAutoSwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakStripViewsSwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakTelemetrySwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakPitayaSwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakAdLuckySwitch.setEnabledVisual(cfg.leakGuardEnabled)
                    leakThresholdRow.setEnabledVisual(cfg.leakGuardEnabled)
                    leakThresholdRow.setRightText("${cfg.maxNestedStackDepth} 层 / ${cfg.heapWarnThresholdMb}M")

                    floatingModeRow.setRightText(cfg.floatingMode.label)
                    debugToastSwitch.setChecked(cfg.debugToastEnabled, animate = false)
                    verboseLogSwitch.setChecked(cfg.verboseLogEnabled, animate = false)

                    val verName = snap.hostVersionName.ifBlank { "未知" }
                    val bridgeState = HostRuntime.getBridgeStatusText()
                    footerTv.text = "DySearchClean · 抖音 $verName (${snap.hostVersionCode}) · $bridgeState"
                }
            }

            // ---- 分组 1：搜索页净化 ----
            rootColumn.addView(DouyinStyleSampler.createSectionHeader(activity, style, "搜索页净化"))
            val searchCard = DouyinStyleSampler.createCardContainer(activity, style)

            searchMasterSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "搜索净化总开关",
                desc = "保留搜索历史全部功能，彻底去除推荐条、猜你想搜与双列瀑布流",
                initialChecked = HostRuntime.config.masterEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(masterEnabled = checked) }
                refreshUi()
                showToast(activity, if (checked) "搜索页净化已开启" else "搜索页净化已暂停")
            }

            hookSubpageRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "7 项细粒度 Hook 开关",
                desc = "按节点独立控制全原生并轨、渲染裁剪、预请求阻断与兜底项",
                rightText = ""
            ) {
                showHookNodesSubPage(activity, style) {
                    refreshUi()
                }
            }

            rescanRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "立即重扫特征",
                desc = "抖音更新后若个别节点未定位，可手动触发一次重新扫描",
                rightText = "点击重扫"
            ) {
                HostRuntime.updateConfig { it.copy(forceRescanToken = System.currentTimeMillis()) }
                refreshUi()
                showToast(activity, "已下发重扫指令，下次进入搜索页生效", force = true)
            }

            addCardRows(activity, style, searchCard, listOf(
                searchMasterSwitch.view,
                hookSubpageRow.view,
                rescanRow.view
            ))
            rootColumn.addView(searchCard)

            // ---- 分组 2：评论区实况保存 ----
            rootColumn.addView(DouyinStyleSampler.createSectionHeader(activity, style, "评论区实况保存"))
            val commentCard = DouyinStyleSampler.createCardContainer(activity, style)

            commentMasterSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "实况保存总开关",
                desc = "长按评论区动图或实况照片时自动注入无水印保存入口",
                initialChecked = HostRuntime.config.commentSaveEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(commentSaveEnabled = checked) }
                refreshUi()
                showToast(activity, if (checked) "评论区实况保存已开启" else "评论区实况保存已关闭")
            }

            commentLiveSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "显示「实况」快捷按钮",
                desc = "合成为系统相册可识别的动态实况照片（Motion Photo）",
                initialChecked = HostRuntime.config.commentShowLiveBtn
            ) { checked ->
                HostRuntime.updateConfig { it.copy(commentShowLiveBtn = checked) }
                refreshUi()
            }

            commentVideoSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "显示「视频」快捷按钮",
                desc = "直接提取保存评论区实况照片内含的 MP4 视频流",
                initialChecked = HostRuntime.config.commentShowVideoBtn
            ) { checked ->
                HostRuntime.updateConfig { it.copy(commentShowVideoBtn = checked) }
                refreshUi()
            }

            iconTunerRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "图标尺寸与水平对齐微调",
                desc = "调整长按保存栏图标大小（0=自动）与水平偏移量",
                rightText = formatIconTunerSummary(HostRuntime.config)
            ) {
                DouyinActionSheet.showCommentIconTuner(activity, style) {
                    refreshUi()
                }
            }

            debugInfoRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "图标布局调试信息查看",
                desc = "查看最近一次注入量取的原生槽位规格与偏移校验",
                rightText = "查看详情"
            ) {
                DouyinActionSheet.showDebugInfoSheet(activity, style)
            }

            addCardRows(activity, style, commentCard, listOf(
                commentMasterSwitch.view,
                commentLiveSwitch.view,
                commentVideoSwitch.view,
                iconTunerRow.view,
                debugInfoRow.view
            ))
            rootColumn.addView(commentCard)

            // ---- 分组 3：防套娃与内存护卫 ----
            rootColumn.addView(DouyinStyleSampler.createSectionHeader(activity, style, "防套娃与内存护卫"))
            val leakCard = DouyinStyleSampler.createCardContainer(activity, style)

            val initSnap = HostRuntime.currentSnapshot()
            val (initUsed, initMax) = resolveHeapMb(initSnap.javaHeapUsedMb, initSnap.javaHeapMaxMb)
            leakStatusRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "当前内存水位",
                desc = "Java 堆 $initUsed/$initMax MB · 套娃栈 ${initSnap.nestedStackDepth} 层 · " +
                    "拦预热 ${initSnap.miniAppPreloadsBlocked} 次 · 裁页 ${initSnap.activitiesTrimmed} 次",
                rightText = "立即放水"
            ) {
                val (beforeMb, afterMb) = HostRuntime.triggerManualMemoryTrim()
                refreshUi()
                val freed = (beforeMb - afterMb).coerceAtLeast(0)
                val msg = if (freed > 0) {
                    "内存放水完成：${beforeMb}MB → ${afterMb}MB（释放 ${freed}MB）"
                } else {
                    "内存放水完成：${beforeMb}MB → ${afterMb}MB"
                }
                showToast(activity, msg, force = true)
            }

            leakMasterSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "内存护卫总开关",
                desc = "统筹拦截小程序后台偷跑预热、控制套娃深度与自动放水保护",
                initialChecked = HostRuntime.config.leakGuardEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(leakGuardEnabled = checked) }
                refreshUi()
                showToast(activity, if (checked) "防套娃内存护卫已开启" else "防套娃内存护卫已关闭")
            }

            leakBlockMiniAppSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "拦截 :miniappX 后台预热",
                desc = "阻止宿主后台悄悄拉起小程序预加载进程，用户主动点击打开不受影响",
                initialChecked = HostRuntime.config.blockMiniAppPreload
            ) { checked ->
                HostRuntime.updateConfig { it.copy(blockMiniAppPreload = checked) }
                refreshUi()
            }

            leakTrimStackSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "搜索/详情套娃栈自动裁剪",
                desc = "超出层数限制自动回收最老的非前台搜索与详情页，绝不误杀首页与设置页",
                initialChecked = HostRuntime.config.trimStackEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(trimStackEnabled = checked) }
                refreshUi()
            }

            leakHeapAutoSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "Java 堆自动放水阀",
                desc = "切页达到警戒/高压水位时自动清理全通道缓存并归还 Native 物理页",
                initialChecked = HostRuntime.config.heapAutoTrimEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(heapAutoTrimEnabled = checked) }
                refreshUi()
            }

            leakStripViewsSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "僵尸页 View 树剥离 & 退后台放水",
                desc = "二级页销毁后主动拆解离屏视图与图片引用，退后台自动深度归还内存",
                initialChecked = HostRuntime.config.stripDestroyedViews
            ) { checked ->
                HostRuntime.updateConfig { it.copy(stripDestroyedViews = checked) }
                refreshUi()
            }

            leakTelemetrySwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "屏蔽遥测监控 & 静音 ALog 写盘",
                desc = "拦截 Raphael/Scalpel/CPU 等后台监控并静音低级日志（重启抖音生效）",
                initialChecked = HostRuntime.config.disableTelemetryMonitors
            ) { checked ->
                HostRuntime.updateConfig { it.copy(disableTelemetryMonitors = checked) }
                refreshUi()
            }

            leakPitayaSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "禁用 Pitaya 端智能 & 冷启重预载",
                desc = "阻止冷启拉起本地 AI 推理、33MB 特效库及多闪预载（重启抖音生效）",
                initialChecked = HostRuntime.config.disablePitayaAndHeavyPreload
            ) { checked ->
                HostRuntime.updateConfig { it.copy(disablePitayaAndHeavyPreload = checked) }
                refreshUi()
            }

            leakAdLuckySwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "拦截开屏/信息流广告预载与金币促活",
                desc = "掐断后台广告预热与 LuckyDog 金币常驻轮询任务（重启抖音生效）",
                initialChecked = HostRuntime.config.disableAdAndLuckyPreload
            ) { checked ->
                HostRuntime.updateConfig { it.copy(disableAdAndLuckyPreload = checked) }
                refreshUi()
            }

            leakThresholdRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "套娃层数与放水阈值",
                desc = "调整最大保留层数（2~5 层）及警戒/高压放水触发内存水位",
                rightText = "${HostRuntime.config.maxNestedStackDepth} 层 / ${HostRuntime.config.heapWarnThresholdMb}M"
            ) {
                DouyinActionSheet.showMemoryGuardTuner(activity, style) {
                    refreshUi()
                }
            }

            addCardRows(activity, style, leakCard, listOf(
                leakStatusRow.view,
                leakMasterSwitch.view,
                leakBlockMiniAppSwitch.view,
                leakTrimStackSwitch.view,
                leakHeapAutoSwitch.view,
                leakStripViewsSwitch.view,
                leakTelemetrySwitch.view,
                leakPitayaSwitch.view,
                leakAdLuckySwitch.view,
                leakThresholdRow.view
            ))
            rootColumn.addView(leakCard)

            // ---- 分组 4：调试与联动 ----
            rootColumn.addView(DouyinStyleSampler.createSectionHeader(activity, style, "调试与联动"))
            val debugCard = DouyinStyleSampler.createCardContainer(activity, style)

            floatingModeRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "悬浮调试球模式",
                desc = "免系统悬浮窗权限，直接在抖音内显示可拖动实时状态球",
                rightText = HostRuntime.config.floatingMode.label
            ) {
                val options = listOf(
                    DouyinActionSheet.ChoiceOption(
                        FloatingMode.OFF,
                        FloatingMode.OFF.label,
                        "不在抖音页面内显示调试悬浮球"
                    ),
                    DouyinActionSheet.ChoiceOption(
                        FloatingMode.SEARCH_ONLY,
                        FloatingMode.SEARCH_ONLY.label,
                        "仅在打开搜索页面时显示，不打扰日常刷视频"
                    ),
                    DouyinActionSheet.ChoiceOption(
                        FloatingMode.ALWAYS,
                        FloatingMode.ALWAYS.label,
                        "在抖音各个页面常驻悬浮球，方便随时查看日志"
                    )
                )
                DouyinActionSheet.showSingleChoice(
                    activity = activity,
                    style = style,
                    title = "悬浮调试球模式",
                    subtitle = "选择调试悬浮球在抖音宿主中的显示范围",
                    options = options,
                    selectedValue = HostRuntime.config.floatingMode
                ) { chosen ->
                    HostRuntime.updateConfig { it.copy(floatingMode = chosen) }
                    refreshUi()
                }
            }

            debugToastSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "调试 Toast 开关",
                desc = "命中净化或完成保存时弹出防刷屏轻量提示",
                initialChecked = HostRuntime.config.debugToastEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(debugToastEnabled = checked) }
                refreshUi()
            }

            verboseLogSwitch = DouyinStyleSampler.createSwitchRow(
                activity = activity,
                style = style,
                title = "详细日志开关",
                desc = "记录版本号、容器进入与特征解析细节供排查定位",
                initialChecked = HostRuntime.config.verboseLogEnabled
            ) { checked ->
                HostRuntime.updateConfig { it.copy(verboseLogEnabled = checked) }
                refreshUi()
            }

            val openAppRow = DouyinStyleSampler.createNavRow(
                activity = activity,
                style = style,
                title = "打开 DySearchClean 本体 App",
                desc = "查看 Bento 状态面板、实时日志流与外观主题配置",
                rightText = "前往主界面"
            ) {
                HostRuntime.openModuleApp(activity)
            }

            addCardRows(activity, style, debugCard, listOf(
                floatingModeRow.view,
                debugToastSwitch.view,
                verboseLogSwitch.view,
                openAppRow.view
            ))
            rootColumn.addView(debugCard)

            // 底部版本信息落款（非正常连接时点击可触发防抖手动重试）
            footerTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(style.secondaryTextColor)
                gravity = Gravity.CENTER
                setPadding(
                    DouyinStyleSampler.dp(activity, 16f),
                    DouyinStyleSampler.dp(activity, 18f),
                    DouyinStyleSampler.dp(activity, 16f),
                    DouyinStyleSampler.dp(activity, 8f)
                )
                setOnClickListener {
                    if (!HostRuntime.isProviderAvailable()) {
                        val started = HostRuntime.retryBridgeSyncFromUser()
                        showToast(
                            activity,
                            if (started) "已发起本体同步重试…" else "同步冷却中，请稍后再试",
                            force = true
                        )
                        refreshUi()
                    }
                }
            }
            rootColumn.addView(footerTv)

            refreshUi()

            val listener: () -> Unit = {
                if (dialog.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                    refreshUi()
                }
            }
            runtimeListener = listener
            HostRuntime.addListener(listener)

            dialog.setBodyView(rootColumn)
            dialog.setOnDismissListener {
                runtimeListener?.let { HostRuntime.removeListener(it) }
                showingRef = null
                runCatching { onDismissed() }
            }
            showingRef = WeakReference(dialog)
            dialog.show()
        }.onFailure {
            HostRuntime.recordError(TAG, "显示全屏寄生设置页失败", it)
        }
    }

    /**
     * 全屏二级子页：7 项细粒度 Hook 开关。
     */
    private fun showHookNodesSubPage(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        onClosed: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val existing = subShowingRef?.get()
        if (existing != null && existing.isShowing) return

        runCatching {
            val subDialog = SlidePageDialog(activity, style, title = "7 项细粒度 Hook 开关")
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            val coreNodes = HookNodeId.entries.filter { it.isCore }
            val fallbackNodes = HookNodeId.entries.filter { !it.isCore }

            fun buildNodeGroup(header: String, nodes: List<HookNodeId>) {
                container.addView(DouyinStyleSampler.createSectionHeader(activity, style, header))
                val card = DouyinStyleSampler.createCardContainer(activity, style)
                val rows = nodes.map { node ->
                    val snapStatus = HostRuntime.currentSnapshot().nodeStatuses[node]
                    val stateSuffix = snapStatus?.state?.label?.let { " · $it" } ?: ""
                    val row = DouyinStyleSampler.createSwitchRow(
                        activity = activity,
                        style = style,
                        title = "${node.title}$stateSuffix",
                        desc = node.plainDesc,
                        initialChecked = isNodeEnabled(HostRuntime.config, node)
                    ) { checked ->
                        HostRuntime.updateConfig { cfg -> setNodeEnabled(cfg, node, checked) }
                    }
                    row.setEnabledVisual(HostRuntime.config.masterEnabled)
                    row.view
                }
                addCardRows(activity, style, card, rows)
                container.addView(card)
            }

            buildNodeGroup("核心拦截通道", coreNodes)
            buildNodeGroup("兜底与交互保险", fallbackNodes)

            val tipTv = TextView(activity).apply {
                text = "注：「全原生通道并轨」切换后需重启抖音生效；其余渲染裁剪与网络阻断开关即时生效。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(style.secondaryTextColor)
                setPadding(
                    style.sectionPaddingStart,
                    DouyinStyleSampler.dp(activity, 12f),
                    style.sectionPaddingStart,
                    DouyinStyleSampler.dp(activity, 8f)
                )
            }
            container.addView(tipTv)

            subDialog.setBodyView(container)
            subDialog.setOnDismissListener {
                subShowingRef = null
                runCatching { onClosed() }
            }
            subShowingRef = WeakReference(subDialog)
            subDialog.show()
        }.onFailure {
            HostRuntime.recordError(TAG, "打开 7 项细粒度 Hook 子页失败", it)
        }
    }

    private fun addCardRows(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        card: LinearLayout,
        rows: List<View>
    ) {
        rows.forEachIndexed { index, view ->
            card.addView(view)
            if (index < rows.lastIndex) {
                card.addView(DouyinStyleSampler.createCardDivider(activity, style))
            }
        }
    }

    private fun formatIconTunerSummary(cfg: ModuleConfig): String {
        val sz = if (cfg.commentIconSizeDp <= 0) "自动" else "${cfg.commentIconSizeDp}dp"
        val off = if (cfg.commentIconOffsetDp == 0) "0dp" else String.format("%+ddp", cfg.commentIconOffsetDp)
        return "$sz · $off"
    }

    private fun resolveHeapMb(snapUsedMb: Int, snapMaxMb: Int): Pair<Int, Int> {
        if (snapMaxMb > 0) return snapUsedMb to snapMaxMb
        val rt = Runtime.getRuntime()
        val used = ((rt.totalMemory() - rt.freeMemory()) / 1048576L).toInt().coerceAtLeast(0)
        val max = (rt.maxMemory() / 1048576L).toInt().coerceAtLeast(0)
        return used to max
    }

    private fun isNodeEnabled(cfg: ModuleConfig, node: HookNodeId): Boolean = when (node) {
        HookNodeId.ALL_NATIVE_SWITCH -> cfg.hookAllNativeSwitch
        HookNodeId.RENDER_GATE -> cfg.hookRenderGate
        HookNodeId.CONFIG_LOADERS -> cfg.hookConfigLoaders
        HookNodeId.GUESS_PREFETCH_BLOCK -> cfg.hookBlockGuessPrefetch
        HookNodeId.GLOBAL_DOWNGRADE -> cfg.hookGlobalDowngrade
        HookNodeId.FALLBACK_CARDS -> cfg.hookFallbackCards
        HookNodeId.DISABLE_PULL_REFRESH -> cfg.hookDisablePullRefresh
    }

    private fun setNodeEnabled(cfg: ModuleConfig, node: HookNodeId, enabled: Boolean): ModuleConfig = when (node) {
        HookNodeId.ALL_NATIVE_SWITCH -> cfg.copy(hookAllNativeSwitch = enabled)
        HookNodeId.RENDER_GATE -> cfg.copy(hookRenderGate = enabled)
        HookNodeId.CONFIG_LOADERS -> cfg.copy(hookConfigLoaders = enabled)
        HookNodeId.GUESS_PREFETCH_BLOCK -> cfg.copy(hookBlockGuessPrefetch = enabled)
        HookNodeId.GLOBAL_DOWNGRADE -> cfg.copy(hookGlobalDowngrade = enabled)
        HookNodeId.FALLBACK_CARDS -> cfg.copy(hookFallbackCards = enabled)
        HookNodeId.DISABLE_PULL_REFRESH -> cfg.copy(hookDisablePullRefresh = enabled)
    }

    private fun showToast(activity: Activity, msg: String, force: Boolean = false) {
        runCatching {
            SafeToast.show(msg, force)
        }.onFailure {
            runCatching {
                android.widget.Toast.makeText(activity.applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 全屏无边框向右滑出关闭 Dialog（支持状态栏/导航栏同步、右滑入/右滑出与左侧边缘滑动手势）。
     */
    private class SlidePageDialog(
        private val activity: Activity,
        private val style: DouyinStyleSampler.SampledStyle,
        private val title: String
    ) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {

        private val scrimView = View(activity)
        private val pageContainer = LinearLayout(activity)
        private val titleWrapper = LinearLayout(activity)
        private val scrollView = ScrollView(activity)
        private val swipeRoot = SwipeBackContainer(activity)
        private var dismissing = false

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)

            window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    @Suppress("DEPRECATION")
                    statusBarColor = style.statusBarColor
                    @Suppress("DEPRECATION")
                    navigationBarColor = style.navigationBarColor
                }
                syncSystemBarsAppearance(this, style)
            }

            scrimView.setBackgroundColor(Color.BLACK)
            scrimView.alpha = 0f

            pageContainer.orientation = LinearLayout.VERTICAL
            pageContainer.setBackgroundColor(style.pageBgColor)

            // 顶部标题栏容器：自动承接顶部状态栏颜色与 Insets 内边距
            titleWrapper.orientation = LinearLayout.VERTICAL
            titleWrapper.setBackgroundColor(style.titleBarBgColor)
            val titleBar = DouyinStyleSampler.createTitleBar(activity, style, title) {
                dismissAnimated()
            }
            titleWrapper.addView(titleBar)
            pageContainer.addView(
                titleWrapper,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )

            scrollView.isVerticalScrollBarEnabled = false
            scrollView.overScrollMode = View.OVER_SCROLL_ALWAYS
            pageContainer.addView(
                scrollView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )

            swipeRoot.bind(pageContainer, scrimView) {
                dismissAnimated()
            }
            swipeRoot.addView(
                scrimView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            swipeRoot.addView(
                pageContainer,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )

            setContentView(swipeRoot)

            // 适配全面屏状态栏与底部导航栏安全区
            swipeRoot.setOnApplyWindowInsetsListener { _, insets ->
                val topInset: Int
                val bottomInset: Int
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val sys = insets.getInsets(WindowInsets.Type.systemBars())
                    topInset = sys.top
                    bottomInset = sys.bottom
                } else {
                    @Suppress("DEPRECATION")
                    topInset = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    bottomInset = insets.systemWindowInsetBottom
                }
                titleWrapper.setPadding(0, topInset, 0, 0)
                val body = scrollView.getChildAt(0)
                body?.setPadding(
                    body.paddingLeft,
                    body.paddingTop,
                    body.paddingRight,
                    bottomInset + DouyinStyleSampler.dp(activity, 28f)
                )
                insets
            }

            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissAnimated()
                    true
                } else {
                    false
                }
            }
        }

        fun setBodyView(view: View) {
            scrollView.removeAllViews()
            scrollView.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        override fun show() {
            if (activity.isFinishing || activity.isDestroyed) return
            super.show()
            pageContainer.post {
                val w = pageContainer.width.toFloat().takeIf { it > 0f }
                    ?: activity.resources.displayMetrics.widthPixels.toFloat()
                pageContainer.translationX = w
                scrimView.alpha = 0f
                scrimView.animate().alpha(0.24f).setDuration(240L).start()
                pageContainer.animate()
                    .translationX(0f)
                    .setDuration(260L)
                    .setInterpolator(DecelerateInterpolator(2.2f))
                    .start()
            }
        }

        fun dismissAnimated() {
            if (dismissing) return
            dismissing = true
            runCatching {
                val w = pageContainer.width.toFloat().takeIf { it > 0f }
                    ?: activity.resources.displayMetrics.widthPixels.toFloat()
                scrimView.animate().alpha(0f).setDuration(200L).start()
                ObjectAnimator.ofFloat(pageContainer, View.TRANSLATION_X, pageContainer.translationX, w).apply {
                    duration = 220L
                    interpolator = DecelerateInterpolator(1.8f)
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            runCatching { superDismiss() }
                        }
                    })
                    start()
                }
            }.onFailure {
                runCatching { superDismiss() }
            }
        }

        override fun dismiss() {
            if (!dismissing) {
                dismissAnimated()
            }
        }

        private fun superDismiss() {
            if (isShowing) {
                super.dismiss()
            }
        }

        @Suppress("DEPRECATION")
        private fun syncSystemBarsAppearance(window: android.view.Window, style: DouyinStyleSampler.SampledStyle) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val controller = window.insetsController ?: return@runCatching
                    val statusMask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    val navMask = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    controller.setSystemBarsAppearance(if (style.isLightStatusBar) statusMask else 0, statusMask)
                    controller.setSystemBarsAppearance(if (style.isLightNavBar) navMask else 0, navMask)
                } else {
                    var vis = window.decorView.systemUiVisibility
                    vis = if (style.isLightStatusBar) {
                        vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    } else {
                        vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vis = if (style.isLightNavBar) {
                            vis or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                        } else {
                            vis and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                        }
                    }
                    window.decorView.systemUiVisibility = vis
                }
            }
        }
    }

    /**
     * 左侧边缘右滑关闭容器（与抖音原生二级页面侧滑手势一致）。
     */
    private class SwipeBackContainer(context: Context) : FrameLayout(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val edgeZonePx = DouyinStyleSampler.dpF(context, 28f)
        private var targetView: View? = null
        private var scrimView: View? = null
        private var onTriggerBack: (() -> Unit)? = null

        private var tracking = false
        private var edgeActive = false
        private var downX = 0f
        private var downY = 0f
        private var velocityTracker: VelocityTracker? = null

        fun bind(page: View, scrim: View, onBack: () -> Unit) {
            targetView = page
            scrimView = scrim
            onTriggerBack = onBack
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    edgeActive = ev.x <= edgeZonePx
                    tracking = false
                    if (edgeActive) {
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (edgeActive && !tracking) {
                        val dx = ev.x - downX
                        val dy = abs(ev.y - downY)
                        if (dx > touchSlop && dx > dy * 1.3f) {
                            tracking = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    edgeActive = false
                    tracking = false
                    velocityTracker?.recycle()
                    velocityTracker = null
                }
            }
            return super.onInterceptTouchEvent(ev)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!tracking) return super.onTouchEvent(event)
            velocityTracker?.addMovement(event)
            val page = targetView ?: return false
            val w = width.toFloat().coerceAtLeast(1f)

            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val tx = (event.x - downX).coerceIn(0f, w)
                    page.translationX = tx
                    scrimView?.alpha = 0.24f * (1f - tx / w)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    val tx = page.translationX
                    velocityTracker?.recycle()
                    velocityTracker = null
                    tracking = false
                    edgeActive = false

                    if (tx > w * 0.28f || vx > 900f) {
                        onTriggerBack?.invoke()
                    } else {
                        scrimView?.animate()?.alpha(0.24f)?.setDuration(180L)?.start()
                        page.animate()
                            .translationX(0f)
                            .setDuration(180L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                }
            }
            return true
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            velocityTracker?.recycle()
            velocityTracker = null
        }
    }
}
