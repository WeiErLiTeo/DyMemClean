package com.dyclean.searchmid.hook

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.MessageQueue
import android.os.SystemClock
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ImageView
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.ArrayDeque
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 全抖音不可见与退场视图清理器（v6.9.0）：
 * 1. 全页面生命周期覆盖：Activity.onDestroy / Fragment.onDestroyView（彻底拆树）；
 * 2. 不可见界面覆盖：Fragment.onHiddenChanged(true)（聊天/消息、个人主页、商城等隐藏标签页）、
 *    Activity.onStop（二级界面退到后台）、MainActivity 离屏子树巡检（侧滑离屏页、评论关闭残留、离屏列表）；
 * 3. 安全可逆清理：对可能切回的不可见页面仅清空 RecyclerView 缓存与池、安全挂起 Fresco DraweeHolder，
 *    切回时成对恢复 onAttach()，避免白屏或闪退；
 * 4. 帧预算分片执行：主线程 IdleHandler 每片严格 <= 2.5ms；
 * 5. 协同修剪：节流清理 TextLine.sCached、WindowManagerGlobal.trimMemory(UI_HIDDEN) 与并发 GC。
 */
object GenericLifecycleTeardown {

    private const val SLICE_BUDGET_NS = 2_500_000L // 每片硬预算 2.5ms
    private const val MAX_NODES_PER_SLICE = 420
    private const val MAX_PENDING_TASKS = 64
    private const val MAX_NODES_PER_ROOT = 12_000
    private const val LIGHTWEIGHT_TRIM_COOLDOWN_MS = 45_000L
    private const val MAIN_SCAN_COOLDOWN_MS = 12_000L

    private enum class CleanMode {
        HARD_DESTROY,     // 已销毁 Activity / Fragment：彻底拆树断引用
        SOFT_HIDDEN_TAB,  // 隐藏 Tab / onStop 二级页 / 隐藏评论区：清 RV 缓存池 + Fresco onDetach（可逆）
        SOFT_MAIN_SCAN    // MainActivity 离屏巡检：仅打不可见/屏幕外子树（侧滑页仅清 RV 池，不白屏）
    }

    private val installed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val idleScheduled = AtomicBoolean(false)
    private val pendingTasks = ArrayDeque<TeardownTask>()

    private val totalPagesCleaned = AtomicInteger(0)
    private val totalViewsStripped = AtomicLong(0L)
    private val totalPoolsCleared = AtomicInteger(0)
    private val lastLightweightTrimAtMs = AtomicLong(0L)
    private val lastMainScanAtMs = AtomicLong(0L)

    @Volatile private var hostClassLoader: ClassLoader? = null
    @Volatile private var rvClass: Class<*>? = null
    @Volatile private var rvSupportClass: Class<*>? = null
    @Volatile private var draweeViewClass: Class<*>? = null

    // 追踪 RecycledViewPool 归属的 Activity 集合（仅主线程读写）
    private val poolOwners = WeakHashMap<Any, MutableSet<Int>>()

    // 记录已执行可逆 onDetach 的 Fresco DraweeView（仅主线程读写），切回时自动 onAttach 恢复
    private val softDetachedViews = WeakHashMap<View, Boolean>()

