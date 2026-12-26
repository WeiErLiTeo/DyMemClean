package com.dyclean.searchmid.hook

import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.Looper
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.HookNodeState
import com.dyclean.searchmid.model.HookNodeStatus
import com.dyclean.searchmid.model.LogEntry
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.model.ModuleConfig
import com.dyclean.searchmid.model.RuntimeSnapshot
import com.dyclean.searchmid.provider.BridgeContentProvider
import com.dyclean.searchmid.provider.BridgeContract
import de.robv.android.xposed.XposedBridge
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

object HostRuntime {
    private const val MODULE_PACKAGE = "com.dyclean.searchmid"
    private const val MODULE_MAIN_ACTIVITY = "com.dyclean.searchmid.MainActivity"
    private const val LOCAL_PREFS = "dyclean_searchmid_host_local"
    private const val LEGACY_DOUPLUS_PREFS = "douplus_lite"
    private const val KEY_LOCAL_CONFIG = "local_config_json"
    private const val MAX_MEM_LOGS = 200
    private const val MAX_PENDING_LOGS = 64
    private const val BATCH_FLUSH_THRESHOLD = 20
    private const val BATCH_FLUSH_DELAY_MS = 3_500L
    private const val CONFIG_FLUSH_DELAY_MS = 400L
    private const val SYNC_THROTTLE_MS = 3_000L
    private const val MANUAL_RETRY_COOLDOWN_MS = 30_000L
    private const val DEAD_OBJECT_COOLDOWN_MS = 30_000L
    private const val UI_NOTIFY_DEBOUNCE_MS = 350L
    private const val MAX_PERF_BUCKETS = 64
    private const val MAX_DETAILED_PER_BUCKET = 10

    private val COOLDOWN_STEPS_MS = longArrayOf(
        60_000L,       // 第 1 次拦截/失败：冷却 60s
        5 * 60_000L,   // 第 2 次：冷却 5m
        30 * 60_000L   // 第 3 次：冷却 30m；第 4 次转入 UNAVAILABLE_LOCAL
    )

    enum class BridgeState {
        UNKNOWN,
        AVAILABLE,
        COOLDOWN,
        UNAVAILABLE_LOCAL
    }

    private val configLock = Any()
    @Volatile
    private var mainHandler: Handler? = null

    private fun getMainHandler(): Handler? {
        mainHandler?.let { return it }
        val looper = Looper.getMainLooper() ?: return null
        return synchronized(this) {
            mainHandler ?: Handler(looper).also { mainHandler = it }
        }
    }

