package com.dyclean.searchmid.hook

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

/**
 * 抖音原生内存回收引擎（ExtremeMemSlimmer v3.4.0 — 三级纯净文件页快速精确回收版）：
 *
 * 1. 原生 ARM64 JNI（libdymemtrim.so v3.4.0）：
 *    - nativeTrimCleanPages(deep)：deep=true 时扫 /proc/self/smaps + /proc/self/pagemap，
 *      仅对 PM_PRESENT && PM_FILE 纯文件干净页执行 MADV_DONTNEED，跳过脏页/RELRO COW 页，
 *      返回低 24 位 dn_kb、bit[24..47] skipped_dirty_pages；
 *    - nativePurgeAllocator()：零反射直调分配器空页回收（Scudo M_PURGE_ALL -> M_PURGE -> malloc_trim(0)）。
 * 2. 单例收敛可回收 Worker 执行器 + purgeInFlight 并发去重，消除重复 mallopt(-104) 全堆锁扫描。
 * 3. 冷启 12s 与 24s 仅调用 triggerPurgeAllocatorOnly，全量 Pagemap MADV_DONTNEED 集中留给退后台。
 * 4. 一次性缓存 VMRuntime / ScudoMallopt / ShrinkerNativeHolder / PrePageFaultOpt 反射句柄。
 */
object ExtremeMemSlimmer {
    private val installed = AtomicBoolean(false)
    private val buildSpoofed = AtomicBoolean(false)
    private val nativeLoaded = AtomicBoolean(false)
    private val purgeInFlight = AtomicBoolean(false)
    private val dexRemapInFlight = AtomicBoolean(false)
    private val tailPurgeScheduled = AtomicBoolean(false)
    private val handlesCached = AtomicBoolean(false)
    private val lastReclaimAt = AtomicLong(0L)
    private val isAppInBackground = AtomicBoolean(false)
    private val enteredBackgroundAtMs = AtomicLong(0L)
    private val lastAllocatorPurgeAtMs = AtomicLong(0L)
    private val lastFgColdPageTrimAtMs = AtomicLong(0L)
    private val nextAllowedPurgeAtMs = AtomicLong(0L)
    private val currentBackoffMs = AtomicLong(30_000L)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var slimEnabled: Boolean = true
    @Volatile private var hostClassLoader: ClassLoader? = null
    @Volatile private var hostApp: Application? = null

    // 缓存反射句柄（零重复 Class.forName / findClassIfExists）
    @Volatile private var vmRuntimeObj: Any? = null
    @Volatile private var vmTrimHeapMethod: Method? = null
    @Volatile private var vmSetTargetHeapUtilizationMethod: Method? = null
    @Volatile private var scudoConfigured = false
    @Volatile private var artUtilConfigured = false
    @Volatile private var malloptGuardOk = false
    @Volatile private var dlopenGuardOk = false
    @Volatile private var scudoSetOptionMethod: Method? = null
    @Volatile private var shrinkerEnsureInitedMethod: Method? = null
    @Volatile private var shrinkerMallocMethod: Method? = null
    @Volatile private var shrinkerWebviewMethod: Method? = null
    @Volatile private var munlockCodeItemMethod: Method? = null
    @Volatile private var munlockInBgMethod: Method? = null
    @Volatile private var ttWebIsLoadedMethod: Method? = null