    // 弱引用缓存 Fresco MemoryTrimmable 实例（退后台统一触发）
    private val frescoTrimmables = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    )

    // 弱引用缓存 41.5.0 CountingMemoryCache 实例（含 Bitmap/Encoded/动图帧/Emoji 缓存）
    private val countingMemoryCaches = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    )

    @Volatile private var currentCacheCapBytes = 20 * 1024 * 1024
    @Volatile private var currentCacheCapEntries = 256
    private val lastImagePoolTrimAtMs = AtomicLong(0L)
    private val lastMainOffscreenTrimAtMs = AtomicLong(0L)

    // 缓存当前活跃的 MainActivity 弱引用，便于离屏巡检
    @Volatile private var mainActivityRef: WeakReference<Activity>? = null

    private val tmpLoc = IntArray(2)
    private val tmpRect = Rect()

    // 方法反射缓存
    private val methodCache = ConcurrentHashMap<String, MethodSlot>()
    private val fieldCache = ConcurrentHashMap<String, FieldSlot>()

    private data class MethodSlot(val method: Method?)
    private data class FieldSlot(val field: java.lang.reflect.Field?)

    private class TeardownTask(
        val label: String,
        val category: String,
        val mode: CleanMode,
        val ownerActivityId: Int,
        val ownerActivityRef: WeakReference<Activity>?,
        val screenW: Int,
        val screenH: Int,
        val queue: ArrayDeque<WeakReference<View>>,
        var strippedCount: Int = 0,
        var poolsCleared: Int = 0,
        var visitedNodes: Int = 0
    )

    private val idleHandler = MessageQueue.IdleHandler {
        processSliceOnMainThread()
    }

    fun install(app: Application, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        hostClassLoader = cl
        rvClass = XposedHelpers.findClassIfExists("androidx.recyclerview.widget.RecyclerView", cl)
        rvSupportClass = XposedHelpers.findClassIfExists("android.support.v7.widget.RecyclerView", cl)
        draweeViewClass = XposedHelpers.findClassIfExists("com.facebook.drawee.view.DraweeView", cl)

        hookFragmentOnDestroyView(cl)
        hookFragmentHiddenChanged(cl)
        hookRecyclerViewPoolOwnership(cl)
        hookFrescoTrimmableRegistry(cl)
        registerSecondaryActivityStopCallbacks(app)

        HostRuntime.log(
            LogLevel.INFO,
            "LEAK",
            "全界面离屏清理 (v6.9.0) 已就绪",
            "覆盖聊天/个人主页/评论区/侧滑离屏/二级页onStop | 每片<=2.5ms | 可逆恢复不白屏"
        )
    }

    /**
     * 供 MemoryGuardEngine 在 onActivityDestroyed 时调用。
     */
    fun enqueueDestroyedActivity(activity: Activity) {
        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
        if (isProtectedActivity(activity)) return

        val actId = System.identityHashCode(activity)
        val clsName = activity.javaClass.name
        val simpleName = activity.javaClass.simpleName
        val category = classifyPage(clsName)

        val decorView = runCatching { activity.window?.peekDecorView() }.getOrNull()
        val contentView = decorView ?: runCatching { activity.findViewById<View>(android.R.id.content) }.getOrNull()
        if (contentView == null) return

        val actRef = WeakReference(activity)
        val rootRef = WeakReference(contentView)

        mainHandler.postDelayed({
            runCatching {
                val act = actRef.get()
                if (act != null && !act.isDestroyed) return@runCatching
                val root = rootRef.get() ?: return@runCatching
                enqueueRootOnMainThread(
                    root = root,
                    label = simpleName,
                    category = category,
                    mode = CleanMode.HARD_DESTROY,
                    ownerActivityId = actId,
                    ownerActivityRef = actRef
                )
            }
        }, 250L)
    }

    /**
     * 对已隐藏但仍挂在主界面上的子树（如关闭后的评论区、隐藏标签页）执行可逆清理。
     */
    fun enqueueOffscreenSubtree(root: View, label: String, category: String) {
        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
        val act = unwrapActivity(root.context)
        val actId = if (act != null) System.identityHashCode(act) else 0
        enqueueRootOnMainThread(
            root = root,
            label = label,
            category = category,
            mode = CleanMode.SOFT_HIDDEN_TAB,
            ownerActivityId = actId,
            ownerActivityRef = act?.let { WeakReference(it) }
        )
    }

    /**
     * 主动巡检 MainActivity 中的所有不可见与屏幕外子树（隐藏聊天页、侧滑离屏个人主页、离屏缓存页）。
     */
    fun enqueueOffscreenMainActivityScan(activity: Activity? = null, reason: String = "主界面离屏巡检") {
        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
        val targetAct = activity ?: mainActivityRef?.get() ?: return
        if (targetAct.isDestroyed || targetAct.isFinishing) return

        val now = SystemClock.elapsedRealtime()
        val prev = lastMainScanAtMs.get()
        if (now - prev < MAIN_SCAN_COOLDOWN_MS) return
        if (!lastMainScanAtMs.compareAndSet(prev, now)) return

        val decor = runCatching { targetAct.window?.peekDecorView() }.getOrNull() ?: return
        val actId = System.identityHashCode(targetAct)
        enqueueRootOnMainThread(
            root = decor,
            label = reason,
            category = "主页离屏",
            mode = CleanMode.SOFT_MAIN_SCAN,
            ownerActivityId = actId,
            ownerActivityRef = WeakReference(targetAct)
        )
    }

    /**
     * 退后台时温和回调拦截到的 Fresco MemoryTrimmable 与 41.5.0 图片/动图/Emoji 缓存池。
     */
    fun notifyFrescoTrimmablesBackground(cl: ClassLoader) {
        runCatching {
            val trimTypeCls = resolveFrescoTrimTypeClass(cl) ?: return@runCatching
            val onAppBg = runCatching {
                XposedHelpers.getStaticObjectField(trimTypeCls, "OnAppBackgrounded")
            }.getOrNull() ?: return@runCatching

            syncRegistryTrimmables4150(cl)
            var trimmed = 0

            // 1. 触发 41.5.0 全局注册中心 X.1J9K.LIZ.LIZIZ(OnAppBackgrounded)
            runCatching {
                val holderCls = XposedHelpers.findClassIfExists("X.1J9K", cl)
                val reg = holderCls?.let { XposedHelpers.getStaticObjectField(it, "LIZ") }
                if (reg != null) {
                    XposedHelpers.callMethod(reg, "LIZIZ", onAppBg)
                    trimmed++
                }
            }

            // 2. 回调已收集的 MemoryTrimmable
            val snapshot = synchronized(frescoTrimmables) { ArrayList(frescoTrimmables) }
            for (trimmable in snapshot) {
                if (trimmable == null) continue
                val ok = runCatching {
                    XposedHelpers.callMethod(trimmable, "trim", onAppBg)
                    true
                }.getOrDefault(false)
                if (ok) trimmed++
            }

            // 3. 联动 CountingMemoryCache / X.1LCI.LIZ(动图帧池) / X.1LCM.LIZIZ(Emoji 池)
            trimmed += trimKnownImagePoolsWithType(cl, onAppBg, releaseEvictable = true)

            if (trimmed > 0) {
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "退后台图片池联动清理",
                    "触发实例=${trimmed}个"
                )
            }
        }
    }

    /**
     * 前台持续滑视频期间温和限容与修剪 Fresco / Lighten 动图 / Emoji 内存池（15s 冷却，不卡帧）。
     */
    fun trimFrescoAndImagePoolsForeground(cl: ClassLoader, critical: Boolean): Int {
        val now = System.currentTimeMillis()
        val cooldown = if (critical) 12_000L else 20_000L
        val last = lastImagePoolTrimAtMs.get()
        if (now - last < cooldown) return 0
        if (!lastImagePoolTrimAtMs.compareAndSet(last, now)) return 0

        var trimmed = 0
        runCatching {
            val trimTypeCls = resolveFrescoTrimTypeClass(cl) ?: return@runCatching
            val enumName = if (critical) {
                "OnSystemMemoryCriticallyLowWhileAppInForeground"
            } else {
                "OnSystemLowMemoryWhileAppInForeground"
            }
            val trimType = runCatching {
                XposedHelpers.getStaticObjectField(trimTypeCls, enumName)
            }.getOrNull() ?: return@runCatching

            syncRegistryTrimmables4150(cl)

            // 触发 41.5.0 全局注册中心前台低内存广播
            runCatching {
                val holderCls = XposedHelpers.findClassIfExists("X.1J9K", cl)
                val reg = holderCls?.let { XposedHelpers.getStaticObjectField(it, "LIZ") }
                if (reg != null) {
                    XposedHelpers.callMethod(reg, "LIZIZ", trimType)
                    trimmed++
                }
            }

            // 触发 CountingMemoryCache / X.1LCI(动图帧) / X.1LCM(Emoji)
            trimmed += trimKnownImagePoolsWithType(cl, trimType, releaseEvictable = false)

            // 无论预警还是临界均同步更新动态封顶值并收紧 CountingMemoryCache（含驱逐队列 LIZLLL/LJ），防止宿主 LJIJJ() 反弹
            val targetCapBytes = if (critical) 12 * 1024 * 1024 else 20 * 1024 * 1024
            val targetCapEntries = if (critical) 160 else 256
            currentCacheCapBytes = targetCapBytes
            currentCacheCapEntries = targetCapEntries
            val caches = synchronized(countingMemoryCaches) { ArrayList(countingMemoryCaches) }
            for (cache in caches) {
                if (cache == null) continue
                capCountingMemoryCacheSize(cache, targetCapBytes, targetCapEntries)
            }
        }
        return trimmed
    }

    /**
     * 主页活跃期低开销离屏 View / VerticalViewPager / RecycledViewPool 清理（严守 1.8ms 预算）：
     * 绝不触碰当前可见卡片及 VerticalViewPager 上下各 1 个预加载卡片，防止白屏或掉帧。
     */
    fun trimMainActivityOffscreenCaches(aggressive: Boolean) {
        val now = System.currentTimeMillis()
        val cooldown = if (aggressive) 4_000L else 10_000L
        val last = lastMainOffscreenTrimAtMs.get()
        if (now - last < cooldown) return
        if (!lastMainOffscreenTrimAtMs.compareAndSet(last, now)) return

        val act = mainActivityRef?.get() ?: return
        if (act.isFinishing || act.isDestroyed || act.isChangingConfigurations) return

        val runOnMain = Runnable {
            val curAct = mainActivityRef?.get() ?: return@Runnable
            if (curAct.isFinishing || curAct.isDestroyed || curAct.isChangingConfigurations) return@Runnable
            val decor = runCatching { curAct.window?.decorView }.getOrNull() ?: return@Runnable

            val startNs = System.nanoTime()
            val budgetNs = 1_800_000L // 1.8ms 硬上限
            var visited = 0
            var trimmedPools = 0
            var softDetached = 0
            val queue = ArrayDeque<View>(64)
            queue.add(decor)

            while (queue.isNotEmpty() && visited < 320 && (System.nanoTime() - startNs) < budgetNs) {
                val v = queue.poll() ?: continue
                visited++
                val clsName = v.javaClass.name

                // 1. VerticalViewPager / ViewPager: 温和收紧 offscreenPageLimit<=1，且只清理完全在屏外超过 1 页高度的子树
                if (clsName.contains("VerticalViewPager") || clsName.endsWith("ViewPager")) {
                    runCatching {
                        val limit = XposedHelpers.callMethod(v, "getOffscreenPageLimit") as? Int
                        if (limit != null && limit > 1) {
                            XposedHelpers.callMethod(v, "setOffscreenPageLimit", 1)
                        }
                    }
                    val vg = v as? ViewGroup
                    if (vg != null && vg.height > 0) {
                        val vpH = vg.height
                        val curItem = runCatching { XposedHelpers.callMethod(v, "getCurrentItem") as? Int }.getOrNull()
                        for (i in 0 until vg.childCount) {
                            val child = vg.getChildAt(i) ?: continue
                            // 判断是否明显偏离当前页（距离屏幕上下边缘超过 1.05 倍视口高度，确保不动 curItem 及上下各 1 个预加载页）
                            val offTop = child.bottom < -vpH
                            val offBottom = child.top > vpH * 2
                            val farFromCur = curItem != null && (offTop || offBottom)
                            if (farFromCur && (System.nanoTime() - startNs) < budgetNs) {
                                val (p, d) = trimOffscreenSubtreeBounded(child, startNs, budgetNs)
                                trimmedPools += p
                                softDetached += d
                            }
                        }
                    }
                    continue
                }

                // 2. 不可见区域的 RecyclerView：只清理其 RecycledViewPool 与限制缓存大小，不动正在屏内滚动的 RV
                if (isRecyclerViewInstance(v)) {
                    val visible = v.isShown && v.getGlobalVisibleRect(tmpRect) && !tmpRect.isEmpty
                    if (!visible && !isProtectedLiveView(v)) {
                        if (clearRecyclerViewCacheAndPoolSafely(v)) trimmedPools++
                    }
                    continue
                }

                if (v is ViewGroup) {
                    val count = v.childCount
                    for (i in 0 until count) {
                        queue.add(v.getChildAt(i))
                    }
                }
            }

            if (trimmedPools > 0 || softDetached > 0) {
                totalPoolsCleared.addAndGet(trimmedPools)
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runOnMain.run()
        } else {
            mainHandler.post(runOnMain)
        }
    }

    private fun trimOffscreenSubtreeBounded(root: View, startNs: Long, budgetNs: Long): Pair<Int, Int> {
        var pools = 0
        var detached = 0
        val q = ArrayDeque<View>(32)
        q.add(root)
        var n = 0
        while (q.isNotEmpty() && n < 80 && (System.nanoTime() - startNs) < budgetNs) {
            val cur = q.poll() ?: continue
            n++
            if (isProtectedLiveView(cur)) continue
            val res = softStripSingleView(cur, allowFrescoDetach = !cur.isShown)
            if (res.clearedPool) pools++
            if (res.stripped && isDraweeViewInstance(cur)) detached++
            if (cur is ViewGroup && cur !is WebView) {
                for (i in 0 until cur.childCount) {
                    q.add(cur.getChildAt(i))
                }
            }
        }
        return pools to detached
    }

    private fun resolveFrescoTrimTypeClass(cl: ClassLoader): Class<*>? {
        return XposedHelpers.findClassIfExists("com.facebook.common.memory.MemoryTrimType", cl)
            ?: XposedHelpers.findClassIfExists("X.1LN5", cl)
    }

    private fun syncRegistryTrimmables4150(cl: ClassLoader) {
        runCatching {
            val holderCls = XposedHelpers.findClassIfExists("X.1J9K", cl) ?: return@runCatching
            val reg = XposedHelpers.getStaticObjectField(holderCls, "LIZ") ?: return@runCatching
            val set = XposedHelpers.getObjectField(reg, "LIZ") as? Iterable<*> ?: return@runCatching
            for (item in set) {
                if (item != null) frescoTrimmables.add(item)
            }
        }
    }

    private fun trimKnownImagePoolsWithType(cl: ClassLoader, trimType: Any, releaseEvictable: Boolean): Int {
        var count = 0
        // A. 所有拦截到的 CountingMemoryCache
        val caches = synchronized(countingMemoryCaches) { ArrayList(countingMemoryCaches) }
        for (cache in caches) {
            if (cache == null) continue
            val ok = runCatching {
                XposedHelpers.callMethod(cache, "trim", trimType)
                if (releaseEvictable) {
                    XposedHelpers.callMethod(cache, "LJ")
                }
                true
            }.getOrDefault(false)
            if (ok) count++
        }

        // B. 41.5.0 Lighten 动图帧池 X.1LCI.LIZ (X.1LCH) -> LIZ: CountingMemoryCache / LIZIZ()
        runCatching {
            val lciCls = XposedHelpers.findClassIfExists("X.1LCI", cl) ?: return@runCatching
            val lch = XposedHelpers.getStaticObjectField(lciCls, "LIZ") ?: return@runCatching
            val cache = runCatching { XposedHelpers.getObjectField(lch, "LIZ") }.getOrNull()
            if (cache != null) {
                countingMemoryCaches.add(cache)
                capCountingMemoryCacheSize(cache, 16 * 1024 * 1024, 192)
                XposedHelpers.callMethod(cache, "trim", trimType)
                count++
            }
            if (releaseEvictable) {
                XposedHelpers.callMethod(lch, "LIZIZ")
            }
        }

        // C. 41.5.0 Emoji 缓存池 X.1LCM.LIZIZ (CountingMemoryCache, 默认最高 30MB；不写 static final 基本类型，统一由 LJIJJ Hook + capCountingMemoryCacheSize 动态收紧)
        runCatching {
            val lcmCls = XposedHelpers.findClassIfExists("X.1LCM", cl) ?: return@runCatching
            val emojiCache = XposedHelpers.getStaticObjectField(lcmCls, "LIZIZ") ?: return@runCatching
            countingMemoryCaches.add(emojiCache)
            capCountingMemoryCacheSize(emojiCache, 12 * 1024 * 1024, 160)
            XposedHelpers.callMethod(emojiCache, "trim", trimType)
            if (releaseEvictable) {
                XposedHelpers.callMethod(emojiCache, "LJ")
            }
            count++
        }
        return count
    }

    /**
     * 基于 41.5.0 DEX 字节码实证 X.1LBg 字段语义（见 CountingMemoryCache.LIZLLL / LJIILLIIL / LX/1LBj）：
     * - LIZ    = scaleMode (int)
     * - LIZIZ  = maxCacheSize (bytes)
     * - LIZJ   = maxCacheEntries (count)
     * - LIZLLL = maxEvictionQueueSize (bytes，默认常为 Integer.MAX_VALUE)
     * - LJ     = maxCacheEntrySize (bytes！单条图片/动图帧允许入缓存的最大字节数，绝不能设成条目数！)
     */
    private fun capCountingMemoryCacheSize(
        cache: Any,
        maxCapBytes: Int,
        maxEntries: Int = 256
    ) {
        runCatching {
            val params = XposedHelpers.getObjectField(cache, "g") ?: return@runCatching
            val curSize = XposedHelpers.getIntField(params, "LIZIZ")
            if (curSize > maxCapBytes) {
                XposedHelpers.setIntField(params, "LIZIZ", maxCapBytes)
            }
            val curEntries = XposedHelpers.getIntField(params, "LIZJ")
            if (curEntries > maxEntries) {
                XposedHelpers.setIntField(params, "LIZJ", maxEntries)
            }
            val maxEvictBytes = (maxCapBytes / 2).coerceAtLeast(1024 * 1024)
            val curEvictSize = XposedHelpers.getIntField(params, "LIZLLL")
            if (curEvictSize > maxEvictBytes) {
                XposedHelpers.setIntField(params, "LIZLLL", maxEvictBytes)
            }
            val maxEntryBytes = if (maxCapBytes <= 12 * 1024 * 1024) 2 * 1024 * 1024 else 4 * 1024 * 1024
            val curEntryBytes = XposedHelpers.getIntField(params, "LJ")
            if (curEntryBytes > maxEntryBytes) {
                XposedHelpers.setIntField(params, "LJ", maxEntryBytes)
            }
        }
    }

    /**
     * 前台低侵入协同修剪（严格 45s 冷却）：
     * 1. 清空 TextLine.sCached 静态池断开泄漏根引用；
     * 2. 调用 WindowManagerGlobal.trimMemory(TRIM_MEMORY_UI_HIDDEN = 20) 释放离屏渲染与字形缓存；
     * 3. 异步请求 VMRuntime.requestConcurrentGC()，不阻塞主线程。
     */
    fun triggerForegroundLightweightTrimIfNeeded() {
        val now = SystemClock.elapsedRealtime()
        val prev = lastLightweightTrimAtMs.get()
        if (now - prev < LIGHTWEIGHT_TRIM_COOLDOWN_MS) return
        if (!lastLightweightTrimAtMs.compareAndSet(prev, now)) return

        mainHandler.post {
            runCatching {
                val textLineCls = Class.forName("android.text.TextLine")
                val f = textLineCls.getDeclaredField("sCached")
                f.isAccessible = true
                val arr = f.get(null) as? Array<*>
                if (arr != null) {
                    synchronized(arr) {
                        for (i in arr.indices) {
                            @Suppress("UNCHECKED_CAST")
                            (arr as Array<Any?>)[i] = null
                        }
                    }
                }
            }
            runCatching {
                val wmgCls = Class.forName("android.view.WindowManagerGlobal")
                val inst = wmgCls.getDeclaredMethod("getInstance").invoke(null)
                if (inst != null) {
                    val trimM = wmgCls.getDeclaredMethod("trimMemory", Int::class.javaPrimitiveType)
                    trimM.isAccessible = true
                    trimM.invoke(inst, ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                }
            }
            runCatching {
                val vmCls = Class.forName("dalvik.system.VMRuntime")
                val rt = vmCls.getDeclaredMethod("getRuntime").invoke(null)
                if (rt != null) {
                    vmCls.getDeclaredMethod("requestConcurrentGC").invoke(rt)
                }
            }
            // 后台线程异步把 jemalloc 里已经 free() 掉的空闲页还给系统（解决 100MB+ Free 滞留）
            ExtremeMemSlimmer.triggerPurgeAllocatorOnlyAsync("离屏清理后归还空闲页")
        }
    }

    private fun registerSecondaryActivityStopCallbacks(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (isMainActivity(activity)) {
                    mainActivityRef = WeakReference(activity)
                }
            }

            override fun onActivityStarted(activity: Activity) {
                if (isMainActivity(activity)) {
                    mainActivityRef = WeakReference(activity)
                    return
                }
                if (isProtectedActivity(activity)) return
                val decor = runCatching { activity.window?.peekDecorView() }.getOrNull() ?: return
                restoreSoftDetachedSubtree(decor)
            }

            override fun onActivityResumed(activity: Activity) {
                if (isMainActivity(activity)) {
                    mainActivityRef = WeakReference(activity)
                    val actRef = WeakReference(activity)
                    mainHandler.postDelayed({
                        val act = actRef.get() ?: return@postDelayed
                        enqueueOffscreenMainActivityScan(act, "返回主页离屏清理")
                    }, 600L)
                }
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                val cfg = HostRuntime.config
                if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                if (isProtectedActivity(activity)) return
                if (activity.isChangingConfigurations || activity.isDestroyed) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    if (activity.isInMultiWindowMode || activity.isInPictureInPictureMode) return
                }
                val decor = runCatching { activity.window?.peekDecorView() }.getOrNull() ?: return
                val actRef = WeakReference(activity)
                val rootRef = WeakReference(decor)
                val actId = System.identityHashCode(activity)
                val label = "Stop:${activity.javaClass.simpleName}"
                val category = classifyPage(activity.javaClass.name)

                mainHandler.postDelayed({
                    runCatching {
                        val act = actRef.get() ?: return@runCatching
                        if (act.isDestroyed || act.window?.peekDecorView()?.windowVisibility == View.VISIBLE) {
                            return@runCatching
                        }
                        val root = rootRef.get() ?: return@runCatching
                        enqueueRootOnMainThread(
                            root = root,
                            label = label,
                            category = category,
                            mode = CleanMode.SOFT_HIDDEN_TAB,
                            ownerActivityId = actId,
                            ownerActivityRef = actRef
                        )
                    }
                }, 250L)
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun hookFragmentHiddenChanged(cl: ClassLoader) {
        val fragClassNames = listOf(
            "androidx.fragment.app.Fragment",
            "android.support.v4.app.Fragment"
        )
        for (fragName in fragClassNames) {
            runCatching {
                val fragCls = XposedHelpers.findClassIfExists(fragName, cl) ?: return@runCatching
                XposedHelpers.findAndHookMethod(
                    fragCls,
                    "onHiddenChanged",
                    Boolean::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                            val frag = param.thisObject ?: return
                            val fName = frag.javaClass.name
                            if (fName.startsWith("com.dyclean.searchmid")) return
                            val hidden = param.args.firstOrNull() as? Boolean ?: return
                            val view = runCatching {
                                XposedHelpers.callMethod(frag, "getView") as? View
                            }.getOrNull() ?: return

                            if (!hidden) {
                                restoreSoftDetachedSubtree(view)
                                return
                            }

                            val fragRef = WeakReference(frag)
                            val viewRef = WeakReference(view)
                            val hostAct = runCatching {
                                XposedHelpers.callMethod(frag, "getActivity") as? Activity
                            }.getOrNull()
                            val hostId = if (hostAct != null) System.identityHashCode(hostAct) else 0
                            val hostRef = hostAct?.let { WeakReference(it) }
                            val category = classifyPage(fName)
                            val label = "Hidden:${frag.javaClass.simpleName}"

                            mainHandler.postDelayed({
                                runCatching {
                                    val f = fragRef.get() ?: return@runCatching
                                    val stillHidden = (runCatching {
                                        XposedHelpers.callMethod(f, "isHidden") as? Boolean
                                    }.getOrNull()) == true
                                    val v = viewRef.get() ?: return@runCatching
                                    if (!stillHidden && v.isShown) return@runCatching
                                    enqueueRootOnMainThread(
                                        root = v,
                                        label = label,
                                        category = category,
                                        mode = CleanMode.SOFT_HIDDEN_TAB,
                                        ownerActivityId = hostId,
                                        ownerActivityRef = hostRef
                                    )
                                }
                            }, 400L)
                        }
                    }
                )
            }
        }
    }

    private fun hookFragmentOnDestroyView(cl: ClassLoader) {
        val fragClassNames = listOf(
            "androidx.fragment.app.Fragment",
            "android.support.v4.app.Fragment"
        )
        for (fragName in fragClassNames) {
            runCatching {
                val fragCls = XposedHelpers.findClassIfExists(fragName, cl) ?: return@runCatching
                XposedHelpers.findAndHookMethod(
                    fragCls,
                    "onDestroyView",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                            val frag = param.thisObject ?: return
                            val fName = frag.javaClass.name
                            if (fName.startsWith("com.dyclean.searchmid")) return
                            val view = runCatching {
                                XposedHelpers.callMethod(frag, "getView") as? View
                            }.getOrNull() ?: return

                            val hostAct = runCatching {
                                XposedHelpers.callMethod(frag, "getActivity") as? Activity
                            }.getOrNull()
                            val hostId = if (hostAct != null) System.identityHashCode(hostAct) else 0
                            val hostRef = hostAct?.let { WeakReference(it) }
                            val viewRef = WeakReference(view)
                            val category = classifyPage(fName)
                            val label = "Frag:${frag.javaClass.simpleName}"

                            mainHandler.postDelayed({
                                runCatching {
                                    val v = viewRef.get() ?: return@runCatching
                                    if (v.isAttachedToWindow) return@runCatching
                                    enqueueRootOnMainThread(
                                        root = v,
                                        label = label,
                                        category = category,
                                        mode = CleanMode.HARD_DESTROY,
                                        ownerActivityId = hostId,
                                        ownerActivityRef = hostRef
                                    )
                                }
                            }, 200L)
                        }
                    }
                )
            }
        }
    }

    private fun hookRecyclerViewPoolOwnership(cl: ClassLoader) {
        val rvClassNames = listOf(
            "androidx.recyclerview.widget.RecyclerView",
            "android.support.v7.widget.RecyclerView"
        )
        for (rvName in rvClassNames) {
            runCatching {
                val rvCls = XposedHelpers.findClassIfExists(rvName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(rvCls, "setRecycledViewPool", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val rv = param.thisObject as? View ?: return
                        val pool = param.args.firstOrNull() ?: return
                        val act = unwrapActivity(rv.context) ?: return
                        val actId = System.identityHashCode(act)
                        recordPoolOwner(pool, actId)
                    }
                })
            }
        }
    }

    private fun hookFrescoTrimmableRegistry(cl: ClassLoader) {
        val candidateRegistries = listOf(
            "com.facebook.common.memory.NoOpMemoryTrimmableRegistry",
            "com.ss.android.ugc.aweme.legoImp.task.FrescoMemoryTrimmableRegistry",
            "com.bytedance.lighten.loader.FrescoMemoryTrimmableRegistry"
        )
        for (regName in candidateRegistries) {
            runCatching {
                val regCls = XposedHelpers.findClassIfExists(regName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(regCls, "registerMemoryTrimmable", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val trimmable = param.args.firstOrNull() ?: return
                        frescoTrimmables.add(trimmable)
                    }
                })
            }
        }

        // 41.5.0 混淆体系精准对接：X.1J9L (MemoryTrimmableRegistry) & X.1J9K.LIZ
        runCatching {
            val obfRegCls = XposedHelpers.findClassIfExists("X.1J9L", cl) ?: return@runCatching
            XposedBridge.hookAllMethods(obfRegCls, "LIZ", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val trimmable = param.args.firstOrNull() ?: return
                    frescoTrimmables.add(trimmable)
                }
            })
        }
        syncRegistryTrimmables4150(cl)

        // 41.5.0 Fresco/Lighten CountingMemoryCache 实例捕获与永久封顶（构造 + LJIJJ 参数刷新后均锁死上限与驱逐队列）
        runCatching {
            val cacheCls = XposedHelpers.findClassIfExists(
                "com.facebook.imagepipeline.cache.CountingMemoryCache",
                cl
            ) ?: return@runCatching
            XposedBridge.hookAllConstructors(cacheCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val inst = param.thisObject ?: return
                    countingMemoryCaches.add(inst)
                    capCountingMemoryCacheSize(inst, currentCacheCapBytes, currentCacheCapEntries)
                }
            })
            XposedBridge.hookAllMethods(cacheCls, "LJIJJ", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val inst = param.thisObject ?: return
                    countingMemoryCaches.add(inst)
                    capCountingMemoryCacheSize(inst, currentCacheCapBytes, currentCacheCapEntries)
                }
            })
        }
    }

    private fun recordPoolOwner(pool: Any, actId: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val owners = poolOwners.getOrPut(pool) { HashSet(2) }
            owners.add(actId)
        } else {
            mainHandler.post {
                val owners = poolOwners.getOrPut(pool) { HashSet(2) }
                owners.add(actId)
            }
        }
    }

    private fun enqueueRootOnMainThread(
        root: View,
        label: String,
        category: String,
        mode: CleanMode,
        ownerActivityId: Int,
        ownerActivityRef: WeakReference<Activity>?
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val pendingRoot = WeakReference(root)
            mainHandler.post {
                val liveRoot = pendingRoot.get() ?: return@post
                enqueueRootOnMainThread(liveRoot, label, category, mode, ownerActivityId, ownerActivityRef)
            }
            return
        }
        while (pendingTasks.size >= MAX_PENDING_TASKS) {
            pendingTasks.pollFirst()
        }
        val dm = root.resources?.displayMetrics
        val screenW = dm?.widthPixels ?: 1080
        val screenH = dm?.heightPixels ?: 2400

        // Idle work must not outlive the last real owner of a view tree.
        val queue = ArrayDeque<WeakReference<View>>(8)
        queue.addLast(WeakReference(root))
        pendingTasks.addLast(
            TeardownTask(
                label = label,
                category = category,
                mode = mode,
                ownerActivityId = ownerActivityId,
                ownerActivityRef = ownerActivityRef,
                screenW = screenW,
                screenH = screenH,
                queue = queue
            )
        )
        scheduleIdleSliceLocked()
    }

    private fun scheduleIdleSliceLocked() {
        if (!idleScheduled.compareAndSet(false, true)) return
        try {
            Looper.myQueue().addIdleHandler(idleHandler)
        } catch (_: Throwable) {
            idleScheduled.set(false)
            mainHandler.postDelayed({
                if (pendingTasks.isNotEmpty()) {
                    processSliceOnMainThread()
                }
            }, 32L)
        }
    }

    private fun processSliceOnMainThread(): Boolean {
        val deadlineNs = SystemClock.elapsedRealtimeNanos() + SLICE_BUDGET_NS
        var processedNodes = 0

        while (pendingTasks.isNotEmpty() && processedNodes < MAX_NODES_PER_SLICE) {
            val task = pendingTasks.peekFirst() ?: break

            while (task.queue.isNotEmpty() &&
                processedNodes < MAX_NODES_PER_SLICE &&
                task.visitedNodes < MAX_NODES_PER_ROOT
            ) {
                // Dead entries still consume the slice budget.
                processedNodes++
                task.visitedNodes++
                val v = task.queue.pollLast()?.get() ?: continue

                when (task.mode) {
                    CleanMode.HARD_DESTROY -> {
                        if (v.isAttachedToWindow) continue
                        val clearedPool = stripDestroyedViewSafely(v, task.ownerActivityId)
                        if (v is ViewGroup && v !is WebView) {
                            val childCount = runCatching { v.childCount }.getOrDefault(0)
                            for (i in 0 until childCount) {
                                val child = runCatching { v.getChildAt(i) }.getOrNull()
                                if (child != null) task.queue.addLast(WeakReference(child))
                            }
                            if (v !is android.widget.AdapterView<*>) {
                                runCatching { v.removeAllViews() }
                            }
                        }
                        if (clearedPool) task.poolsCleared++
                        task.strippedCount++
                    }

                    CleanMode.SOFT_HIDDEN_TAB -> {
                        if (isProtectedLiveView(v)) continue
                        // 若视图仍处于正常可见/淡入窗口，跳过；若仅平移离屏或透明但 isShown==true（含属性动画淡入期），仅清 RecyclerView 池而不做 Fresco onDetach 防白屏闪烁。
                        val actuallyHidden = !v.isAttachedToWindow || !v.isShown || v.windowVisibility != View.VISIBLE || v.visibility != View.VISIBLE
                        if (!actuallyHidden && !isOffscreenOrHidden(v, task.screenW, task.screenH)) continue
                        val res = softStripSingleView(v, allowFrescoDetach = actuallyHidden)
                        if (res.clearedPool) task.poolsCleared++
                        if (res.stripped) task.strippedCount++
                        if (v is ViewGroup && v !is WebView) {
                            val childCount = runCatching { v.childCount }.getOrDefault(0)
                            for (i in 0 until childCount) {
                                val child = runCatching { v.getChildAt(i) }.getOrNull()
                                if (child != null) task.queue.addLast(WeakReference(child))
                            }
                        }
                    }

                    CleanMode.SOFT_MAIN_SCAN -> {
                        if (isProtectedLiveView(v)) continue
                        val hiddenOrOffscreen = isOffscreenOrHidden(v, task.screenW, task.screenH)
                        if (hiddenOrOffscreen) {
                            val allowDetach = !v.isShown
                            val res = softStripSingleView(v, allowFrescoDetach = allowDetach)
                            if (res.clearedPool) task.poolsCleared++
                            if (res.stripped) task.strippedCount++
                        }
                        if (v is ViewGroup && v !is WebView) {
                            val childCount = runCatching { v.childCount }.getOrDefault(0)
                            for (i in 0 until childCount) {
                                val child = runCatching { v.getChildAt(i) }.getOrNull()
                                if (child != null) task.queue.addLast(WeakReference(child))
                            }
                        }
                    }
                }

                if ((processedNodes and 15) == 0 && SystemClock.elapsedRealtimeNanos() >= deadlineNs) {
                    break
                }
            }

            if (task.queue.isEmpty() || task.visitedNodes >= MAX_NODES_PER_ROOT) {
                pendingTasks.pollFirst()
                finishTaskStats(task)
            }

            if (SystemClock.elapsedRealtimeNanos() >= deadlineNs) {
                break
            }
        }

        val hasMore = pendingTasks.isNotEmpty()
        if (!hasMore) {
            idleScheduled.set(false)
        }
        return hasMore
    }

    private data class SoftStripResult(val stripped: Boolean, val clearedPool: Boolean)

    private fun isRecyclerViewInstance(view: View): Boolean {
        if (rvClass?.isInstance(view) == true) return true
        if (rvSupportClass?.isInstance(view) == true) return true
        return view.javaClass.name.contains("RecyclerView")
    }

    private fun isDraweeViewInstance(view: View): Boolean {
        if (draweeViewClass?.isInstance(view) == true) return true
        if (view !is ImageView) return false
        val clsName = view.javaClass.name
        return clsName.contains("Drawee", ignoreCase = true) ||
            clsName.contains("SmartImage", ignoreCase = true) ||
            clsName.contains("Fresco", ignoreCase = true) ||
            clsName.contains("RemoteImage", ignoreCase = true) ||
            clsName.contains("LightenImage", ignoreCase = true)
    }

    private fun softStripSingleView(view: View, allowFrescoDetach: Boolean): SoftStripResult {
        var stripped = false
        var clearedPool = false

        if (isRecyclerViewInstance(view)) {
            val ok = clearRecyclerViewCacheAndPoolSafely(view)
            if (ok) {
                clearedPool = true
                stripped = true
            }
        }

        if (allowFrescoDetach && isDraweeViewInstance(view)) {
            if (softDetachedViews[view] != true) {
                val detached = runCatching {
                    val hasCtrl = findCachedMethod(view.javaClass, "hasController", 0)?.invoke(view) as? Boolean
                    if (hasCtrl == false) return@runCatching false
                    val holder = findCachedMethod(view.javaClass, "getHolder", 0)?.invoke(view)
                    if (holder != null) {
                        val onDetachM = findCachedMethod(holder.javaClass, "onDetach", 0)
                        if (onDetachM != null) {
                            onDetachM.invoke(holder)
                            true
                        } else false
                    } else false
                }.getOrDefault(false)
                if (detached) {
                    softDetachedViews[view] = true
                    stripped = true
                }
            }
        }

        return SoftStripResult(stripped = stripped, clearedPool = clearedPool)
    }

    fun restoreSoftDetachedSubtree(root: View) {
        if (softDetachedViews.isEmpty()) return
        val stack = ArrayDeque<View>(64)
        stack.addLast(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 4_000) {
            val v = stack.pollLast() ?: break
            visited++
            if (softDetachedViews.remove(v) == true) {
                runCatching {
                    val holder = findCachedMethod(v.javaClass, "getHolder", 0)?.invoke(v)
                    if (holder != null) {
                        findCachedMethod(holder.javaClass, "onAttach", 0)?.invoke(holder)
                    }
                }
            }
            if (v is ViewGroup && v !is WebView) {
                val childCount = runCatching { v.childCount }.getOrDefault(0)
                for (i in 0 until childCount) {
                    val child = runCatching { v.getChildAt(i) }.getOrNull()
                    if (child != null) stack.addLast(child)
                }
            }
        }
    }

    fun clearRecyclerViewCacheAndPoolSafely(rv: View): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        var didWork = false
        val computingLayout = runCatching {
            findCachedMethod(rv.javaClass, "isComputingLayout", 0)?.invoke(rv) as? Boolean
        }.getOrNull() == true
        if (computingLayout) return false
        runCatching {
            findCachedMethod(rv.javaClass, "stopScroll", 0)?.invoke(rv)
        }
        runCatching {
            val setCacheM = findCachedMethod(rv.javaClass, "setItemViewCacheSize", 1)
            setCacheM?.invoke(rv, 0)
            // 反射清空 mRecycler.mCachedViews（字段按类缓存；仅主线程且非 computingLayout）
            runCatching {
                val recyclerField = findCachedField(rv.javaClass, "mRecycler")
                if (recyclerField != null) {
                    val recycler = recyclerField.get(rv)
                    if (recycler != null) {
                        val clearCachedM = findCachedMethod(recycler.javaClass, "recycleAndClearCachedViews", 0)
                        if (clearCachedM != null) {
                            clearCachedM.invoke(recycler)
                            didWork = true
                        }
                    }
                }
            }
            val pool = findCachedMethod(rv.javaClass, "getRecycledViewPool", 0)?.invoke(rv)
            if (pool != null) {
                findCachedMethod(pool.javaClass, "clear", 0)?.invoke(pool)
                didWork = true
            }
            setCacheM?.invoke(rv, 2)
        }
        return didWork
    }

    private fun isProtectedLiveView(view: View): Boolean {
        if (view is SurfaceView || view is TextureView) return true
        if (view.hasTransientState()) return true
        if (view.animation != null && !view.animation.hasEnded()) return true
        return false
    }

    private fun isOffscreenOrHidden(view: View, screenW: Int, screenH: Int): Boolean {
        if (!view.isAttachedToWindow) return true
        if (!view.isShown) return true
        if (view.visibility != View.VISIBLE) return true
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return false
        view.getLocationOnScreen(tmpLoc)
        val left = tmpLoc[0]
        val top = tmpLoc[1]
        val right = left + w
        val bottom = top + h
        if (right <= 0 || bottom <= 0 || left >= screenW || top >= screenH) {
            return true
        }
        if (!view.getGlobalVisibleRect(tmpRect) || tmpRect.isEmpty) {
            return true
        }
        return false
    }

    private fun stripDestroyedViewSafely(view: View, ownerActivityId: Int): Boolean {
        var clearedPool = false
        val clsName = view.javaClass.name

        runCatching {
            view.setOnClickListener(null)
            view.setOnLongClickListener(null)
            view.setOnTouchListener(null)
            view.onFocusChangeListener = null
        }

        runCatching {
            view.background?.callback = null
            view.background = null
        }

        if (view is ImageView) {
            if (isDraweeViewInstance(view)) {
                runCatching {
                    findCachedMethod(view.javaClass, "setController", 1)?.invoke(view, null)
                }
            }
            runCatching {
                view.drawable?.callback = null
                view.setImageDrawable(null)
            }
        }

        if (isRecyclerViewInstance(view)) {
            runCatching {
                val setCacheM = findCachedMethod(view.javaClass, "setItemViewCacheSize", 1)
                setCacheM?.invoke(view, 0)
                val getPoolM = findCachedMethod(view.javaClass, "getRecycledViewPool", 0)
                val pool = getPoolM?.invoke(view)
                if (pool != null) {
                    val owners = poolOwners[pool]
                    val isPrivateToDeadActivity = owners == null ||
                        owners.isEmpty() ||
                        (ownerActivityId != 0 && owners.size == 1 && owners.contains(ownerActivityId))
                    if (isPrivateToDeadActivity) {
                        findCachedMethod(pool.javaClass, "clear", 0)?.invoke(pool)
                        poolOwners.remove(pool)
                        clearedPool = true
                    } else if (ownerActivityId != 0) {
                        owners.remove(ownerActivityId)
                    }
                }
            }
            runCatching {
                findCachedMethod(view.javaClass, "setAdapter", 1)?.invoke(view, null)
            }
        }

        if (view is WebView && !view.isAttachedToWindow) {
            runCatching { view.stopLoading() }
        }

        softDetachedViews.remove(view)
        return clearedPool
    }

    private fun finishTaskStats(task: TeardownTask) {
        if (task.strippedCount <= 0 && task.poolsCleared <= 0) return
        totalPagesCleaned.incrementAndGet()
        if (task.strippedCount > 0) {
            totalViewsStripped.addAndGet(task.strippedCount.toLong())
            HostRuntime.recordViewsStripped(task.label, task.strippedCount)
        }
        if (task.poolsCleared > 0) {
            totalPoolsCleared.addAndGet(task.poolsCleared)
        }
        if (task.strippedCount >= 12 || task.poolsCleared > 0) {
            HostRuntime.log(
                LogLevel.HIT,
                "LEAK",
                "离屏清理完成 [${task.category}]",
                "${task.label} | 清理视图=${task.strippedCount} | 清列表池=${task.poolsCleared}"
            )
            triggerForegroundLightweightTrimIfNeeded()
        }
    }

    private fun isMainActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        val simple = activity.javaClass.simpleName
        return simple.equals("MainActivity", ignoreCase = true) || name.endsWith(".main.MainActivity")
    }

    private fun isProtectedActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        val simple = activity.javaClass.simpleName
        if (name.startsWith("com.dyclean.searchmid")) return true
        if (isMainActivity(activity) ||
            name.contains(".splash.", ignoreCase = true) ||
            simple.contains("Splash", ignoreCase = true)
        ) {
            return true
        }
        val lower = name.lowercase()
        if (lower.contains(".login.") ||
            lower.contains(".account.") ||
            lower.contains(".pay.") ||
            lower.contains(".wallet.") ||
            lower.contains(".record.") ||
            lower.contains("permission")
        ) {
            return true
        }
        return false
    }

    private fun classifyPage(clsName: String): String {
        val lower = clsName.lowercase()
        return when {
            lower.contains("shopping") || lower.contains("productdetail") || lower.contains("mall") || lower.contains("ecom") -> "商城"
            lower.contains(".live.") || lower.contains("liveplay") || lower.contains("liveroom") -> "直播"
            lower.contains("comment") -> "评论区"
            lower.contains("profile") || lower.contains("userprofile") -> "个人主页"
            lower.contains("ultradetail") || lower.contains("detail") -> "详情页"
            lower.contains("search") -> "搜索页"
            lower.contains("imviewzoom") || lower.contains(".im.") || lower.contains("session") -> "聊天页"
            else -> "二级页"
        }
    }

    private fun unwrapActivity(ctx: android.content.Context?): Activity? {
        var cur = ctx
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is Activity) return cur
            cur = (cur as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    private fun findCachedMethod(cls: Class<*>, name: String, paramCount: Int): Method? {
        val key = "${cls.name}#$name#$paramCount"
        methodCache[key]?.let { return it.method }
        var c: Class<*>? = cls
        var found: Method? = null
        while (c != null && c != Any::class.java && found == null) {
            val methods = runCatching { c.declaredMethods }.getOrNull()
            if (methods != null) {
                for (m in methods) {
                    if (m.name == name && m.parameterTypes.size == paramCount) {
                        runCatching { m.isAccessible = true }
                        found = m
                        break
                    }
                }
            }
            c = c.superclass
        }
        methodCache[key] = MethodSlot(found)
        return found
    }

    private fun findCachedField(cls: Class<*>, name: String): java.lang.reflect.Field? {
        val key = "${cls.name}#$name"
        fieldCache[key]?.let { return it.field }
        var c: Class<*>? = cls
        var found: java.lang.reflect.Field? = null
        while (c != null && c != Any::class.java && found == null) {
            val f = runCatching { c.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                runCatching { f.isAccessible = true }
                found = f
                break
            }
            c = c.superclass
        }
        fieldCache[key] = FieldSlot(found)
        return found
    }
}