    private val bridgeScheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "DyClean-BridgeIO").apply { isDaemon = true }
        }
    }

    @Volatile
    var appContext: Context? = null
        private set

    @Volatile
    var modulePath: String = ""

    @Volatile
    var config: ModuleConfig = ModuleConfig()
        private set

    @Volatile
    private var hostPackage: String = ""

    @Volatile
    private var hostVersionName: String = ""

    @Volatile
    private var hostVersionCode: Long = 0L

    @Volatile
    private var resolveSource: String = "未初始化"

    @Volatile
    private var lastContainer: String = ""

    @Volatile
    private var lastOriginalCards: String = ""

    @Volatile
    private var commentIconDebugInfo: String = ""

    @Volatile
    private var bridgeState: BridgeState = BridgeState.UNKNOWN

    private val consecutiveFailures = AtomicInteger(0)
    private val cooldownUntilMs = AtomicLong(0L)
    private val lastManualRetryMs = AtomicLong(0L)
    private val lastSyncMillis = AtomicLong(0L)
    private val lastLocalWriteMillis = AtomicLong(0L)
    private val lastTelemetryPushMillis = AtomicLong(0L)
    private val probeInFlight = AtomicBoolean(false)
    private val statusDirty = AtomicBoolean(false)
    private val flushScheduled = AtomicBoolean(false)
    private val uiNotifyPending = AtomicBoolean(false)
    private val pendingConfigJson = AtomicReference<String?>(null)

    private val purifyHits = AtomicInteger(0)
    private val blockedPrefetches = AtomicInteger(0)
    private val mediaSaveHits = AtomicInteger(0)
    private val errorCount = AtomicInteger(0)

    private val javaHeapUsedMb = AtomicInteger(0)
    private val javaHeapMaxMb = AtomicInteger(0)
    private val nestedStackDepth = AtomicInteger(0)
    private val miniAppPreloadsBlocked = AtomicInteger(0)
    private val activitiesTrimmed = AtomicInteger(0)
    private val heapTrimCount = AtomicInteger(0)
    private val lastHeapFreedMb = AtomicInteger(0)
    private val totalHeapFreedMb = AtomicInteger(0)
    private val perfTasksBlocked = AtomicInteger(0)
    private val viewsStripped = AtomicInteger(0)

    private val perfBlockBreakdown = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile
    private var manualTrimHandler: (() -> Pair<Int, Int>)? = null

    private val nodeStatusMap = ConcurrentHashMap<HookNodeId, HookNodeStatus>()
    private val memoryLogs = ArrayDeque<LogEntry>(MAX_MEM_LOGS + 8)
    private val pendingLogs = ArrayDeque<LogEntry>(MAX_PENDING_LOGS + 4)
    private val logListeners = CopyOnWriteArrayList<() -> Unit>()
    private val configListeners = CopyOnWriteArrayList<(ModuleConfig) -> Unit>()

    private val uiNotifyRunnable = Runnable {
        uiNotifyPending.set(false)
        logListeners.forEach { runCatching { it.invoke() } }
    }

    fun init(context: Context, pkgName: String) {
        appContext = context.applicationContext ?: context
        hostPackage = pkgName
        runCatching {
            val pm = context.packageManager
            val info = pm.getPackageInfo(pkgName, 0)
            hostVersionName = info.versionName ?: ""
            hostVersionCode = info.longVersionCode
        }
        HookNodeId.entries.forEach {
            nodeStatusMap.putIfAbsent(it, HookNodeStatus(it, HookNodeState.PENDING))
        }
        loadInitialConfig()
    }

    fun getHostVersionCode(): Long = hostVersionCode
    fun getHostVersionName(): String = hostVersionName
    fun isProviderAvailable(): Boolean = bridgeState == BridgeState.AVAILABLE
    fun getBridgeState(): BridgeState = bridgeState
    fun getCommentIconDebugInfo(): String = commentIconDebugInfo

    fun getBridgeStatusText(): String = when (bridgeState) {
        BridgeState.AVAILABLE -> "跨进程同步正常"
        BridgeState.UNKNOWN -> "本地就绪（待连接本体）"
        BridgeState.COOLDOWN -> {
            val remainSec = ((cooldownUntilMs.get() - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
            if (remainSec > 0L) "本地缓存模式（后台省电冷却 ${remainSec}s，点此重试）"
            else "本地缓存模式（点此重试同步）"
        }
        BridgeState.UNAVAILABLE_LOCAL -> "本地独立模式（未连接本体，点此重试）"
    }

    fun getPerfBlockSummary(): String {
        if (perfBlockBreakdown.isEmpty()) return ""
        return perfBlockBreakdown.entries
            .sortedByDescending { it.value.get() }
            .take(8)
            .joinToString(" · ") { "${it.key}=${it.value.get()}" }
    }

    private fun loadInitialConfig() {
        val ctx = appContext ?: return
        val localRaw = runCatching {
            ctx.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LOCAL_CONFIG, null)
        }.getOrNull()
        if (!localRaw.isNullOrBlank()) {
            synchronized(configLock) {
                config = ModuleConfig.fromJson(localRaw)
            }
        } else {
            migrateLegacyDouPlusConfig(ctx)
        }
        notifyConfigListeners(config)
        // 启动阶段仅异步探测 1 次，绝不阻塞 Application.attach；若被系统拦截立即进入指数退避
        scheduleProbeAsync(isManual = false)
    }

    private fun migrateLegacyDouPlusConfig(ctx: Context) {
        runCatching {
            val legacy = ctx.getSharedPreferences(LEGACY_DOUPLUS_PREFS, Context.MODE_PRIVATE)
            if (legacy.all.isNullOrEmpty()) return
            synchronized(configLock) {
                val migrated = config.copy(
                    commentSaveEnabled = legacy.getBoolean("master", true),
                    commentShowLiveBtn = legacy.getBoolean("showLive", true),
                    commentShowVideoBtn = legacy.getBoolean("showVideo", true),
                    commentIconSizeDp = legacy.getInt("iconSizeDp", 0).coerceIn(0, 50),
                    commentIconOffsetDp = legacy.getInt("iconOffsetDp", 0).coerceIn(-30, 30),
                    updatedAt = System.currentTimeMillis()
                )
                config = migrated
                saveLocalConfig(migrated.toJson())
            }
        }
    }

    fun syncConfigFromProvider(force: Boolean = false) {
        appContext ?: return
        val now = System.currentTimeMillis()
        when (bridgeState) {
            BridgeState.UNAVAILABLE_LOCAL -> return
            BridgeState.COOLDOWN -> {
                if (now < cooldownUntilMs.get()) return
                if (!force && now - lastSyncMillis.get() < SYNC_THROTTLE_MS) return
            }
            BridgeState.UNKNOWN -> {
                // 仅允许首次启动探测在飞行中时去重，防止重复撞墙
                if (now - lastSyncMillis.get() < SYNC_THROTTLE_MS && probeInFlight.get()) return
            }
            BridgeState.AVAILABLE -> {
                if (!force && now - lastSyncMillis.get() < SYNC_THROTTLE_MS) return
                if (!force && now - lastLocalWriteMillis.get() < 2_000L) return
                if (force && now - lastSyncMillis.get() < 1_000L) return
            }
        }
        // 即便 force = true 也不允许绕过冷却防抖重复冲击 AMS
        if (force && bridgeState != BridgeState.AVAILABLE &&
            now - lastManualRetryMs.get() < MANUAL_RETRY_COOLDOWN_MS
        ) {
            return
        }
        if (force) {
            lastManualRetryMs.set(now)
        }
        lastSyncMillis.set(now)
        scheduleProbeAsync(isManual = force && bridgeState != BridgeState.AVAILABLE)
    }

    /**
     * 供宿主设置页由用户显式点击触发的同步重试（严格 30s 防抖）。
     */
    fun retryBridgeSyncFromUser(): Boolean {
        appContext ?: return false
        val now = System.currentTimeMillis()
        if (bridgeState == BridgeState.AVAILABLE) {
            flushBridgeNow()
            return true
        }
        val prev = lastManualRetryMs.get()
        if (now - prev < MANUAL_RETRY_COOLDOWN_MS) return false
        if (!lastManualRetryMs.compareAndSet(prev, now)) return false
        lastSyncMillis.set(now)
        scheduleProbeAsync(isManual = true)
        return true
    }

    private fun scheduleProbeAsync(isManual: Boolean) {
        val ctx = appContext ?: return
        if (!probeInFlight.compareAndSet(false, true)) return
        runCatching {
            bridgeScheduler.execute {
                try {
                    val res = ctx.contentResolver.call(
                        BridgeContract.URI,
                        BridgeContract.METHOD_GET_CONFIG,
                        null,
                        null
                    )
                    val json = res?.getString(BridgeContract.KEY_CONFIG_JSON)
                    if (!json.isNullOrBlank()) {
                        onBridgeSuccess()
                        mergeRemoteConfigJson(json)
                        // 恢复连通后把积压脏状态/日志一次性批量推过去
                        scheduleBatchFlush(delayMs = 500L)
                    } else {
                        onBridgeFailure(null, isManual = isManual)
                    }
                } catch (t: Throwable) {
                    onBridgeFailure(t, isManual = isManual)
                } finally {
                    probeInFlight.set(false)
                }
            }
        }.onFailure {
            probeInFlight.set(false)
        }
    }

    private fun mergeRemoteConfigJson(remoteJson: String) {
        val remote = ModuleConfig.fromJson(remoteJson)
        var changed = false
        val active: ModuleConfig
        synchronized(configLock) {
            val local = config
            val takeRemote = when {
                remote.updatedAt > 0L && local.updatedAt > 0L -> remote.updatedAt > local.updatedAt
                remote.updatedAt > 0L && local.updatedAt <= 0L -> true
                remote.updatedAt <= 0L && local.updatedAt > 0L -> false
                else -> remoteJson != local.toJson()
            }
            if (takeRemote) {
                config = remote
                saveLocalConfig(remote.toJson())
                changed = true
            } else if (local.updatedAt > remote.updatedAt) {
                pendingConfigJson.set(local.toJson())
            }
            active = config
        }
        if (changed) {
            notifyConfigListeners(active)
            notifyListeners()
        }
    }

    private fun onBridgeSuccess() {
        val prev = bridgeState
        consecutiveFailures.set(0)
        cooldownUntilMs.set(0L)
        bridgeState = BridgeState.AVAILABLE
        if (prev != BridgeState.AVAILABLE) {
            notifyListeners()
        }
    }

    private fun onBridgeFailure(err: Throwable?, isManual: Boolean) {
        val now = System.currentTimeMillis()
        val isDeadObj = hasCause<DeadObjectException>(err)
        if (isDeadObj) {
            bridgeState = BridgeState.COOLDOWN
            cooldownUntilMs.set(now + DEAD_OBJECT_COOLDOWN_MS)
            notifyListeners()
            return
        }
        val fails = consecutiveFailures.incrementAndGet()
        if (fails > COOLDOWN_STEPS_MS.size && !isManual) {
            bridgeState = BridgeState.UNAVAILABLE_LOCAL
            cooldownUntilMs.set(Long.MAX_VALUE)
        } else if (fails > COOLDOWN_STEPS_MS.size && isManual) {
            bridgeState = BridgeState.UNAVAILABLE_LOCAL
            cooldownUntilMs.set(now + COOLDOWN_STEPS_MS.last())
        } else {
            val delay = COOLDOWN_STEPS_MS[(fails - 1).coerceIn(0, COOLDOWN_STEPS_MS.lastIndex)]
            bridgeState = BridgeState.COOLDOWN
            cooldownUntilMs.set(now + delay)
        }
        notifyListeners()
    }

    private inline fun <reified T : Throwable> hasCause(err: Throwable?): Boolean {
        var cur = err
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is T) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun updateConfig(transform: (ModuleConfig) -> ModuleConfig) {
        val updated: ModuleConfig
        val json: String
        synchronized(configLock) {
            val prev = config
            val nextTs = maxOf(System.currentTimeMillis(), prev.updatedAt + 1L)
            updated = transform(prev).normalized().copy(updatedAt = nextTs)
            config = updated
            json = updated.toJson()
        }
        lastLocalWriteMillis.set(System.currentTimeMillis())
        saveLocalConfig(json)
        notifyConfigListeners(updated)
        if (bridgeState == BridgeState.AVAILABLE) {
            pendingConfigJson.set(json)
            scheduleBatchFlush(delayMs = CONFIG_FLUSH_DELAY_MS)
        }
        notifyListeners()
    }

    fun updateConfigFromHost(updater: (ModuleConfig) -> ModuleConfig) {
        updateConfig(updater)
    }

    @JvmStatic
    fun isCommentSaveEnabled(): Boolean = config.commentSaveEnabled

    @JvmStatic
    fun isCommentShowLiveBtn(): Boolean = config.commentShowLiveBtn

    @JvmStatic
    fun isCommentShowVideoBtn(): Boolean = config.commentShowVideoBtn

    @JvmStatic
    fun getCommentIconSizeDp(): Int = config.commentIconSizeDp

    @JvmStatic
    fun getCommentIconOffsetDp(): Int = config.commentIconOffsetDp

    @JvmStatic
    fun setCommentSaveEnabled(enabled: Boolean) {
        updateConfig { it.copy(commentSaveEnabled = enabled) }
    }

    @JvmStatic
    fun setCommentShowLiveBtn(enabled: Boolean) {
        updateConfig { it.copy(commentShowLiveBtn = enabled) }
    }

    @JvmStatic
    fun setCommentShowVideoBtn(enabled: Boolean) {
        updateConfig { it.copy(commentShowVideoBtn = enabled) }
    }

    @JvmStatic
    fun setCommentIconSizeDp(dp: Int) {
        updateConfig { it.copy(commentIconSizeDp = dp.coerceIn(0, 50)) }
    }

    @JvmStatic
    fun setCommentIconOffsetDp(dp: Int) {
        updateConfig { it.copy(commentIconOffsetDp = dp.coerceIn(-30, 30)) }
    }

    private fun saveLocalConfig(json: String) {
        val ctx = appContext ?: return
        runCatching {
            ctx.getSharedPreferences(LOCAL_PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LOCAL_CONFIG, json)
                .apply()
        }
    }

    fun setResolveSource(source: String) {
        resolveSource = source
        pushStatusSnapshot()
    }

    fun updateNodeStatus(nodeId: HookNodeId, state: HookNodeState, symbol: String = "", note: String = "") {
        nodeStatusMap[nodeId] = HookNodeStatus(nodeId, state, symbol, note)
        if (state == HookNodeState.ERROR) {
            errorCount.incrementAndGet()
        }
        pushStatusSnapshot()
        notifyListeners()
    }

    fun recordPurifyHit(containerName: String, originalCards: String) {
        purifyHits.incrementAndGet()
        lastContainer = containerName
        lastOriginalCards = originalCards
        pushStatusSnapshot()
        notifyListeners()
    }

    fun recordBlockedPrefetch() {
        blockedPrefetches.incrementAndGet()
        pushStatusSnapshot()
        notifyListeners()
    }

    @JvmStatic
    fun recordMediaSave(summary: String) {
        mediaSaveHits.incrementAndGet()
        log(LogLevel.HIT, "MEDIA", summary)
        pushStatusSnapshot()
    }

    @JvmStatic
    fun updateCommentIconDebugInfo(info: String) {
        commentIconDebugInfo = info
        pushStatusSnapshot()
        notifyListeners()
    }

    fun registerManualTrimHandler(handler: () -> Pair<Int, Int>) {
        manualTrimHandler = handler
    }

    fun updateMemoryTelemetry(
        usedMb: Int,
        maxMb: Int,
        stackDepth: Int,
        forcePush: Boolean = false
    ) {
        javaHeapUsedMb.set(usedMb.coerceAtLeast(0))
        javaHeapMaxMb.set(maxMb.coerceAtLeast(0))
        nestedStackDepth.set(stackDepth.coerceAtLeast(0))
        val now = System.currentTimeMillis()
        if (forcePush || now - lastTelemetryPushMillis.get() >= 2_000L) {
            lastTelemetryPushMillis.set(now)
            pushStatusSnapshot()
        }
    }

    fun recordMiniAppPreloadBlocked(detail: String = "") {
        val count = miniAppPreloadsBlocked.incrementAndGet()
        val bucketKey = "miniapp:" + extractPerfBucketKey(detail)
        val bucketCount = incrementBucket(bucketKey)
        if (bucketCount <= MAX_DETAILED_PER_BUCKET) {
            log(
                LogLevel.HIT,
                "LEAK",
                "已拦截小程序后台预热 (#$count)",
                detail
            )
        }
        pushStatusSnapshot()
        notifyListeners()
    }

    fun recordPerfTaskBlocked(detail: String = "") {
        val count = perfTasksBlocked.incrementAndGet()
        val bucketKey = extractPerfBucketKey(detail)
        val bucketCount = incrementBucket(bucketKey)
        if (bucketCount <= MAX_DETAILED_PER_BUCKET) {
            log(
                LogLevel.HIT,
                "PERF",
                "已拦截重型遥测/AI/广告任务 (#$count)",
                detail
            )
        }
        val now = System.currentTimeMillis()
        if (now - lastTelemetryPushMillis.get() >= 1_500L) {
            lastTelemetryPushMillis.set(now)
            pushStatusSnapshot()
            notifyListeners()
        }
    }

    private fun extractPerfBucketKey(detail: String): String {
        if (detail.isEmpty()) return "默认"
        val start = detail.indexOf('[')
        val end = detail.indexOf(']')
        if (start >= 0 && end > start + 1) {
            return detail.substring(start + 1, end)
        }
        return if (detail.length <= 24) detail else detail.substring(0, 24)
    }

    private fun incrementBucket(key: String): Int {
        perfBlockBreakdown[key]?.let { return it.incrementAndGet() }
        if (perfBlockBreakdown.size >= MAX_PERF_BUCKETS) {
            val fallback = perfBlockBreakdown.computeIfAbsent("其他") { AtomicInteger(0) }
            return fallback.incrementAndGet()
        }
        val counter = perfBlockBreakdown.computeIfAbsent(key) { AtomicInteger(0) }
        return counter.incrementAndGet()
    }

    fun recordViewsStripped(activityName: String, viewCount: Int) {
        if (viewCount <= 0) return
        val total = viewsStripped.addAndGet(viewCount)
        log(
            LogLevel.HIT,
            "LEAK",
            "已清理已销毁页 $activityName 共 $viewCount 个离屏 View",
            "累计已释放离屏 View: $total"
        )
        pushStatusSnapshot()
        notifyListeners()
    }

    fun recordActivityTrimmed(activityName: String, remainingDepth: Int) {
        activitiesTrimmed.incrementAndGet()
        nestedStackDepth.set(remainingDepth.coerceAtLeast(0))
        log(
            LogLevel.HIT,
            "LEAK",
            "已裁剪旧套娃页面: $activityName",
            "剩余套娃栈深: $remainingDepth 层"
        )
        pushStatusSnapshot()
        notifyListeners()
    }

    fun recordHeapTrim(beforeMb: Int, afterMb: Int, reason: String) {
        val freed = (beforeMb - afterMb).coerceAtLeast(0)
        heapTrimCount.incrementAndGet()
        lastHeapFreedMb.set(freed)
        totalHeapFreedMb.addAndGet(freed)
        javaHeapUsedMb.set(afterMb.coerceAtLeast(0))
        log(
            LogLevel.HIT,
            "LEAK",
            "内存回收完成: ${beforeMb}MB -> ${afterMb}MB（释放 ${freed}MB）",
            reason
        )
        pushStatusSnapshot()
        notifyListeners()
    }

    fun triggerManualMemoryTrim(): Pair<Int, Int> {
        manualTrimHandler?.let { handler ->
            return runCatching { handler.invoke() }.getOrElse { fallbackManualTrim() }
        }
        return fallbackManualTrim()
    }

    private fun fallbackManualTrim(): Pair<Int, Int> {
        val rt = Runtime.getRuntime()
        val beforeMb = ((rt.totalMemory() - rt.freeMemory()) / 1048576L).toInt().coerceAtLeast(0)
        val maxMb = (rt.maxMemory() / 1048576L).toInt().coerceAtLeast(0)
        runCatching {
            appContext?.let { ctx ->
                if (ctx is ComponentCallbacks2) {
                    ctx.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
                }
            }
        }
        val afterMb = ((rt.totalMemory() - rt.freeMemory()) / 1048576L).toInt().coerceAtLeast(0)
        javaHeapMaxMb.set(maxMb)
        recordHeapTrim(beforeMb, afterMb, "手动触发基础回收")
        return beforeMb to afterMb
    }

    fun recordError(tag: String, summary: String, throwable: Throwable? = null) {
        errorCount.incrementAndGet()
        val detail = throwable?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: ""
        log(LogLevel.ERROR, tag, summary, detail)
        pushStatusSnapshot()
    }

    fun log(level: LogLevel, tag: String, summary: String, detail: String = "") {
        if (level == LogLevel.INFO && !config.verboseLogEnabled) return
        val entry = LogEntry(
            timestamp = System.currentTimeMillis(),
            level = level,
            tag = tag,
            summary = summary,
            detail = detail
        )
        synchronized(memoryLogs) {
            if (memoryLogs.size >= MAX_MEM_LOGS) {
                memoryLogs.removeFirst()
            }
            memoryLogs.addLast(entry)
        }
        runCatching {
            XposedBridge.log("[DySearchClean][$level][$tag] $summary" + if (detail.isNotEmpty()) " | $detail" else "")
        }
        // 非 AVAILABLE 态直接短路：零 JSON 序列化、零 Bundle、零 Binder 异常
        if (bridgeState == BridgeState.AVAILABLE) {
            val pendingSize = synchronized(pendingLogs) {
                if (pendingLogs.size >= MAX_PENDING_LOGS) {
                    pendingLogs.removeFirst()
                }
                pendingLogs.addLast(entry)
                pendingLogs.size
            }
            scheduleBatchFlush(
                delayMs = if (pendingSize >= BATCH_FLUSH_THRESHOLD) 50L else BATCH_FLUSH_DELAY_MS
            )
        }
        notifyListeners()
    }

    fun getMemoryLogs(): List<LogEntry> = synchronized(memoryLogs) {
        memoryLogs.toList().asReversed()
    }

    fun notifyRootBackgroundTrim(reason: String) {
        if (!config.rootAssistEnabled) return
        val ctx = appContext ?: return
        runCatching {
            bridgeScheduler.execute {
                runCatching {
                    ctx.contentResolver.call(
                        BridgeContract.URI,
                        BridgeContract.METHOD_ROOT_BG_TRIM,
                        reason,
                        null
                    )
                }
            }
        }
    }

    fun clearLogs() {
        synchronized(memoryLogs) { memoryLogs.clear() }
        synchronized(pendingLogs) { pendingLogs.clear() }
        perfBlockBreakdown.clear()
        if (bridgeState == BridgeState.AVAILABLE) {
            val ctx = appContext
            if (ctx != null) {
                runCatching {
                    bridgeScheduler.execute {
                        try {
                            val res = ctx.contentResolver.call(
                                BridgeContract.URI,
                                BridgeContract.METHOD_CLEAR_LOGS,
                                null,
                                null
                            )
                            if (res == null) {
                                onBridgeFailure(null, isManual = false)
                            }
                        } catch (t: Throwable) {
                            onBridgeFailure(t, isManual = false)
                        }
                    }
                }
            }
        }
        notifyListeners()
    }

    fun currentSnapshot(): RuntimeSnapshot = RuntimeSnapshot(
        hostPackage = hostPackage,
        hostVersionName = hostVersionName,
        hostVersionCode = hostVersionCode,
        resolveSource = resolveSource,
        lastHeartbeat = System.currentTimeMillis(),
        purifyHits = purifyHits.get(),
        blockedPrefetches = blockedPrefetches.get(),
        mediaSaveHits = mediaSaveHits.get(),
        errorCount = errorCount.get(),
        lastContainer = lastContainer,
        lastOriginalCards = lastOriginalCards,
        commentIconDebugInfo = commentIconDebugInfo,
        javaHeapUsedMb = javaHeapUsedMb.get(),
        javaHeapMaxMb = javaHeapMaxMb.get(),
        nestedStackDepth = nestedStackDepth.get(),
        miniAppPreloadsBlocked = miniAppPreloadsBlocked.get(),
        activitiesTrimmed = activitiesTrimmed.get(),
        heapTrimCount = heapTrimCount.get(),
        lastHeapFreedMb = lastHeapFreedMb.get(),
        totalHeapFreedMb = totalHeapFreedMb.get(),
        perfTasksBlocked = perfTasksBlocked.get(),
        viewsStripped = viewsStripped.get(),
        nodeStatuses = nodeStatusMap.toMap()
    )

    fun pushStatusSnapshot() {
        if (bridgeState != BridgeState.AVAILABLE) return
        statusDirty.set(true)
        scheduleBatchFlush(delayMs = BATCH_FLUSH_DELAY_MS)
    }

    fun flushBridgeNow() {
        if (bridgeState != BridgeState.AVAILABLE) return
        scheduleBatchFlush(delayMs = 0L)
    }

    private fun scheduleBatchFlush(delayMs: Long) {
        if (bridgeState != BridgeState.AVAILABLE) return
        if (!flushScheduled.compareAndSet(false, true)) return
        runCatching {
            bridgeScheduler.schedule({
                flushScheduled.set(false)
                performBatchSync()
            }, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        }.onFailure {
            flushScheduled.set(false)
        }
    }

    private fun performBatchSync() {
        val ctx = appContext ?: return
        if (bridgeState != BridgeState.AVAILABLE) return

        val cfgJson = pendingConfigJson.getAndSet(null)
        val wantStatus = statusDirty.getAndSet(false)
        val logsBatch: List<LogEntry> = synchronized(pendingLogs) {
            if (pendingLogs.isEmpty()) {
                emptyList()
            } else {
                val copy = pendingLogs.toList()
                pendingLogs.clear()
                copy
            }
        }
        if (cfgJson == null && !wantStatus && logsBatch.isEmpty()) return

        val extras = Bundle().apply {
            if (cfgJson != null) {
                putString(BridgeContract.KEY_CONFIG_JSON, cfgJson)
            }
            if (wantStatus) {
                putString(BridgeContract.KEY_STATUS_JSON, currentSnapshot().toJson())
            }
            if (logsBatch.isNotEmpty()) {
                val arr = JSONArray()
                logsBatch.forEach { arr.put(it.toJsonObject()) }
                putString(BridgeContentProvider.KEY_BATCH_LOGS_JSON, arr.toString())
            }
        }

        try {
            val res = ctx.contentResolver.call(
                BridgeContract.URI,
                BridgeContentProvider.METHOD_BATCH_SYNC,
                null,
                extras
            )
            if (res == null) {
                requeueUnsent(cfgJson, wantStatus, logsBatch)
                onBridgeFailure(null, isManual = false)
                return
            }
            onBridgeSuccess()
            res.getString(BridgeContract.KEY_CONFIG_JSON)?.takeIf { it.isNotBlank() }?.let {
                mergeRemoteConfigJson(it)
            }
            // 若 flush 过程中又产生新脏数据，自动续排一轮
            val hasMore = pendingConfigJson.get() != null || statusDirty.get() ||
                synchronized(pendingLogs) { pendingLogs.isNotEmpty() }
            if (hasMore) {
                scheduleBatchFlush(delayMs = BATCH_FLUSH_DELAY_MS)
            }
        } catch (t: Throwable) {
            requeueUnsent(cfgJson, wantStatus, logsBatch)
            onBridgeFailure(t, isManual = false)
        }
    }

    private fun requeueUnsent(cfgJson: String?, wantStatus: Boolean, logsBatch: List<LogEntry>) {
        if (cfgJson != null) {
            pendingConfigJson.compareAndSet(null, cfgJson)
        }
        if (wantStatus) {
            statusDirty.set(true)
        }
        if (logsBatch.isNotEmpty()) {
            synchronized(pendingLogs) {
                // 仅保留最新 MAX_PENDING_LOGS 条，防止内存堆积
                val merged = ArrayList<LogEntry>(logsBatch.size + pendingLogs.size)
                merged.addAll(logsBatch)
                merged.addAll(pendingLogs)
                pendingLogs.clear()
                val startIdx = (merged.size - MAX_PENDING_LOGS).coerceAtLeast(0)
                for (i in startIdx until merged.size) {
                    pendingLogs.addLast(merged[i])
                }
            }
        }
    }

    fun openModuleApp(context: Context): Boolean {
        val launchResult = runCatching {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(MODULE_PACKAGE)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: Intent().apply {
                component = ComponentName(MODULE_PACKAGE, MODULE_MAIN_ACTIVITY)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(launchIntent)
            true
        }
        return launchResult.getOrElse { err ->
            log(LogLevel.WARN, "HOSTUI", "无法拉起 DySearchClean 本体应用（可能为独立 LSPatch 便携包）", err.message ?: "")
            SafeToast.show("未检测到已安装的 DySearchClean 本体应用", force = true)
            false
        }
    }

    fun addListener(listener: () -> Unit) {
        logListeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        logListeners.remove(listener)
    }

    fun addConfigListener(listener: (ModuleConfig) -> Unit) {
        configListeners.addIfAbsent(listener)
        runCatching { listener.invoke(config) }
    }

    fun removeConfigListener(listener: (ModuleConfig) -> Unit) {
        configListeners.remove(listener)
    }

    private fun notifyConfigListeners(cfg: ModuleConfig) {
        configListeners.forEach { runCatching { it.invoke(cfg) } }
    }

    private fun notifyListeners() {
        if (logListeners.isEmpty()) return
        val handler = getMainHandler() ?: return
        if (!uiNotifyPending.compareAndSet(false, true)) return
        handler.postDelayed(uiNotifyRunnable, UI_NOTIFY_DEBOUNCE_MS)
    }
}