    // 共享可回收单线程 Worker（空闲 30s 自动退出，消除频繁 Thread.start）
    private val workerExecutor = ThreadPoolExecutor(
        0,
        1,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { r ->
        Thread(r, "DyClean-SlimWorker").apply { isDaemon = true }
    }

    private const val JATO_MEM_MANAGER = "com.bytedance.common.jato.boost.MemoryManager"
    private const val JATO_PRE_PAGE_FAULT = "com.bytedance.common.jato.boost.PrePageFaultOpt"
    private const val JATO_VDEX_OPT = "com.bytedance.common.jato.memory.VdexOptimizer"
    private const val JATO_GC_BLOCKER = "com.bytedance.common.jato.memory.gcblocker.GcBlocker"
    private const val JATO_HEAP_TARGET = "com.bytedance.common.jato.memory.HeapTargetOpt"
    private const val JATO_MIN_FREE_HEAP = "com.bytedance.common.jato.memory.MinFreeHeapOpt"
    private const val JATO_MADVISE_FREE = "com.bytedance.common.jato.memory.MadviseFreeOpt"
    private const val JATO_MALLOPT = "com.bytedance.common.jato.boost.MalloptOptimizer"
    private const val JATO_SHRINKER_NATIVE = "com.bytedance.common.jato.shrinker.ShrinkerNativeHolder"
    private const val TTWEB_SDK = "com.bytedance.lynx.webview.TTWebSdk"

    private const val QUOTA_CAP_MB = 128
    private const val FAKE_TOTAL_MEM_BYTES = 3L * 1024L * 1024L * 1024L
    private const val FAKE_AVAIL_MEM_BYTES = 768L * 1024L * 1024L
    private const val PERIODIC_LIGHT_PURGE_MS = 60_000L
    private const val BG_DWELL_BEFORE_PERIODIC_MS = 15_000L
    private const val PURGE_BACKOFF_MIN_MS = 30_000L
    private const val PURGE_BACKOFF_MAX_MS = 45_000L
    private const val MIN_EFFECTIVE_RECLAIM_KB = 16_384L // 16 MB
    private const val SCUDO_MALLOPT_CLASS = "com.bytedance.sysoptimizer.ScudoMallopt"
    private const val SCUDO_M_PURGE_ALL = -104
    private const val SCUDO_M_PURGE = -101
    private const val MASK_U24 = 0xFFFFFFL

    @JvmStatic
    private external fun nativeConfigureAllocator(): Int

    @JvmStatic
    private external fun nativeInstallMalloptGuard(): Int

    @JvmStatic
    private external fun nativeInstallDlopenGuard(): Int

    @JvmStatic
    private external fun nativeGetDlopenBlockedCount(): Long

    @JvmStatic
    private external fun nativeRemapAnonDexToFile(): Long

    @JvmStatic
    private external fun nativeReadSmapsQuickStats(): Long

    @JvmStatic
    private external fun nativeTrimCleanPages(deep: Boolean): Long

    @JvmStatic
    private external fun nativeTrimCleanPagesEx(mode: Int): Long

    @JvmStatic
    private external fun nativePurgeAllocator(): Long

    @JvmStatic
    private external fun nativePurgeNativeCachesAndAllocator(): Long

    @JvmStatic
    private external fun nativeCppEngineVersion(): String

    @JvmStatic
    private external fun nativeCppAnalyzeAndPageout(mode: Int, minColdKb: Int): LongArray?

    /**
     * 仅在抖音进程内将静态 Build 字段伪装为 OPPO A5（PBAM00，3GB 低端档，v6.0 对照实测立省 ~90MB Native Heap + ~26MB Java Heap）：
     * 严格保留 Build.FINGERPRINT / Build.VERSION.* / Build.SUPPORTED_ABIS 不动，避免影响 MediaCodec/WebView/ABI。
     */
    fun applyOppoA5BuildSpoofEarly() {
        if (!buildSpoofed.compareAndSet(false, true)) return
        val targets = mapOf(
            "MODEL" to "PBAM00",
            "DEVICE" to "PBAM00",
            "PRODUCT" to "PBAM00",
            "BRAND" to "OPPO",
            "MANUFACTURER" to "OPPO",
            "BOARD" to "sdm450",
            "HARDWARE" to "qcom"
        )
        val buildCls = android.os.Build::class.java
        targets.forEach { (fieldName, value) ->
            runCatching {
                val f = buildCls.getDeclaredField(fieldName)
                f.isAccessible = true
                f.set(null, value)
            }
        }
    }

    fun install(app: Application, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        hostApp = app
        hostClassLoader = cl
        applyOppoA5BuildSpoofEarly()

        HostRuntime.addConfigListener { cfg ->
            slimEnabled = cfg.leakGuardEnabled && cfg.heapAutoTrimEnabled
        }

        val soReady = loadNativeTrimmer(app)
        ensureHandlesCached(cl)

        var blockedCount = 0
        if (hookBlockMethods(cl, JATO_MEM_MANAGER, listOf("pagePreFault", "nativePagePreFault"), "Jato预读")) {
            blockedCount++
        }
        if (hookBlockMethods(cl, JATO_PRE_PAGE_FAULT, listOf("prePageFault", "prePageFaultInner", "mlockCodeItem"), "Vdex预读")) {
            blockedCount++
        }
        if (hookBlockMethods(cl, JATO_VDEX_OPT, listOf("nativeOptimizeStartupMethods"), "Vdex优化预读")) {
            blockedCount++
        }
        if (hookBlockMethods(cl, JATO_GC_BLOCKER, listOf("startBlockGc", "requestBlockGc", "nativeStartBlockGc", "nativeRequestBlockGc"), "阻断GC屏蔽")) {
            blockedCount++
        }
        if (hookBlockMethods(cl, JATO_HEAP_TARGET, listOf("setTargetFootprint", "setTargetFootprintNative"), "堆目标膨胀")) {
            blockedCount++
        }
        if (hookBlockMethods(cl, JATO_MIN_FREE_HEAP, listOf("nativeSetMinFreeHeapPecent", "setOOMEFreeHeapThreshold"), "堆空闲膨胀")) {
            blockedCount++
        }
        if (hookBlockMethods(cl, "com.bytedance.sysoptimizer.HighLevelTrimMemory", listOf("disable"), "阻断HWUI高级Trim降级")) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.common.jato.gc.GCInfo",
                listOf(
                    "nativeSetForegroundHeapGrowthMultiplier",
                    "nativeSetMaxFree",
                    "nativeSetMinFree",
                    "nativeSetStopForNativeAllocs",
                    "nativeSetTargetFootprint",
                    "nativeSetTargetUtilization"
                ),
                "阻断GCInfo堆膨胀"
            )
        ) {
            blockedCount++
        }
        // v7.0.2（基于 libsysoptimizer.so / libjato.so / DEX 字节码实证）：
        // 阻断字节反向内存扩张：禁止吞掉 HWUI mallopt purge、禁止扩容独立 jemalloc arena、
        // 禁止劫持 ART SetIdealFootprint / 禁用 NativeAllocGC / requestTrim、
        // 禁止额外囤积 GraphicBuffer、GPU 纹理缓存扩张与 Lighten Bitmap 监控 ShadowHook。
        if (hookBlockMethods(
                cl,
                "com.bytedance.sysoptimizer.allocatorx.JemallocExtend",
                listOf(
                    "hwui_purge_control",
                    "extend_arena",
                    "renderthread_extend_arena",
                    "player_lib_extend_arena",
                    "art_extend_arena",
                    "other_core_libs_extend_arena",
                    "extend_arena_specific",
                    "extend_arena_specific_2",
                    "extend_multi_arena_to_auto"
                ),
                "阻断Jemalloc扩容与HWUI禁Purge"
            )
        ) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.sysoptimizer.allocatorx.HeapGCOptimizerV2",
                listOf(
                    "disable_native_alloc_gc",
                    "disable_request_trim",
                    "optimize",
                    "optimize_gc_step",
                    "set_values",
                    "set_gc_step_diff_value",
                    "set_max_heap_usage_add_gcdiff"
                ),
                "阻断ART理想堆水位劫持与禁GC"
            )
        ) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.sysoptimizer.NativeAllocatorOptimizer",
                listOf("do_set_extra_graphic_buffer", "do_set_gui_extra_graphic_buffer", "do_jemalloc_decay_opt"),
                "阻断额外GraphicBuffer与Decay拉长"
            )
        ) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.sysoptimizer.HeapGCOptimizer",
                listOf("heap_expand", "optimize"),
                "阻断ART堆强制扩张"
            )
        ) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.common.jato.gfx.RenderThreadOpt",
                listOf("nativePinImagesOpt", "nativeResourceCacheOpt"),
                "阻断GPU图片常驻Pin与纹理缓存扩张"
            )
        ) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.common.jato.jit.JitCompileMethodPriority",
                listOf("increaseCodeCache", "adjustJitCodeCacheGcThreshold", "keepJitCodeCacheMethod"),
                "阻断JIT代码缓存扩张与延迟回收"
            )
        ) {
            blockedCount++
        }
        if (hookBlockMethods(
                cl,
                "com.bytedance.lighten.core.bitmap.monitor.LightenBitmapMonitor",
                listOf("init"),
                "阻断LightenBitmapMonitor加载与ShadowHook"
            )
        ) {
            blockedCount++
        }
        runCatching {
            val smartCommentCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.ml.impl.comment.SmartCommentPreloadServiceImpl",
                cl
            ) ?: return@runCatching
            XposedHelpers.findAndHookMethod(smartCommentCls, "enable", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (slimEnabled) {
                        param.result = false
                    }
                }
            })
            blockedCount++
        }

        val quotaHooked = hookMemoryQuotaCap()

        // v6.5.0：T=0ms 立即尝试挂载 Scudo/ByteHook 守卫（覆盖 libnativeloader.so），并在 150ms/500ms/1500ms/6000ms 快速补挂抢在重库加载前生效
        if (soReady) {
            runCatching { applyNativeAndArtTuningOnce() }
            listOf(150L, 500L, 1_500L, 6_000L).forEach { delayMs ->
                mainHandler.postDelayed({
                    if (malloptGuardOk && dlopenGuardOk) return@postDelayed
                    workerExecutor.execute {
                        runCatching { retryByteHookGuardsIfNeeded() }
                    }
                }, delayMs)
            }
        } else {
            mainHandler.postDelayed({
                workerExecutor.execute {
                    runCatching { applyNativeAndArtTuningOnce() }
                }
            }, 1_500L)
        }
        // 冷启 12s：清理过期 dexback + Jato MadviseFree + 首轮分配器空页归还
        mainHandler.postDelayed({
            workerExecutor.execute {
                runCatching {
                    pruneStaleDexBackFiles(app)
                    applyNativeAndArtTuningOnce()
                    enableJatoMadviseFree(cl)
                    triggerPurgeAllocatorOnly("冷启首轮分配器归还")
                }
            }
        }, 12_000L)
        // 冷启 18s：首轮将匿名 r--p DEX 脏页转换为磁盘文件映射并回收
        mainHandler.postDelayed({
            workerExecutor.execute {
                runCatching { triggerDexBackRemap("冷启首轮匿名DEX转文件映射") }
            }
        }, 18_000L)
        mainHandler.postDelayed({
            workerExecutor.execute {
                runCatching {
                    retryByteHookGuardsIfNeeded()
                    triggerPurgeAllocatorOnly("boot_finish 后分配器归还")
                }
            }
            schedulePeriodicSlim()
        }, 24_000L)

        HostRuntime.log(
            LogLevel.INFO,
            "LEAK",
            "底层内存优化模块（v7.0.2）已挂载",
            "ARM64原生C/C++库=${if (soReady) "OK(v7.0.2)" else "FALLBACK"} · Jato/SysOpt拦截 $blockedCount 项 · OPPO A5(PBAM00)3GB档=${if (quotaHooked) "${QUOTA_CAP_MB}MB" else "OFF"} · DlopenGuard+SyscallGuard=ON"
        )
    }

    private fun applyNativeAndArtTuningOnce() {
        if (nativeLoaded.get() && !scudoConfigured) {
            scudoConfigured = true
            val mask = runCatching { nativeConfigureAllocator() }.getOrDefault(0)
            malloptGuardOk = runCatching { nativeInstallMalloptGuard() == 1 }.getOrDefault(false)
            dlopenGuardOk = runCatching { nativeInstallDlopenGuard() == 1 }.getOrDefault(false)
            HostRuntime.log(
                LogLevel.INFO,
                "LEAK",
                "Scudo原生调优已应用",
                "Decay0=${(mask and 1) != 0} | mask=$mask | MalloptGuard=${if (malloptGuardOk) "ON" else "OFF"} | DlopenGuard=${if (dlopenGuardOk) "ON" else "OFF"}"
            )
        }
        val rt = vmRuntimeObj
        val utilM = vmSetTargetHeapUtilizationMethod
        if (rt != null && utilM != null && !artUtilConfigured) {
            artUtilConfigured = true
            val ok = runCatching {
                utilM.invoke(rt, 0.72f)
                true
            }.getOrDefault(false)
            HostRuntime.log(
                LogLevel.INFO,
                "LEAK",
                "ART 紧凑堆利用率调优 (v6.7.0)",
                "targetHeapUtilization=0.72f (避开0.75撤离抖动线) | ok=$ok"
            )
        }
    }

    private fun ensureHandlesCached(cl: ClassLoader) {
        if (!handlesCached.compareAndSet(false, true)) return
        runCatching {
            val vmCls = Class.forName("dalvik.system.VMRuntime")
            val rt = XposedHelpers.findMethodExactIfExists(vmCls, "getRuntime")?.invoke(null)
            vmRuntimeObj = rt
            vmTrimHeapMethod = XposedHelpers.findMethodExactIfExists(vmCls, "trimHeap")
            vmSetTargetHeapUtilizationMethod = XposedHelpers.findMethodExactIfExists(
                vmCls,
                "setTargetHeapUtilization",
                java.lang.Float.TYPE
            )
        }
        runCatching {
            val scudoCls = XposedHelpers.findClassIfExists(SCUDO_MALLOPT_CLASS, cl) ?: return@runCatching
            scudoSetOptionMethod = XposedHelpers.findMethodExactIfExists(
                scudoCls,
                "setOption",
                android.content.Context::class.java,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE
            )
        }
        runCatching {
            val holderCls = XposedHelpers.findClassIfExists(JATO_SHRINKER_NATIVE, cl) ?: return@runCatching
            shrinkerEnsureInitedMethod = XposedHelpers.findMethodExactIfExists(holderCls, "ensureInited")
            shrinkerMallocMethod = XposedHelpers.findMethodExactIfExists(
                holderCls,
                "shrinkMallocNative",
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE
            )
            shrinkerWebviewMethod = XposedHelpers.findMethodExactIfExists(holderCls, "shrinkWebviewNative")
        }
        runCatching {
            val preCls = XposedHelpers.findClassIfExists(JATO_PRE_PAGE_FAULT, cl) ?: return@runCatching
            munlockCodeItemMethod = XposedHelpers.findMethodExactIfExists(preCls, "munlockCodeItem")
            munlockInBgMethod = XposedHelpers.findMethodExactIfExists(preCls, "munlockInBackground")
        }
        runCatching {
            val ttCls = XposedHelpers.findClassIfExists(TTWEB_SDK, cl) ?: return@runCatching
            ttWebIsLoadedMethod = XposedHelpers.findMethodExactIfExists(ttCls, "isTTWebView")
        }
    }

    private fun loadNativeTrimmer(app: Application): Boolean {
        if (nativeLoaded.get()) return true
        val apkPath = HostRuntime.modulePath
        if (apkPath.isBlank()) return false
        return runCatching {
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v340.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v400.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v420.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v500.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v600.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v620.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v630.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v650.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v651.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v691.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v700.so").delete() }
            runCatching { File(app.codeCacheDir, "dyclean_libdymemtrim_v701.so").delete() }
            val outFile = File(app.codeCacheDir, "dyclean_libdymemtrim_v702.so")
            val apkFile = File(apkPath)
            ZipFile(apkFile).use { zip ->
                val entry = zip.getEntry("lib/arm64-v8a/libdymemtrim.so") ?: return false
                val needExtract = !outFile.exists() ||
                    outFile.length() == 0L ||
                    outFile.length() != entry.size ||
                    outFile.lastModified() < apkFile.lastModified()
                if (needExtract) {
                    zip.getInputStream(entry).use { input ->
                        outFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    outFile.setReadable(true, false)
                    outFile.setExecutable(true, false)
                }
            }
            System.load(outFile.absolutePath)
            nativeLoaded.set(true)
            true
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "libdymemtrim.so 加载跳过", err.message ?: "")
        }.getOrDefault(false)
    }

    /**
     * 供 MemoryGuardEngine 同步前后台状态：
     * 前台绝不执行周期性冷页踢出或全堆锁扫描；退后台重置退避计时并记录驻留起点。
     */
    fun triggerPurgeAllocatorOnlyAsync(reason: String) {
        if (!slimEnabled || !nativeLoaded.get()) return
        workerExecutor.execute {
            runCatching { triggerPurgeAllocatorOnly(reason) }
        }
    }

    /**
     * v7.0.0 C++17 原生引擎异步入口：
     * - deepColdPageout = false（前台安全模式）：零分配读取 smaps_rollup + mallopt(M_PURGE_ALL/M_PURGE) 归还碎片空闲页；
     * - deepColdPageout = true（退后台模式）：额外对超大非热匿名冷页执行无损 MADV_COLD 标冷，让内核优先回收。
     */
    fun triggerCppMemTrimAsync(reason: String, deepColdPageout: Boolean = false) {
        if (!slimEnabled || !nativeLoaded.get()) return
        val now = System.currentTimeMillis()
        if (!deepColdPageout && now - lastAllocatorPurgeAtMs.get() < 35_000L) return
        if (!purgeInFlight.compareAndSet(false, true)) return
        workerExecutor.execute {
            try {
                if (!slimEnabled || deepColdPageout != isAppInBackground.get()) return@execute
                val bgAudioActive = isBgAudioActive()
                val effectivePageout = deepColdPageout && !bgAudioActive
                lastAllocatorPurgeAtMs.set(System.currentTimeMillis())
                val stats = runCatching {
                    nativeCppAnalyzeAndPageout(if (effectivePageout) 1 else 0, 512)
                }.getOrNull() ?: return@execute
                if (stats.size >= 5) {
                    val pssMb = stats[0] / 1024L
                    val dirtyMb = stats[1] / 1024L
                    val swapMb = stats[2] / 1024L
                    val coldMb = stats[3] / 1024L
                    val purgeCode = stats[4]
                    val ver = runCatching { nativeCppEngineVersion() }.getOrDefault("C++17")
                    val audioTag = if (deepColdPageout && bgAudioActive) " | 音频保护降级标冷" else ""
                    HostRuntime.log(
                        LogLevel.HIT,
                        "LEAK",
                        "C++17 原生内存回收 ($reason)",
                        "引擎=$ver | PSS=${pssMb}MB | PrivateDirty=${dirtyMb}MB | SwapPss=${swapMb}MB | 标冷=${coldMb}MB | Purge=$purgeCode$audioTag"
                    )
                }
            } finally {
                purgeInFlight.set(false)
            }
        }
    }

    fun onForegroundChanged(inBackground: Boolean) {
        val prev = isAppInBackground.getAndSet(inBackground)
        if (inBackground && !prev) {
            enteredBackgroundAtMs.set(System.currentTimeMillis())
            // 退后台重置退避，确保后台窗口可以立即执行一次有效归还
            currentBackoffMs.set(PURGE_BACKOFF_MIN_MS)
            nextAllowedPurgeAtMs.set(0L)
        } else if (!inBackground) {
            enteredBackgroundAtMs.set(0L)
        }
    }

    /**
     * 读取 /proc/self/smaps_rollup 的三项核心指标 (PssKb, PrivateDirtyKb, SwapPssKb)，
     * 严区分物理脏页、ZRAM 交换页与文件页，避免误判释放效果。
     */
    fun readSmapsRollupTripleKb(): Triple<Long, Long, Long>? {
        return runCatching {
            val f = File("/proc/self/smaps_rollup")
            if (!f.canRead()) return@runCatching null
            var pss = 0L
            var privDirty = 0L
            var swapPss = 0L
            f.forEachLine { line ->
                when {
                    line.startsWith("Pss:") -> pss = parseKbValue(line)
                    line.startsWith("Private_Dirty:") -> privDirty = parseKbValue(line)
                    line.startsWith("SwapPss:") -> swapPss = parseKbValue(line)
                }
            }
            if (pss > 0L || privDirty > 0L || swapPss > 0L) Triple(pss, privDirty, swapPss) else null
        }.getOrNull()
    }

    /**
     * 读取 /proc/self/smaps_rollup 的 Private_Dirty + SwapPss (KB)，
     * 真实衡量物理+ZRAM 总占用变化，防止“只把内存挪进 ZRAM 却误判已释放”的假象。
     */
    fun readRealFootprintKb(): Long {
        val t = readSmapsRollupTripleKb() ?: return -1L
        val sum = t.second + t.third
        return if (sum > 0L) sum else -1L
    }

    private fun parseKbValue(line: String): Long {
        val idx = line.indexOf(':')
        if (idx < 0) return 0L
        var num = 0L
        var started = false
        for (i in (idx + 1) until line.length) {
            val c = line[i]
            if (c in '0'..'9') {
                num = num * 10L + (c - '0')
                started = true
            } else if (started) {
                break
            }
        }
        return num
    }

    private fun schedulePeriodicSlim() {
        mainHandler.postDelayed({
            if (slimEnabled && isAppInBackground.get()) {
                val bgSince = enteredBackgroundAtMs.get()
                val now = System.currentTimeMillis()
                if (bgSince > 0L && now - bgSince >= BG_DWELL_BEFORE_PERIODIC_MS) {
                    workerExecutor.execute {
                        runCatching { triggerFastCodeMicroTrim() }
                    }
                }
            }
            schedulePeriodicSlim()
        }, PERIODIC_LIGHT_PURGE_MS)
    }

    /**
     * v6.7.0：仅限退后台驻留 >= 15s 后执行的低开销冷页轻量回收，彻底杜绝前台 10s 周期踢页引起的 150ms 掉帧。
     */
    fun triggerFastCodeMicroTrim(): Boolean {
        if (!slimEnabled) return false
        if (!isAppInBackground.get()) return false
        if (!purgeInFlight.compareAndSet(false, true)) return false
        return try {
            val cl = hostClassLoader
            if (cl != null) ensureHandlesCached(cl)
            if (nativeLoaded.get()) {
                runCatching { nativeTrimCleanPagesEx(3) }
            } else {
                val app = hostApp
                val setOpt = scudoSetOptionMethod
                if (app != null && setOpt != null) {
                    runCatching { setOpt.invoke(null, app, SCUDO_M_PURGE_ALL, 0) }
                }
            }
            val rt = vmRuntimeObj
            val trimM = vmTrimHeapMethod
            if (rt != null && trimM != null) {
                runCatching { trimM.invoke(rt) }
            }
            true
        } finally {
            purgeInFlight.set(false)
        }
    }

    /**
     * 前台软预算 / 返回主页专用异步原生回收（零代码页踢出、零 MADV_COLD）：
     * 释放已加载的 WCDB2 SQLite 页缓存 + TTText HarfBuzz 排版缓存 + Scudo/jemalloc M_PURGE_ALL + ART trimHeap。
     */
    fun triggerForegroundBudgetPurgeAsync(reason: String) {
        if (!slimEnabled) return
        workerExecutor.execute {
            runCatching { triggerPurgeAllocatorOnly(reason) }
        }
    }

    /**
     * 前台安全冷文件页异步微回收（返回 true 表示已投递异步任务，由其内部统一执行单次 Purge 避免并发抢锁）：
     * - 1,080–1,249 MiB：使用 mode=3（仅收纯净 vdex/r--p/dyclean_dexback，不动 r-xp，避开代码缺页抖动）；
     * - >= 1,250 MiB：升级 mode=4（追加收紧非热零脏页 r-xp 与 WCDB2/HarfBuzz 缓存，仍避让播放/解码/网络/音频热库及双第三方插件）；
     * - 严格在拿到 purgeInFlight 后才消耗冷却时间戳，并分列记录 PSS / PrivateDirty / SwapPss 前后对比。
     */
    fun triggerForegroundColdPageTrimAsync(reason: String, pssKb: Long): Boolean {
        if (!slimEnabled || !nativeLoaded.get()) return false
        if (isAppInBackground.get()) return false
        val now = System.currentTimeMillis()
        val isSevere = pssKb >= 1_250L * 1024L
        val cooldownMs = when {
            isSevere -> 18_000L
            pssKb > 1_150L * 1024L -> 25_000L
            else -> 40_000L
        }
        if (now - lastFgColdPageTrimAtMs.get() < cooldownMs) return true

        workerExecutor.execute {
            if (!slimEnabled || isAppInBackground.get()) return@execute
            val execNow = System.currentTimeMillis()
            val prev = lastFgColdPageTrimAtMs.get()
            if (execNow - prev < cooldownMs) return@execute
            if (!purgeInFlight.compareAndSet(false, true)) return@execute
            lastFgColdPageTrimAtMs.set(execNow)
            try {
                val cl = hostClassLoader
                if (cl != null) ensureHandlesCached(cl)

                val before = readSmapsRollupTripleKb()
                val mode = if (isSevere) 4 else 3
                val packed = runCatching { nativeTrimCleanPagesEx(mode) }.getOrDefault(-1L)
                val dnMb = if (packed >= 0L) (packed and MASK_U24) / 1024L else 0L
                val skippedDirty = if (packed >= 0L) (packed ushr 24) and MASK_U24 else 0L

                var extraActions = ""
                if (pssKb > 1_150L * 1024L) {
                    val rt = vmRuntimeObj
                    val trimM = vmTrimHeapMethod
                    if (rt != null && trimM != null) {
                        runCatching { trimM.invoke(rt) }
                        extraActions = if (mode == 4) "+WCDB2/HarfBuzz+ArtTrim" else "+ArtTrim"
                    }
                }
                val after = readSmapsRollupTripleKb()
                val metrics = if (before != null && after != null) {
                    val bPss = before.first / 1024L
                    val aPss = after.first / 1024L
                    val bDirty = before.second / 1024L
                    val aDirty = after.second / 1024L
                    val bSwap = before.third / 1024L
                    val aSwap = after.third / 1024L
                    "PSS=${bPss}->${aPss}MB(净降${bPss - aPss}MB) | PrivateDirty=${bDirty}->${aDirty}MB | SwapPss=${bSwap}->${aSwap}MB"
                } else {
                    "smaps不可读"
                }
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "前台冷文件页回收 ($reason)",
                    "mode=$mode$extraActions | 冷页=${dnMb}MB | 避让脏页=${skippedDirty}页 | $metrics"
                )
            } finally {
                purgeInFlight.set(false)
            }
        }
        return true
    }

    /**
     * 供 MemoryGuardEngine 及内部统一复用的零反射分配器空页回收入口（v7.0.2）：
     * 1. 带 purgeInFlight 并发去重 + smaps_rollup 真实收益校验；
     * 2. 前台预算与返回主页入口已自带严格冷却，直接执行 WCDB2/HarfBuzz 原生缓存释放 + M_PURGE_ALL；
     * 3. 其余前台频繁调用若连续无效归还（净降 < 16MB）自动指数退避（60s -> 120s -> 240s -> 300s）。
     */
    fun triggerPurgeAllocatorOnly(reason: String): Boolean {
        if (!slimEnabled) return false
        val now = System.currentTimeMillis()
        val isForceOrBg = isAppInBackground.get() ||
            reason.contains("手动") ||
            reason.contains("退后台") ||
            reason.contains("冷启") ||
            reason.contains("前台预算") ||
            reason.contains("前台超线") ||
            reason.contains("高压") ||
            reason.contains("兜底") ||
            reason.contains("返回主页")
        if (!isForceOrBg && now < nextAllowedPurgeAtMs.get()) {
            return false
        }
        val isHardManualOrBg = isAppInBackground.get() || reason.contains("手动") || reason.contains("退后台")
        val minDebounceMs = if (isForceOrBg) 15_000L else 5_000L
        if (!isHardManualOrBg && now - lastAllocatorPurgeAtMs.get() < minDebounceMs) {
            return false
        }
        if (!purgeInFlight.compareAndSet(false, true)) return false
        return try {
            val cl = hostClassLoader
            if (cl != null) ensureHandlesCached(cl)

            val beforeTriple = readSmapsRollupTripleKb()
            val beforeKb = beforeTriple?.let { it.second + it.third } ?: -1L
            val actions = ArrayList<String>(5)
            var purged = false

            if (nativeLoaded.get()) {
                val packed = runCatching { nativePurgeNativeCachesAndAllocator() }.getOrDefault(0L)
                val mode = packed and 0xFFL
                val cacheMask = (packed ushr 8) and 0xFFL
                if ((cacheMask and 1L) != 0L) actions.add("WCDB2Purge")
                if ((cacheMask and 2L) != 0L) actions.add("HarfBuzzPurge")
                if (mode > 0L) {
                    purged = true
                    actions.add(
                        when (mode) {
                            1L -> "NativePurgeAll"
                            2L -> "NativePurge"
                            3L -> "MallocTrim"
                            else -> "NativePurge"
                        }
                    )
                }
            }
            if (!purged) {
                val app = hostApp
                val setOpt = scudoSetOptionMethod
                if (app != null && setOpt != null) {
                    val okAll = runCatching {
                        (setOpt.invoke(null, app, SCUDO_M_PURGE_ALL, 0) as? Boolean) == true
                    }.getOrDefault(false)
                    if (!okAll) {
                        runCatching { setOpt.invoke(null, app, SCUDO_M_PURGE, 0) }
                    }
                    purged = true
                    actions.add("ScudoPurge")
                }
            }

            // Jato ShrinkerNative 补充归还 + 缓存的 ART trimHeap
            val ensureM = shrinkerEnsureInitedMethod
            val mallocM = shrinkerMallocMethod
            if (ensureM != null && mallocM != null) {
                val ready = runCatching { (ensureM.invoke(null) as? Boolean) == true }.getOrDefault(false)
                if (ready) {
                    runCatching { mallocM.invoke(null, 16, 16) }
                    actions.add("MallocShrink")
                }
            }

            val rt = vmRuntimeObj
            val trimM = vmTrimHeapMethod
            if (rt != null && trimM != null) {
                runCatching { trimM.invoke(rt) }
                actions.add("ArtTrim")
            }

            val afterTriple = readSmapsRollupTripleKb()
            val afterKb = afterTriple?.let { it.second + it.third } ?: -1L
            val deltaKb = if (beforeKb > 0L && afterKb > 0L) (beforeKb - afterKb) else 0L
            lastAllocatorPurgeAtMs.set(now)

            if (!isForceOrBg) {
                if (deltaKb >= MIN_EFFECTIVE_RECLAIM_KB) {
                    currentBackoffMs.set(PURGE_BACKOFF_MIN_MS)
                    nextAllowedPurgeAtMs.set(now + PURGE_BACKOFF_MIN_MS)
                } else {
                    val cur = currentBackoffMs.get()
                    val next = (cur * 2L).coerceAtMost(PURGE_BACKOFF_MAX_MS)
                    currentBackoffMs.set(next)
                    nextAllowedPurgeAtMs.set(now + cur)
                }
            }

            if (actions.isNotEmpty() && reason != "周期轻度Native碎片归还") {
                val deltaStr = if (beforeTriple != null && afterTriple != null) {
                    val bPss = beforeTriple.first / 1024L
                    val aPss = afterTriple.first / 1024L
                    val bDirty = beforeTriple.second / 1024L
                    val aDirty = afterTriple.second / 1024L
                    val bSwap = beforeTriple.third / 1024L
                    val aSwap = afterTriple.third / 1024L
                    " | 真实净降=${deltaKb / 1024L}MB | PSS=${bPss}->${aPss}MB | PrivateDirty=${bDirty}->${aDirty}MB | SwapPss=${bSwap}->${aSwap}MB"
                } else ""
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "轻量内核碎片归还 ($reason)",
                    "执行通道: ${actions.joinToString("+")}$deltaStr"
                )
            }
            actions.isNotEmpty()
        } finally {
            purgeInFlight.set(false)
        }
    }

    /**
     * 兼容旧签名调用，内部转发至统一去重的 triggerPurgeAllocatorOnly。
     */
    fun triggerLightNativePurgeOnly(reason: String) {
        triggerPurgeAllocatorOnly(reason)
    }

    private fun hookMemoryQuotaCap(): Boolean {
        return runCatching {
            val amCls = ActivityManager::class.java
            var hooked = 0
            listOf("getMemoryClass", "getLargeMemoryClass").forEach { name ->
                val hooks = XposedBridge.hookAllMethods(amCls, name, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!slimEnabled) return
                        val orig = param.result as? Int ?: return
                        if (orig > QUOTA_CAP_MB) {
                            param.result = QUOTA_CAP_MB
                        }
                    }
                })
                hooked += hooks.size
            }
            runCatching {
                val hooks = XposedBridge.hookAllMethods(amCls, "isLowRamDevice", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!slimEnabled) return
                        param.result = true
                    }
                })
                hooked += hooks.size
            }
            runCatching {
                val hooks = XposedBridge.hookAllMethods(amCls, "getMemoryInfo", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!slimEnabled) return
                        val info = param.args.firstOrNull() as? ActivityManager.MemoryInfo ?: return
                        if (info.totalMem > FAKE_TOTAL_MEM_BYTES) {
                            info.totalMem = FAKE_TOTAL_MEM_BYTES
                        }
                        if (info.availMem > FAKE_AVAIL_MEM_BYTES) {
                            info.availMem = FAKE_AVAIL_MEM_BYTES
                        }
                    }
                })
                hooked += hooks.size
            }
            hooked > 0
        }.getOrDefault(false)
    }

    private fun enableJatoMadviseFree(cl: ClassLoader) {
        if (!slimEnabled) return
        runCatching {
            val cls = XposedHelpers.findClassIfExists(JATO_MADVISE_FREE, cl) ?: return
            XposedHelpers.callStaticMethod(cls, "enable")
        }
        runCatching {
            val cls = XposedHelpers.findClassIfExists(JATO_MALLOPT, cl) ?: return
            XposedHelpers.callStaticMethod(cls, "optimize", 1)
        }
    }

    /**
     * 独立后台音频播放态检测（DBgPlayService / AudioManager）：
     * 退后台听声音期间严禁 mode=2 裁剪热库或执行大页标冷。
     */
    private fun isBgAudioActive(): Boolean {
        val app = hostApp ?: (HostRuntime.appContext as? Application)
        if (app != null && runCatching { MemoryGuardEngine.isBackgroundAudioActive(app) }.getOrDefault(false)) {
            return true
        }
        val am = runCatching { app?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        return am != null && runCatching { am.isMusicActive }.getOrDefault(false)
    }

    /**
     * 退后台内存收缩：
     * - deep = false（前台）：跳过文件 madvise，仅做分配器回收
     * - deep = true（退后台）：Pagemap 引导纯净文件页 MADV_DONTNEED（避让脏页/RELRO COW 页）+ 分配器回收 + WebView 收缩 + 顺带 flush 桥接批处理
     * - 检测到退后台音频播放活跃时：强制降级 mode=1 保护播放器热库，禁止 mode=2。
     */
    fun triggerExtremeShrink(reason: String, deep: Boolean, includeHotRxp: Boolean = false) {
        if (!slimEnabled || !isAppInBackground.get()) return
        val cl = hostClassLoader ?: return
        val now = System.currentTimeMillis()
        val cooldown = if (deep) 8_000L else 25_000L
        val prev = lastReclaimAt.get()
        if (now - prev < cooldown) return
        if (!purgeInFlight.compareAndSet(false, true)) return
        if (!lastReclaimAt.compareAndSet(prev, now)) {
            purgeInFlight.set(false)
            return
        }

        try {
            ensureHandlesCached(cl)
            val actions = ArrayList<String>(6)
            val bgAudioActive = isBgAudioActive()

            // 1. 先解除字节 mlock 锁页
            runCatching { munlockCodeItemMethod?.invoke(null) }
            runCatching { munlockInBgMethod?.invoke(null) }

            // 2. 深度收缩时先执行匿名 DEX 磁盘替身转换（对已转换段零开销），再执行原生三档冷页回收
            if (nativeLoaded.get()) {
                if (!isAppInBackground.get()) return
                val protectAudio = bgAudioActive || isBgAudioActive()
                if (deep && !protectAudio) {
                    runCatching { triggerDexBackRemap(reason) }
                }
                if (!isAppInBackground.get()) return
                runCatching {
                    val effectiveHotRxp = includeHotRxp && !protectAudio
                    val mode = if (!deep) 0 else if (effectiveHotRxp) 2 else 1
                    val packed = nativeTrimCleanPagesEx(mode)
                    if (packed >= 0L) {
                        val dnKb = packed and MASK_U24
                        val skippedDirty = (packed ushr 24) and MASK_U24
                        if (dnKb > 0L || skippedDirty > 0L) {
                            val audioNote = if (protectAudio) ",音频保护mode=1" else ""
                            actions.add(
                                "纯净文件页回收${dnKb / 1024L}MB(mode=$mode$audioNote,避让脏页${skippedDirty}页)+Purge"
                            )
                        }
                    }
                }
            } else {
                // native 未加载时的 Scudo 兜底回收
                val app = hostApp
                val setOpt = scudoSetOptionMethod
                if (app != null && setOpt != null) {
                    val okAll = runCatching {
                        (setOpt.invoke(null, app, SCUDO_M_PURGE_ALL, 0) as? Boolean) == true
                    }.getOrDefault(false)
                    if (!okAll) {
                        runCatching { setOpt.invoke(null, app, SCUDO_M_PURGE, 0) }
                    }
                    actions.add("ScudoPurge")
                }
            }

            // 3. 安全收缩 Native Malloc；仅在退后台且 TTWebView 已加载时才调 shrinkWebviewNative
            val ensureM = shrinkerEnsureInitedMethod
            val mallocM = shrinkerMallocMethod
            if (ensureM != null && mallocM != null) {
                val ready = runCatching { (ensureM.invoke(null) as? Boolean) == true }.getOrDefault(false)
                if (ready) {
                    runCatching { mallocM.invoke(null, 16, 16) }
                    if (deep && isTtWebLoaded()) {
                        runCatching { shrinkerWebviewMethod?.invoke(null) }
                    }
                    actions.add("MallocShrink")
                }
            }

            // 4. 缓存的 ART trimHeap 归还空闲堆页
            val rt = vmRuntimeObj
            val trimM = vmTrimHeapMethod
            if (rt != null && trimM != null) {
                runCatching { trimM.invoke(rt) }
                actions.add("ArtTrim")
            }

            // 退后台顺带刷出一次批量桥接同步（AVAILABLE 态才执行，零 IPC 风暴）
            if (deep) {
                HostRuntime.flushBridgeNow()
            }

            // 5. 深度收缩后预约 +1.8s 延迟尾波归还：回收 NativeAllocationRegistry 延迟析构出的 Native Heap Free
            if (deep && nativeLoaded.get() && tailPurgeScheduled.compareAndSet(false, true)) {
                mainHandler.postDelayed({
                    tailPurgeScheduled.set(false)
                    if (!slimEnabled || !isAppInBackground.get()) return@postDelayed
                    workerExecutor.execute {
                        if (!slimEnabled || !isAppInBackground.get()) return@execute
                        runCatching {
                            nativePurgeAllocator()
                            val vmRt = vmRuntimeObj
                            if (vmRt != null) {
                                runCatching { vmSetTargetHeapUtilizationMethod?.invoke(vmRt, 0.72f) }
                                runCatching { vmTrimHeapMethod?.invoke(vmRt) }
                            }
                        }
                    }
                }, 1_800L)
            }

            if (actions.isNotEmpty()) {
                val dlopenBlocked = getDlopenBlockedCount()
                val extra = if (dlopenBlocked > 0L) " | C层Dlopen拦截=${dlopenBlocked}次" else ""
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "原生内存回收完成 ($reason)",
                    "执行通道: ${actions.joinToString("+")}$extra"
                )
            }
        } finally {
            purgeInFlight.set(false)
        }
    }

    private fun retryByteHookGuardsIfNeeded() {
        if (!nativeLoaded.get()) return
        if (malloptGuardOk && dlopenGuardOk) return
        val mBefore = malloptGuardOk
        val dBefore = dlopenGuardOk
        if (!malloptGuardOk) {
            malloptGuardOk = runCatching { nativeInstallMalloptGuard() == 1 }.getOrDefault(false)
        }
        if (!dlopenGuardOk) {
            dlopenGuardOk = runCatching { nativeInstallDlopenGuard() == 1 }.getOrDefault(false)
        }
        if (malloptGuardOk != mBefore || dlopenGuardOk != dBefore) {
            HostRuntime.log(
                LogLevel.INFO,
                "LEAK",
                "ByteHook守卫补挂完成",
                "MalloptGuard=${if (malloptGuardOk) "ON" else "OFF"} | DlopenGuard=${if (dlopenGuardOk) "ON" else "OFF"}"
            )
        }
    }

    private fun pruneStaleDexBackFiles(app: Application) {
        runCatching {
            val dir = File(app.codeCacheDir, "dyclean_dexback")
            if (!dir.isDirectory) return
            val cutoff = System.currentTimeMillis() - 3L * 24L * 3600L * 1000L
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val isTmp = f.name.startsWith(".tmp_")
                if (isTmp || f.lastModified() < cutoff) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun triggerDexBackRemap(reason: String): Boolean {
        if (!slimEnabled || !nativeLoaded.get()) return false
        if (!dexRemapInFlight.compareAndSet(false, true)) return false
        return try {
            val packed = runCatching { nativeRemapAnonDexToFile() }.getOrDefault(0L)
            if (packed > 0L) {
                val kb = packed and MASK_U24
                val cnt = (packed ushr 24) and MASK_U24
                if (cnt > 0L) {
                    HostRuntime.log(
                        LogLevel.HIT,
                        "LEAK",
                        "匿名DEX磁盘替身完成 ($reason)",
                        "转换=${kb / 1024L}MB (${cnt}段)+自动去重+MADV_DONTNEED"
                    )
                    return true
                }
            }
            false
        } finally {
            dexRemapInFlight.set(false)
        }
    }

    /**
     * 只读读取 /proc/self/smaps 四项快速统计（MB）：
     * [0]=libc_malloc, [1]=dalvik_main, [2]=vdex, [3]=quickjs；未加载原生库时返回 null。
     */
    fun getDlopenBlockedCount(): Long {
        if (!nativeLoaded.get()) return 0L
        return runCatching { nativeGetDlopenBlockedCount() }.getOrDefault(0L)
    }

    fun readQuickSmapsStats(): LongArray? {
        if (!nativeLoaded.get()) return null
        return runCatching {
            val packed = nativeReadSmapsQuickStats()
            if (packed < 0L) return null
            longArrayOf(
                packed and 0xFFFFL,
                (packed ushr 16) and 0xFFFFL,
                (packed ushr 32) and 0xFFFFL,
                (packed ushr 48) and 0xFFFFL
            )
        }.getOrNull()
    }

    private fun isTtWebLoaded(): Boolean {
        val m = ttWebIsLoadedMethod ?: return false
        return runCatching { (m.invoke(null) as? Boolean) == true }.getOrDefault(false)
    }

    private fun hookBlockMethods(
        cl: ClassLoader,
        clsName: String,
        methods: List<String>,
        label: String
    ): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return false
            val simple = cls.simpleName
            var count = 0
            methods.forEach { methodName ->
                val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!slimEnabled) return
                        applySafeDefaultReturn(param)
                        if (methodName == "pagePreFault" || methodName == "prePageFault" ||
                            methodName == "mlockCodeItem" || methodName == "nativeOptimizeStartupMethods"
                        ) {
                            HostRuntime.recordPerfTaskBlocked("[$label] $simple.$methodName")
                        }
                    }
                })
                count += hooks.size
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun applySafeDefaultReturn(param: XC_MethodHook.MethodHookParam) {
        val m = param.method as? Method
        param.result = when (m?.returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }
    }
}
