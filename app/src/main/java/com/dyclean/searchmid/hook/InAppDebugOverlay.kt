package com.dyclean.searchmid.hook

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.dyclean.searchmid.model.FloatingMode
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.HookNodeState
import com.dyclean.searchmid.model.LogEntry
import com.dyclean.searchmid.model.LogLevel
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Zero-permission in-app debug floating ball & inspection panel for LSPosed / LSPatch.
 * Attaches directly to the active Activity's DecorView without requiring SYSTEM_ALERT_WINDOW.
 */
object InAppDebugOverlay {
    private const val OVERLAY_TAG = "dyclean_inapp_debug_overlay_root"

    private val installed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val searchActivityIds = Collections.synchronizedSet(mutableSetOf<Int>())

    @Volatile
    private var currentActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var panelExpanded: Boolean = false

    @Volatile
    private var logFilter: LogLevel? = null

    @Volatile
    private var savedBallYRatio: Float = 0.36f

    @Volatile
    private var dockRight: Boolean = true

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun install(app: Application) {
        if (!installed.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                currentActivityRef = WeakReference(activity)
                HostRuntime.syncConfigFromProvider(force = false)
                mainHandler.post { refreshOverlay(activity) }
            }

            override fun onActivityPaused(activity: Activity) {
                if (currentActivityRef?.get() === activity) {
                    panelExpanded = false
                    mainHandler.post { removeOverlayFrom(activity) }
                }
            }

            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                searchActivityIds.remove(System.identityHashCode(activity))
                removeOverlayFrom(activity)
            }
        })

        HostRuntime.addListener {
            mainHandler.post {
                val act = currentActivityRef?.get()
                if (act != null && !act.isFinishing && !act.isDestroyed) {
                    refreshOverlay(act)
                }
            }
        }
    }

    fun markSearchPageActive(activity: Activity) {
        searchActivityIds.add(System.identityHashCode(activity))
        currentActivityRef = WeakReference(activity)
        mainHandler.post { refreshOverlay(activity) }
    }

    private fun shouldShowOn(activity: Activity): Boolean {
        val mode = HostRuntime.config.floatingMode
        return when (mode) {
            FloatingMode.OFF -> false
            FloatingMode.ALWAYS -> true
            FloatingMode.SEARCH_ONLY -> {
                val id = System.identityHashCode(activity)
                if (searchActivityIds.contains(id)) return true
                val name = activity.javaClass.name.lowercase(Locale.US)
                name.contains("search") || name.contains("discover")
            }
        }
    }

    private fun refreshOverlay(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!shouldShowOn(activity)) {
            removeOverlayFrom(activity)
            return
        }
        val decor = activity.window?.decorView as? ViewGroup ?: return
        var root = decor.findViewWithTag<FrameLayout>(OVERLAY_TAG)
        if (root == null) {
            root = FrameLayout(activity).apply {
                tag = OVERLAY_TAG
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            decor.addView(root)
        }
        root.removeAllViews()
        if (panelExpanded) {
            root.addView(buildDebugPanel(activity))
        } else {
            root.addView(buildFloatingBall(activity, decor))
        }
    }

    private fun removeOverlayFrom(activity: Activity) {
        runCatching {
            val decor = activity.window?.decorView as? ViewGroup ?: return
            val existing = decor.findViewWithTag<View>(OVERLAY_TAG) ?: return
            decor.removeView(existing)
        }
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    private fun resolveOverallDotColor(): Int {
        val snap = HostRuntime.currentSnapshot()
        if (!HostRuntime.config.masterEnabled) return Color.parseColor("#94A3B8")
        if (snap.errorCount > 0) return Color.parseColor("#F87171")
        val coreOk = HookNodeId.entries.filter { it.isCore }.all { id ->
            val st = snap.nodeStatuses[id]?.state
            st == HookNodeState.HOOKED || st == HookNodeState.DISABLED
        }
        return if (coreOk) Color.parseColor("#2EE6A6") else Color.parseColor("#F59E0B")
    }

    private fun buildFloatingBall(activity: Activity, decor: ViewGroup): View {
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val hPad = dp(activity, 12)
            val vPad = dp(activity, 8)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = dp(activity, 8).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 24).toFloat()
                setColor(Color.parseColor("#E6101B26"))
                setStroke(dp(activity, 1), Color.parseColor("#4D2EE6A6"))
            }
        }

        val dot = View(activity).apply {
            val s = dp(activity, 8)
            layoutParams = LinearLayout.LayoutParams(s, s).apply {
                marginEnd = dp(activity, 6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(resolveOverallDotColor())
            }
        }

        val label = TextView(activity).apply {
            text = "净"
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }

        pill.addView(dot)
        pill.addView(label)

        val dm = activity.resources.displayMetrics
        val margin = dp(activity, 12)
        val initialTop = (dm.heightPixels * savedBallYRatio).toInt().coerceIn(dp(activity, 72), dm.heightPixels - dp(activity, 140))

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            topMargin = initialTop
            leftMargin = if (dockRight) dm.widthPixels - dp(activity, 68) else margin
        }
        pill.layoutParams = lp

        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startLeft = 0
        var startTop = 0
        var dragging = false

        pill.setOnTouchListener { v, event ->
            val parentW = (decor.width.takeIf { it > 0 } ?: dm.widthPixels)
            val parentH = (decor.height.takeIf { it > 0 } ?: dm.heightPixels)
            val params = v.layoutParams as FrameLayout.LayoutParams
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startLeft = params.leftMargin
                    startTop = params.topMargin
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxLeft = (parentW - v.width - margin).coerceAtLeast(margin)
                        val maxTop = (parentH - v.height - dp(activity, 48)).coerceAtLeast(dp(activity, 56))
                        params.leftMargin = (startLeft + dx.toInt()).coerceIn(margin, maxLeft)
                        params.topMargin = (startTop + dy.toInt()).coerceIn(dp(activity, 56), maxTop)
                        v.layoutParams = params
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        panelExpanded = true
                        refreshOverlay(activity)
                    } else {
                        val center = params.leftMargin + v.width / 2
                        dockRight = center >= parentW / 2
                        params.leftMargin = if (dockRight) (parentW - v.width - margin).coerceAtLeast(margin) else margin
                        savedBallYRatio = (params.topMargin.toFloat() / parentH.toFloat()).coerceIn(0.1f, 0.85f)
                        v.layoutParams = params
                    }
                    true
                }
                else -> false
            }
        }
        return pill
    }

    private fun buildDebugPanel(activity: Activity): View {
        val backdrop = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#8804080E"))
            isClickable = true
            setOnClickListener {
                panelExpanded = false
                refreshOverlay(activity)
            }
        }

        val dm = activity.resources.displayMetrics
        val cardWidth = (dm.widthPixels * 0.92f).toInt().coerceAtMost(dp(activity, 460))
        val cardMaxHeight = (dm.heightPixels * 0.78f).toInt()

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 18).toFloat()
                setColor(Color.parseColor("#F50E1722"))
                setStroke(dp(activity, 1), Color.parseColor("#3338BDF8"))
            }
            layoutParams = FrameLayout.LayoutParams(cardWidth, FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
        }

        val snap = HostRuntime.currentSnapshot()
        val cfg = HostRuntime.config

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "DySearchClean · 调试面板"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(activity).apply {
            text = "抖音 ${snap.hostVersionName.ifBlank { "未知" }} (${snap.hostVersionCode}) · ${snap.resolveSource}"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        val closeBtn = TextView(activity).apply {
            text = "收起"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(activity, 10), dp(activity, 6), dp(activity, 10), dp(activity, 6))
            background = pillBg(activity, "#1E293B", "#334155")
            setOnClickListener {
                panelExpanded = false
                refreshOverlay(activity)
            }
        }
        header.addView(titleCol)
        header.addView(closeBtn)
        card.addView(header)

        val statsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(activity, 10)
            }
        }
        statsRow.addView(metricPill(activity, "净化命中", "${snap.purifyHits}", "#2EE6A6"))
        statsRow.addView(metricPill(activity, "拦预请求", "${snap.blockedPrefetches}", "#38BDF8"))
        statsRow.addView(metricPill(activity, "媒体保存", "${snap.mediaSaveHits}", "#A78BFA"))
        statsRow.addView(metricPill(activity, "报错", "${snap.errorCount}", if (snap.errorCount > 0) "#F87171" else "#94A3B8"))
        card.addView(statsRow)

        val heapColor = when {
            snap.javaHeapUsedMb >= cfg.heapCriticalThresholdMb -> "#F87171"
            snap.javaHeapUsedMb >= cfg.heapWarnThresholdMb -> "#F59E0B"
            else -> "#2EE6A6"
        }
        val memRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(activity, 6)
            }
        }
        val heapText = if (snap.javaHeapMaxMb > 0) "${snap.javaHeapUsedMb}/${snap.javaHeapMaxMb}M" else "${snap.javaHeapUsedMb}M"
        memRow.addView(metricPill(activity, "Java 堆", heapText, heapColor))
        memRow.addView(metricPill(activity, "套娃栈", "${snap.nestedStackDepth}/${cfg.maxNestedStackDepth}", "#38BDF8"))
        memRow.addView(metricPill(activity, "拦小程序", "${snap.miniAppPreloadsBlocked}", "#F59E0B"))
        memRow.addView(metricPill(activity, "累计回收", "${snap.totalHeapFreedMb}M", "#2EE6A6"))
        card.addView(memRow)

        val nodeScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(activity, 10)
            }
        }
        val nodeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        HookNodeId.entries.forEach { nodeId ->
            val st = snap.nodeStatuses[nodeId]?.state ?: HookNodeState.PENDING
            val badgeColor = when (st) {
                HookNodeState.HOOKED -> "#2EE6A6"
                HookNodeState.DISABLED -> "#94A3B8"
                HookNodeState.NOT_FOUND -> "#F59E0B"
                HookNodeState.ERROR -> "#F87171"
                HookNodeState.PENDING -> "#64748B"
            }
            nodeRow.addView(TextView(activity).apply {
                text = "● ${nodeId.shortTitle}"
                setTextColor(Color.parseColor(badgeColor))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4))
                background = pillBg(activity, "#162230", "#26374A")
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(activity, 6) }
            })
        }
        nodeScroll.addView(nodeRow)
        card.addView(nodeScroll)

        val toggleRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(activity, 10) }
        }
        toggleRow1.addView(hotToggleButton(activity, "净化总开关", cfg.masterEnabled) {
            HostRuntime.updateConfig { it.copy(masterEnabled = !it.masterEnabled) }
            SafeToast.show(if (HostRuntime.config.masterEnabled) "已开启搜索净化" else "已暂停搜索净化", force = true)
        })
        toggleRow1.addView(hotToggleButton(activity, "评论实况保存", cfg.commentSaveEnabled) {
            HostRuntime.updateConfig { it.copy(commentSaveEnabled = !it.commentSaveEnabled) }
            SafeToast.show(if (HostRuntime.config.commentSaveEnabled) "已开启评论保存" else "已暂停评论保存", force = true)
        })
        card.addView(toggleRow1)

        val toggleRow2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(activity, 6) }
        }
        toggleRow2.addView(hotToggleButton(activity, "阻断猜搜预请求", cfg.hookBlockGuessPrefetch) {
            HostRuntime.updateConfig { it.copy(hookBlockGuessPrefetch = !it.hookBlockGuessPrefetch) }
        })
        toggleRow2.addView(hotToggleButton(activity, "Toast 提示", cfg.debugToastEnabled) {
            HostRuntime.updateConfig { it.copy(debugToastEnabled = !it.debugToastEnabled) }
        })
        card.addView(toggleRow2)

        val filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(activity, 10) }
        }
        filterRow.addView(filterChip(activity, "全部", logFilter == null) {
            logFilter = null
            refreshOverlay(activity)
        })
        filterRow.addView(filterChip(activity, "命中", logFilter == LogLevel.HIT) {
            logFilter = LogLevel.HIT
            refreshOverlay(activity)
        })
        filterRow.addView(filterChip(activity, "报错", logFilter == LogLevel.ERROR) {
            logFilter = LogLevel.ERROR
            refreshOverlay(activity)
        })
        card.addView(filterRow)

        val allLogs = HostRuntime.getMemoryLogs()
        val filteredLogs = if (logFilter == null) allLogs else allLogs.filter { it.level == logFilter }
        val logContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8))
        }
        if (filteredLogs.isEmpty()) {
            logContainer.addView(TextView(activity).apply {
                text = "暂无匹配日志，进入一次抖音搜索页或评论区后会自动刷新"
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            })
        } else {
            filteredLogs.take(40).forEach { entry ->
                logContainer.addView(buildLogLine(activity, entry))
            }
        }
        val logScroll = ScrollView(activity).apply {
            background = pillBg(activity, "#091018", "#1E293B", radiusDp = 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (cardMaxHeight * 0.40f).toInt().coerceIn(dp(activity, 140), dp(activity, 260))
            ).apply { topMargin = dp(activity, 8) }
            addView(logContainer)
        }
        card.addView(logScroll)

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(activity, 10) }
        }
        actionRow.addView(actionButton(activity, "回收", "#143D33", "#2EE6A6") {
            val (beforeMb, afterMb) = HostRuntime.triggerManualMemoryTrim()
            val freed = (beforeMb - afterMb).coerceAtLeast(0)
            SafeToast.show("已回收 ${beforeMb}MB -> ${afterMb}MB（释放 ${freed}MB）", force = true)
            refreshOverlay(activity)
        })
        actionRow.addView(actionButton(activity, "复制日志", "#1E3A5F", "#E0F2FE") {
            copyLogsToClipboard(activity, allLogs)
        })
        actionRow.addView(actionButton(activity, "清空", "#1E293B", "#CBD5E1") {
            HostRuntime.clearLogs()
        })
        actionRow.addView(actionButton(activity, "隐藏浮球", "#3B1D24", "#FCA5A5") {
            panelExpanded = false
            HostRuntime.updateConfig { it.copy(floatingMode = FloatingMode.OFF) }
            SafeToast.show("已隐藏悬浮球，可在设置页重新开启", force = true)
        })
        card.addView(actionRow)

        backdrop.addView(card)
        return backdrop
    }

    private fun buildLogLine(activity: Activity, entry: LogEntry): View {
        val levelColor = when (entry.level) {
            LogLevel.HIT -> "#2EE6A6"
            LogLevel.ERROR -> "#F87171"
            LogLevel.WARN -> "#F59E0B"
            LogLevel.INFO -> "#94A3B8"
        }
        val ts = synchronized(timeFmt) { timeFmt.format(Date(entry.timestamp)) }
        val textContent = buildString {
            append("[$ts][${entry.level.label}] ${entry.summary}")
            if (entry.detail.isNotBlank()) {
                append("\n  ").append(entry.detail)
            }
        }
        return TextView(activity).apply {
            text = textContent
            setTextColor(Color.parseColor(levelColor))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(activity, 3), 0, dp(activity, 5))
        }
    }

    private fun metricPill(activity: Activity, title: String, value: String, valueColor: String): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(activity, 6), dp(activity, 6), dp(activity, 6), dp(activity, 6))
            background = pillBg(activity, "#14202E", "#223244", radiusDp = 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 5)
            }
            addView(TextView(activity).apply {
                text = value
                setTextColor(Color.parseColor(valueColor))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(TextView(activity).apply {
                text = title
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            })
        }
    }

    private fun hotToggleButton(activity: Activity, label: String, enabled: Boolean, onClick: () -> Unit): View {
        return TextView(activity).apply {
            text = if (enabled) "✓ $label" else "○ $label"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (enabled) "#052E22" else "#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = if (enabled) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8))
            background = pillBg(
                activity,
                fillHex = if (enabled) "#2EE6A6" else "#162230",
                strokeHex = if (enabled) "#2EE6A6" else "#2B3D52",
                radiusDp = 10
            )
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun filterChip(activity: Activity, label: String, selected: Boolean, onClick: () -> Unit): View {
        return TextView(activity).apply {
            text = label
            setTextColor(Color.parseColor(if (selected) "#0B1219" else "#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setPadding(dp(activity, 12), dp(activity, 5), dp(activity, 12), dp(activity, 5))
            background = pillBg(
                activity,
                fillHex = if (selected) "#38BDF8" else "#14202E",
                strokeHex = if (selected) "#38BDF8" else "#26374A",
                radiusDp = 14
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(activity, 8) }
            setOnClickListener { onClick() }
        }
    }

    private fun actionButton(activity: Activity, label: String, fillHex: String, textHex: String, onClick: () -> Unit): View {
        return TextView(activity).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(textHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(activity, 8), dp(activity, 9), dp(activity, 8), dp(activity, 9))
            background = pillBg(activity, fillHex, fillHex, radiusDp = 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(activity, 6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun pillBg(activity: Activity, fillHex: String, strokeHex: String, radiusDp: Int = 12): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(activity, radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(activity, 1), Color.parseColor(strokeHex))
        }
    }

    private fun copyLogsToClipboard(activity: Activity, logs: List<LogEntry>) {
        val snap = HostRuntime.currentSnapshot()
        val body = buildString {
            appendLine("=== DySearchClean 运行报告 ===")
            appendLine("抖音版本: ${snap.hostVersionName} (${snap.hostVersionCode})")
            appendLine("定位方式: ${snap.resolveSource}")
            appendLine("统计: 净化命中=${snap.purifyHits}, 拦预请求=${snap.blockedPrefetches}, 媒体保存=${snap.mediaSaveHits}, 报错=${snap.errorCount}")
            appendLine("内存护卫: Java堆=${snap.javaHeapUsedMb}/${snap.javaHeapMaxMb}MB, 套娃栈=${snap.nestedStackDepth}, 拦预热=${snap.miniAppPreloadsBlocked}, 裁页=${snap.activitiesTrimmed}, 回收=${snap.heapTrimCount}次(累计${snap.totalHeapFreedMb}MB)")
            appendLine("--- 节点状态 ---")
            HookNodeId.entries.forEach { id ->
                val st = snap.nodeStatuses[id]
                appendLine("${id.title}: ${st?.state?.label ?: "未知"} (${st?.symbol ?: ""})")
            }
            appendLine("--- 日志记录 ---")
            logs.forEach { e ->
                val ts = synchronized(timeFmt) { timeFmt.format(Date(e.timestamp)) }
                appendLine("[$ts][${e.level.label}][${e.tag}] ${e.summary}" + if (e.detail.isNotBlank()) " | ${e.detail}" else "")
            }
        }
        runCatching {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("dy_search_clean_logs", body))
            SafeToast.show("已复制运行报告和日志", force = true)
        }
    }
}
