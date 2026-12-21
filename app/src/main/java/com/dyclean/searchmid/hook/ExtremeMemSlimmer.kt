package com.dyclean.searchmid.hook

import android.app.ActivityManager
import android.app.Application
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
 * 抖音极限内存腰斩引擎（ExtremeMemSlimmer v3.4.0 — 三级纯净文件页快速精确回收版）：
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
    private const val PERIODIC_LIGHT_PURGE_MS = 10_000L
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
    private external fun nativeRemapAnonDexToFile(): Long

    @JvmStatic
    private external fun nativeReadSmapsQuickStats(): Long

    @JvmStatic
    private external fun nativeTrimCleanPages(deep: Boolean): Long

    @JvmStatic
    private external fun nativeTrimCleanPagesEx(mode: Int): Long

    @JvmStatic
    private external fun nativePurgeAllocator(): Long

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

        val quotaHooked = hookMemoryQuotaCap()

        // 冷启 1.5s：抢先尝试挂载 ByteHook 守卫（拦截早期 libbytebench / libbytennllm / libbmf_hydra_lite）
        mainHandler.postDelayed({
            workerExecutor.execute {
                runCatching { retryByteHookGuardsIfNeeded() }
            }
        }, 1_500L)
        // 冷启 12s：应用 Scudo 原生缓存封顶 + ByteHook 守卫 + ART 紧凑堆利用率 + 分配器空页归还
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
            "极限内存腰斩引擎（ExtremeMemSlimmer v6.2.0）已挂载",
            "ARM64原生C库=${if (soReady) "OK(v6.2)" else "FALLBACK"} · Jato拦截 $blockedCount 项 · OPPO A5(PBAM00)3GB档=${if (quotaHooked) "${QUOTA_CAP_MB}MB" else "OFF"} · 10s零IO冷页微收割+SyscallGuard=ON"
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
                utilM.invoke(rt, 0.85f)
                true
            }.getOrDefault(false)
            HostRuntime.log(
                LogLevel.INFO,
                "LEAK",
                "ART 紧凑堆利用率调优",
                "targetHeapUtilization=0.85f | ok=$ok"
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
            val outFile = File(app.codeCacheDir, "dyclean_libdymemtrim_v620.so")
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

    private fun schedulePeriodicSlim() {
        mainHandler.postDelayed({
            if (slimEnabled) {
                workerExecutor.execute {
                    runCatching { triggerFastCodeMicroTrim() }
                }
            }
            schedulePeriodicSlim()
        }, PERIODIC_LIGHT_PURGE_MS)
    }

    /**
     * v6.0.0：前台 10s 极速零 IO 纯净冷页微收割（mode=3 + M_PURGE_ALL + VMRuntime.trimHeap）：
     * 仅回收 Private_Dirty==0 的 vdex/odex/非热so/跨包APK/字体，不走 mincore/pread、不触发 GC、不碰 UI，耗时 < 2ms。
     */
    fun triggerFastCodeMicroTrim(): Boolean {
        if (!slimEnabled) return false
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
     * 供 MemoryGuardEngine 及内部统一复用的零反射分配器空页回收入口：
     * 带 purgeInFlight 并发去重，消除重复 mallopt(-104) 全堆锁扫描。
     */
    fun triggerPurgeAllocatorOnly(reason: String): Boolean {
        if (!slimEnabled) return false
        if (!purgeInFlight.compareAndSet(false, true)) return false
        return try {
            val cl = hostClassLoader
            if (cl != null) ensureHandlesCached(cl)

            val actions = ArrayList<String>(4)
            var purged = false

            if (nativeLoaded.get()) {
                val mode = runCatching { nativePurgeAllocator() }.getOrDefault(0L)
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

            if (actions.isNotEmpty() && reason != "周期轻度Native碎片归还") {
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "轻量内核碎片归还 ($reason)",
                    "执行通道: ${actions.joinToString("+")}"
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
     * 核心内核瘦身：
     * - deep = false（前台）：跳过文件 madvise，仅做分配器回收
     * - deep = true（退后台）：Pagemap 引导纯净文件页 MADV_DONTNEED（避让脏页/RELRO COW 页）+ 分配器回收 + WebView 收缩 + 顺带 flush 桥接批处理
     */
    fun triggerExtremeShrink(reason: String, deep: Boolean, includeHotRxp: Boolean = false) {
        if (!slimEnabled) return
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

            // 1. 先解除字节 mlock 锁页
            runCatching { munlockCodeItemMethod?.invoke(null) }
            runCatching { munlockInBgMethod?.invoke(null) }

            // 2. 深度收缩时先执行匿名 DEX 磁盘替身转换（对已转换段零开销），再执行原生三档冷页回收
            if (nativeLoaded.get()) {
                if (deep) {
                    runCatching { triggerDexBackRemap(reason) }
                }
                runCatching {
                    val mode = if (!deep) 0 else if (includeHotRxp) 2 else 1
                    val packed = nativeTrimCleanPagesEx(mode)
                    if (packed >= 0L) {
                        val dnKb = packed and MASK_U24
                        val skippedDirty = (packed ushr 24) and MASK_U24
                        if (dnKb > 0L || skippedDirty > 0L) {
                            actions.add(
                                "纯净文件页回收${dnKb / 1024L}MB(mode=$mode,避让脏页${skippedDirty}页)+Purge"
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

            // 5. 深度收缩后预约 +1.8s 延迟尾波归还：收割 NativeAllocationRegistry 延迟析构出的 Native Heap Free
            if (deep && nativeLoaded.get() && tailPurgeScheduled.compareAndSet(false, true)) {
                mainHandler.postDelayed({
                    tailPurgeScheduled.set(false)
                    if (!slimEnabled) return@postDelayed
                    workerExecutor.execute {
                        runCatching {
                            nativePurgeAllocator()
                            val vmRt = vmRuntimeObj
                            if (vmRt != null) {
                                runCatching { vmSetTargetHeapUtilizationMethod?.invoke(vmRt, 0.85f) }
                                runCatching { vmTrimHeapMethod?.invoke(vmRt) }
                            }
                        }
                    }
                }, 1_800L)
            }

            if (actions.isNotEmpty()) {
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "内核级瘦身完成 ($reason)",
                    "执行通道: ${actions.joinToString("+")}"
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
