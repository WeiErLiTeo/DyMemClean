package com.dyclean.searchmid.hook

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.model.ModuleConfig
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 抖音极致性能优化与底层库治理引擎（PerfTurbo v3.5.1）：
 * 所有目标类与方法均基于已核实 DEX 签名，
 * 严守安全红线：放行 InitApplog / ApplogUserTask / RouteMonitor / LaunchAB 及用户主动拍摄/支付/客服。
 */
object PerfTurboEngine {
    private const val DOUYIN_41_5_0_VER_CODE = 410501L
    private const val KEVA_PATCH_PREFS = "dyclean_keva_patch_state"
    private const val KEY_KEVA_PATCHED = "telemetry_keva_patched"

    // 严禁开启的 4 个排雷黑名单键（无效或反向增内存）：
    // render_node_memory_opt / class_dexcache_preload_opt / dex_startup_mem_opt / media_codec_buffer_queue_opt

    private val installed = AtomicBoolean(false)
    private val kevaPatched = AtomicBoolean(false)
    private val alogSilentLoggedOnce = AtomicBoolean(false)
    private val lifecycleRegistered = AtomicBoolean(false)
    private val lastPhotoRedirectLogAt = AtomicLong(0L)
    @Volatile private var startElapsedMs: Long = 0L
    private val cjProbeCount = AtomicInteger(0)
    private val cjHiveProbeCount = AtomicInteger(0)
    private val veProbeCount = AtomicInteger(0)

    // 热路径派生开关：配置更新时同步刷新，避免高频 Hook 反复解引用配置对象
    @Volatile private var telemetryMuted: Boolean = true
    @Volatile private var pitayaDisabled: Boolean = true
    @Volatile private var adLuckyDisabled: Boolean = true
    @Volatile private var photoFullscreenEnabled: Boolean = true
    @Volatile private var ttWebDowngradeEnabled: Boolean = true

    // 搜索页面活跃栈深度快路（<=0 时彻底跳过 Throwable().stackTrace）
    private val activeSearchPageDepth = AtomicInteger(0)
    private val startedSearchIds = ConcurrentHashMap.newKeySet<Int>()

    // keva_thread_count_ab 精确读取与 SP 指针快路
    @Volatile private var kevaAbSpRef: WeakReference<Any>? = null
    private val kevaSpGetIntHooked = AtomicBoolean(false)

    // AVExternalServiceImpl 回调字段缓存（零重复反射）
    private val fieldCache = ConcurrentHashMap<String, Any>()
    private val MISSING_FIELD = Any()

    // 组 1：纯遥测 / APM / 卡顿采样 / Native 内存 Hook / 位置与崩溃上传
    private val TELEMETRY_MONITOR_TASKS = listOf(
        "com.ss.android.ugc.aweme.legoImp.task.memory.HyperAndRaphaelTask",
        "com.ss.android.ugc.aweme.legoImp.task.scalpel.ScalpelTask",
        "com.ss.android.ugc.aweme.legoImp.task.scalpel.ScalpelBFFTask",
        "com.ss.android.ugc.aweme.legoImp.task.ScalpelConfigInitTask",
        "com.ss.android.ugc.aweme.legoImp.task.RunnableMonitorTask",
        "com.ss.android.ugc.aweme.legoImp.task.EventBusMonitorTask",
        "com.ss.android.ugc.aweme.legoImp.task.memory.lightleak.ViewInfoMonitorTask",
        "com.ss.android.ugc.aweme.legoImp.task.memory.gc.GCCallbackReporterTask",
        "com.ss.android.legoimpl.BackgroundCpuMonitorTask",
        "com.ss.android.legoimpl.ProcessMonitorTask",
        "com.ss.android.legoimpl.LaunchSoLoadMonitorUploadTask",
        "com.ss.android.ugc.aweme.legoImp.task.InitNativeInvokeMonitorTask",
        "com.ss.android.ugc.aweme.legoImp.task.RegisterASMMonitorTask",
        "com.ss.android.ugc.aweme.legoImp.task.RheaTraceUploadTask",
        "com.ss.android.ugc.aweme.legoImp.task.allProcessTask.SniperReportTask",
        "com.ss.android.ugc.aweme.legoImp.task.ReportXTask",
        "com.ss.android.ugc.aweme.legoImp.task.LocationStatusReportTask",
        "com.ss.android.ugc.aweme.legoImp.task.ChannelUploadTask",
        "com.ss.android.ugc.aweme.legoImp.task.HprofCatcherForCrashTask",
        "com.ss.android.ugc.aweme.legoImp.task.oom.CrashReportTask",
        "com.ss.android.ugc.aweme.legoImp.task.crashInfoCopied.CrashInfoCopiedUploadTask",
        "com.ss.android.legoimpl.InitDownloadMonitorTask",
        "com.ss.android.legoimpl.FrescoMonitorLazyInitTask",
        "com.ss.android.ugc.aweme.legoImp.task.mainProcessTask.InitTascoMonitor",
        "com.ss.android.ugc.aweme.legoImp.task.UGUserPopupMonitorTask",
        "com.ss.android.ugc.aweme.legoImp.task.AlogNativeCacheTask",
        "com.ss.android.ugc.aweme.legoImp.task.ecg.EcgInitTask",
        "com.ss.android.ugc.aweme.device.DeviceInfoReportTask"
    )

    // 组 2：端智能 AI 推理引擎 Pitaya + 冷启重预载 + 后台视频/SO 预载 + 跨端多闪冗余预载
    private val PITAYA_AND_HEAVY_PRELOAD_TASKS = listOf(
        "com.ss.android.ugc.aweme.legoImp.task.PitayaProxyInitTask",
        "com.ss.android.ugc.aweme.legoimpl.task.DCPreloadEffectTask",
        "com.ss.android.ugc.aweme.legoImp.task.DuoshanDiscoveryPreloadTask",
        "com.ss.android.ugc.aweme.legoImp.task.im.DuoShanPreloadAfterCreateTask",
        "com.ss.android.ugc.aweme.legoImp.task.im.DuoShanPreloadOutPushTask",
        "com.ss.android.ugc.aweme.legoImp.task.FetchBeautyMeAccountStatusTask",
        "com.ss.android.ugc.aweme.basic.legotask.NearbyVideoPreloadTask",
        "com.ss.android.ugc.aweme.ml.video.channel.repository.preload.MediumVideoPreloadTask",
        "com.ss.android.ugc.aweme.ml.video.channel.repository.preload.MediumVideoPreloadTaskV2",
        "com.ss.android.ugc.aweme.net.preload.TTnetSoPreloadTask"
    )

    // 组 3：开屏广告 / 信息流广告预加载 + LuckyDog 金币拉新促活全家桶
    private val AD_AND_LUCKY_PRELOAD_TASKS = listOf(
        "com.ss.android.ugc.aweme.legoImp.task.InitSplashAdTask",
        "com.ss.android.ugc.aweme.legoImp.task.SplashAdManagerPreloadTask",
        "com.ss.android.ugc.aweme.legoImp.task.SplashAdManagerDependPreloadTask",
        "com.ss.android.ugc.aweme.legoImp.task.PreLoadSplashAwemeTask",
        "com.ss.android.ugc.aweme.legoImp.task.SplashDownloadOrRequestNonUITask",
        "com.ss.android.ugc.aweme.legoImp.task.LiveAwesomeSplashPreloadJsonTask",
        "com.ss.android.ugc.aweme.legoImp.task.splash.SendUdpAddressRequestTask",
        "com.ss.android.ugc.aweme.legoImp.task.allProcessTask.InitAdInfoVisualService",
        "com.ss.android.legoimpl.LuckyDogRegisterTask",
        "com.ss.android.legoimpl.LuckySdkBootFinishTask",
        "com.ss.android.legoimpl.LuckyDogMainTask"
    )

    private const val ALOG_CLASS = "com.ss.android.agilelogger.ALog"
    private const val NATIVE_ALOG_CLASS = "com.bytedance.android.alog.Alog"
    private const val KEVA_CLASS = "com.bytedance.keva.Keva"
    private const val PITAYA_DELEGATE_CORE = "com.bytedance.pitaya.api.mutilinstance.DelegateCore"
    private const val AVMDL_LOADER = "com.ss.mediakit.medialoader.AVMDLDataLoader"
    private const val TTWEB_SDK = "com.bytedance.lynx.webview.TTWebSdk"
    private const val PHOTOS_DETAIL_SERVICE_IMPL =
        "com.bytedance.ies.ugc.aweme.photos.service.PhotosDetailServiceImpl"
    private const val FEED_AD_HYBRID_PRELOAD =
        "com.ss.android.ugc.aweme.commercialize.feed.lynxcard.FeedAdHybridDataPreloadServiceImpl"
    private const val SEARCH_AD_PRELOAD =
        "com.ss.android.ugc.aweme.commercialize.search.preload.SearchAdPreloadService"
    private const val SMART_SR_SERVICE =
        "com.ss.android.ugc.aweme.ml.impl.super_resolution.SmartSuperResolutionServiceImpl"
    private const val SMART_BYTEBENCH_SERVICE =
        "com.ss.android.ugc.aweme.ml.bytebench.SmartByteBenchServiceImpl"
    private const val BMF_INIT_TASK = "com.bytedance.android.livesdk.init.BMFInitTask"
    private const val SIM_PLAYER_SHARPEN_CONFIG =
        "com.ss.android.ugc.playerkit.exp.model.SimPlayerSharpenConfig"
    private const val TT_VIDEO_ENGINE = "com.ss.ttvideoengine.TTVideoEngine"
    private const val ECG_SERVICE_IMPL = "com.ss.android.ugc.aweme.ecg.ecg.EcgServiceImpl"

    // 精确静默预载阻断目标（v3.1.0 新增，保留用户主动点击拍摄/支付/客服可用）
    private const val AV_EXTERNAL_SERVICE_IMPL = "com.ss.android.ugc.aweme.out.AVExternalServiceImpl"
    private const val AV_SILENT_CALLBACK_CLS = "com.ss.android.ugc.aweme.services.ALCallbackS181S0200000_34"
    private const val INIT_LOW_MEM_OPT_TASK = "com.ss.android.ugc.aweme.legoImp.task.InitLowMemOptTask"
    private const val PIGEON_INFO_MANAGER = "com.ss.android.ugc.aweme.life_service.im.pigeon_info.PigeonInfoManager"
    private const val OBF_415_KEVA_THREAD_AB_SYNC_1 = "X.094W"
    private const val OBF_415_KEVA_THREAD_AB_SYNC_2 = "X.1J7x"
    private const val OBF_415_CJ_HOST_ENV = "X.1F3f"
    private const val OBF_415_CJ_BYTE_SYNC = "X.0Q7C"
    private const val OBF_415_CJ_BYTE_SYNC_ARG = "X.0Q7D"
    private const val OBF_415_CJ_FKM_SYNC = "X.1F3d"
    private const val SYNC_CLIENT_DATA_CLS = "com.bytedance.sync.interfaze.ISyncClient\$Data"
    private const val TE_NATIVE_LIBS_LOADER = "com.ss.android.ttve.nativePort.TENativeLibsLoader"
    private const val HIVE_EXT_CLASS = "com.bytedance.ies.ugc.aweme.plugin.v2.ext.Hive"
    private const val OBF_415_NLE_FEATURE_BITS = "X.05cP"
    private const val KEY_NLE_CACHED_BITS = "cached_bits"
    private const val EXTRA_NLE_PASSTHROUGH = "dyclean_nle_passthrough"
    private const val CAIJING_PITAYA_SERVICE = "com.bytedance.caijing.sdk.infra.base.impl.pitaya.PitayaServiceImpl"
    private const val FRESCO_BMF_JNI_SR = "com.bytedance.fresco.sr.BmfJniSr"
    private const val GLOBAL_PROXY_LANCET = "com.GlobalProxyLancet"
    private const val LIFE_SERVICE_IM_PROXY = "com.ss.android.ugc.aweme.life_service.im.LifeServiceImProxy"
    private const val COLD_PROBE_WINDOW_MS = 25_000L
    private const val COLD_PROBE_MAX_HITS = 3
    private val NLE_CREATION_KEYWORDS = listOf(
        "shortvideo", "VideoRecord", "PublishEdit", "Camera",
        "Creation", "Composer", "Studio"
    )
    private val CJ_BG_TRIGGER_KEYWORDS = listOf(
        "sync", "push", "preload", "boot", "init", "poll",
        "cold", "background", "auto", "idle", "launch",
        "fkm", "silent", "splash", "feed", "home", "pitaya"
    )
    private val CJ_PAY_WHITELIST_KEYWORDS = listOf(
        "pay", "cashier", "wallet", "withdraw", "order", "scan",
        "bind", "card", "bank", "transfer", "redpacket", "recharge"
    )

    private fun isDouyin41501(): Boolean = HostRuntime.getHostVersionCode() == DOUYIN_41_5_0_VER_CODE

    private fun syncFlags(cfg: ModuleConfig) {
        val guard = cfg.leakGuardEnabled
        telemetryMuted = guard && cfg.disableTelemetryMonitors
        pitayaDisabled = guard && cfg.disablePitayaAndHeavyPreload
        adLuckyDisabled = guard && cfg.disableAdAndLuckyPreload
        ttWebDowngradeEnabled = guard && cfg.blockMiniAppPreload
        photoFullscreenEnabled = cfg.masterEnabled
    }

    fun install(cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        startElapsedMs = SystemClock.elapsedRealtime()

        HostRuntime.addConfigListener { syncFlags(it) }
        registerSearchLifecycleTracker()

        var hookedTelemetry = 0
        var hookedPitaya = 0
        var hookedAdLucky = 0
        var hookedSilentPlugins = 0

        TELEMETRY_MONITOR_TASKS.forEach { clsName ->
            if (hookTaskRun(cl, clsName, "遥测/监控") { telemetryMuted }) {
                hookedTelemetry++
            }
        }
        if (hookAlogQuiet(cl)) hookedTelemetry++
        if (hookNativeAlogDisable(cl)) hookedTelemetry++
        if (hookEcgAndKevaThreadCap(cl)) hookedTelemetry++

        PITAYA_AND_HEAVY_PRELOAD_TASKS.forEach { clsName ->
            if (hookTaskRun(cl, clsName, "端智能/重预载") { pitayaDisabled }) {
                hookedPitaya++
            }
        }
        if (hookPitayaDelegateCore(cl)) hookedPitaya++
        if (hookMdlP2pDisable(cl)) hookedPitaya++
        if (hookGpuSuperResAndBenchDisable(cl)) hookedPitaya++

        val ttWebHooked = hookTTWebSdkDowngrade(cl)

        AD_AND_LUCKY_PRELOAD_TASKS.forEach { clsName ->
            if (hookTaskRun(cl, clsName, "广告/金币促活") { adLuckyDisabled }) {
                hookedAdLucky++
            }
        }
        hookedAdLucky += hookAdPreloadServices(cl)

        // v3.5.0：静默插件精确阻断 + 财经端智能/生活服务IM拦截 + NLE 按需防预载 + 冷启 25s 只读溯源探针
        if (hookAvSilentFontPreload(cl)) hookedSilentPlugins++
        if (hookPigeonAdPreload(cl)) hookedSilentPlugins++
        if (hookLifeServiceImColdPreload(cl)) hookedSilentPlugins++
        if (hookCaijingPitayaDisable(cl)) hookedSilentPlugins++
        if (hookCjSilentPreload(cl)) hookedSilentPlugins++
        if (hookNleFeatureBitsLazyGuard(cl)) hookedSilentPlugins++
        if (hookEcommerceAndMallDisable(cl)) hookedSilentPlugins++
        if (hookAmapBackgroundLocationDisable(cl)) hookedSilentPlugins++
        hookVeNativeLoadProbe(cl)
        hookHiveCjProbe(cl)

        val photoFullscreenHooked = hookSearchPhotoFullscreen(cl)
        // Keva 写盘/还原迁至后台单次线程，避免阻塞 Application.attach 主线程
        scheduleKevaConfigSyncAsync(cl)

        HostRuntime.log(
            LogLevel.INFO,
            "PERF",
            "极致性能瘦身引擎（PerfTurbo v5.2.0）已挂载",
            "遥测/ALog $hookedTelemetry · 端智能/P2P $hookedPitaya · 广告/金币 $hookedAdLucky · " +
                "静默插件/电商/定位 $hookedSilentPlugins · TTWeb降级=${if (ttWebHooked) "ON" else "OFF"} · " +
                "搜索图文全屏=${if (photoFullscreenHooked) "ON" else "OFF"}"
        )
    }

    private fun registerSearchLifecycleTracker() {
        val app = HostRuntime.appContext as? Application ?: return
        if (!lifecycleRegistered.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) {
                if (isSearchActivityClassName(activity.javaClass.name)) {
                    if (startedSearchIds.add(System.identityHashCode(activity))) {
                        activeSearchPageDepth.incrementAndGet()
                    }
                }
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                if (startedSearchIds.remove(System.identityHashCode(activity))) {
                    val left = activeSearchPageDepth.decrementAndGet()
                    if (left < 0) activeSearchPageDepth.set(0)
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                if (startedSearchIds.remove(System.identityHashCode(activity))) {
                    val left = activeSearchPageDepth.decrementAndGet()
                    if (left < 0) activeSearchPageDepth.set(0)
                }
            }
        })
    }

    /** 仅用于生命周期 Activity 计数（宽松兼容各类 Search Activity，排除自身模块包名） */
    private fun isSearchActivityClassName(cn: String): Boolean {
        if (cn.startsWith("com.dyclean.")) return false
        return isSearchContextClassName(cn) || cn.contains("Search", ignoreCase = true)
    }

    /** 严格用于调用栈判断，避免误命中 com.dyclean.searchmid 自身栈帧 */
    private fun isSearchContextClassName(cn: String): Boolean {
        return cn.contains(".search.", ignoreCase = true) ||
            cn.contains(".hubble.", ignoreCase = true) ||
            cn.contains(".discover.", ignoreCase = true) ||
            cn.contains("cachalot", ignoreCase = true)
    }

    private fun scheduleKevaConfigSyncAsync(cl: ClassLoader) {
        if (!kevaPatched.compareAndSet(false, true)) return
        Thread({
            runCatching { patchOrRestoreDataKevaConfigsSafely(cl) }
        }, "DyClean-KevaSync").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 后台线程通过原生 Keva.getRepo(name, 1) 同步或关闭还原底层配置：
     * - 开启时：压缩 alog_instance_settings、停采 monitor_downgrade、关 atrace、开 mem_ttweview_opt 与 signal_stack_madvise_opt=1；
     * - 关闭时（仅在本模块曾写入过的前提下）：安全 erase 恢复宿主默认，绝不触碰排雷黑名单 4 键。
     */
    private fun patchOrRestoreDataKevaConfigsSafely(cl: ClassLoader): Int {
        val ctx = HostRuntime.appContext
        val statePrefs = runCatching {
            ctx?.getSharedPreferences(KEVA_PATCH_PREFS, android.content.Context.MODE_PRIVATE)
        }.getOrNull()
        val previouslyPatched = statePrefs?.getBoolean(KEY_KEVA_PATCHED, false) == true
        val shouldPatch = telemetryMuted

        if (!shouldPatch && !previouslyPatched) return 0

        var count = 0
        runCatching {
            val kevaCls = XposedHelpers.findClassIfExists(KEVA_CLASS, cl) ?: return 0

            fun getRepo(name: String): Any? = runCatching {
                XposedHelpers.callStaticMethod(kevaCls, "getRepo", name, 1)
            }.recoverCatching {
                XposedHelpers.callStaticMethod(kevaCls, "getRepo", name)
            }.getOrNull()

            if (shouldPatch) {
                getRepo("alog_instance_settings")?.let { repo ->
                    val minimalAlog =
                        """{"instances":[{"name":"default","size_weight":1}],"total_size":1048576}"""
                    XposedHelpers.callMethod(repo, "storeString", "instances_config", minimalAlog)
                    count++
                }
                getRepo("monitor_downgrade")?.let { repo ->
                    val muteRule =
                        """{"expire_time":4102444800000,"service_monitor":{"default":0},"other":{"default":0}}"""
                    XposedHelpers.callMethod(repo, "storeString", "rule", muteRule)
                    count++
                }
                getRepo("monitor_switch_config")?.let { repo ->
                    XposedHelpers.callMethod(repo, "storeBoolean", "monitor_switch_config_atrace_flag", false)
                    count++
                }
                getRepo("mem_low_opt")?.let { repo ->
                    XposedHelpers.callMethod(repo, "storeBoolean", "mem_ttweview_opt", true)
                    count++
                }
                // 安全白名单键：SignalStackOpt（严禁触碰 render_node_memory_opt 等 4 个黑名单键）
                getRepo("ab_repo_cold_boot")?.let { repo ->
                    XposedHelpers.callMethod(repo, "storeInt", "signal_stack_madvise_opt", 1)
                    count++
                }
                if (count > 0) {
                    statePrefs?.edit()?.putBoolean(KEY_KEVA_PATCHED, true)?.apply()
                }
            } else {
                // 开关由开→关并重启后还原已写入键
                getRepo("alog_instance_settings")?.let { repo ->
                    runCatching { XposedHelpers.callMethod(repo, "erase", "instances_config") }
                    count++
                }
                getRepo("monitor_downgrade")?.let { repo ->
                    runCatching { XposedHelpers.callMethod(repo, "erase", "rule") }
                    count++
                }
                getRepo("monitor_switch_config")?.let { repo ->
                    runCatching { XposedHelpers.callMethod(repo, "erase", "monitor_switch_config_atrace_flag") }
                    count++
                }
                getRepo("mem_low_opt")?.let { repo ->
                    runCatching { XposedHelpers.callMethod(repo, "erase", "mem_ttweview_opt") }
                    count++
                }
                getRepo("ab_repo_cold_boot")?.let { repo ->
                    runCatching { XposedHelpers.callMethod(repo, "erase", "signal_stack_madvise_opt") }
                    count++
                }
                statePrefs?.edit()?.putBoolean(KEY_KEVA_PATCHED, false)?.apply()
            }
        }
        if (count > 0) {
            HostRuntime.log(
                LogLevel.INFO,
                "PERF",
                if (shouldPatch) "Keva 底层参数后台同步完成 ($count 项)" else "Keva 底层参数已按开关关闭还原 ($count 项)"
            )
        }
        return count
    }

    /**
     * 精确阻断 1：InitLowMemOptTask 借 AVExternalServiceImpl.asyncService 仅查字体却拖起 20+ MB 特效/VE 库。
     * 用户主动点进拍摄/编辑页面时 100% 放行。
     */
    private fun hookAvSilentFontPreload(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(AV_EXTERNAL_SERVICE_IMPL, cl) ?: return false
            val hooks = XposedBridge.hookAllMethods(cls, "asyncService", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    val args = param.args ?: return
                    if (args.size < 3) return
                    val callback = args[2] ?: return
                    if (callback.javaClass.name != AV_SILENT_CALLBACK_CLS) return

                    val l0 = readCachedField(callback, "l0")
                    val isLowMemTask = l0?.javaClass?.name == INIT_LOW_MEM_OPT_TASK
                    val tField = readCachedField(callback, "\$t")
                    val scene = args[1] as? String
                    val isEmptySceneInit = (tField as? Int) == 0 && scene.isNullOrEmpty()

                    if (isLowMemTask || isEmptySceneInit) {
                        param.result = null
                        HostRuntime.recordPerfTaskBlocked("[静默特效库预载] AVExternalServiceImpl.asyncService")
                    }
                }
            })
            hooks.isNotEmpty()
        }.getOrDefault(false)
    }

    private fun readCachedField(target: Any, fieldName: String): Any? {
        val key = "${target.javaClass.name}#$fieldName"
        val cached = fieldCache[key]
        val field: Field? = when {
            cached === MISSING_FIELD -> null
            cached is Field -> cached
            else -> {
                val f = XposedHelpers.findFieldIfExists(target.javaClass, fieldName)?.apply {
                    isAccessible = true
                }
                fieldCache[key] = f ?: MISSING_FIELD
                f
            }
        }
        return field?.let { runCatching { it.get(target) }.getOrNull() }
    }

    /**
     * 精确阻断 2：广告展示预热 PigeonInfoManager.LIZLLL(String)，阻止拉起 life_service.im (2.35MB Dirty DEX)。
     */
    private fun hookPigeonAdPreload(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(PIGEON_INFO_MANAGER, cl) ?: return false
            val method = XposedHelpers.findMethodExactIfExists(cls, "LIZLLL", String::class.java) ?: return false
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!adLuckyDisabled && !pitayaDisabled) return
                    applySafeDefaultReturn(param)
                    HostRuntime.recordPerfTaskBlocked("[广告预热IM插件] PigeonInfoManager.LIZLLL")
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * 阻断生活服务 IM 冷启静默预载入口 LifeServiceImProxy.LJII()（Kotlin object 实例方法，41.5.0 版本锁），
     * 不影响用户主动打开客服（LJ(boolean) / getRealService()）。
     */
    private fun hookLifeServiceImColdPreload(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(LIFE_SERVICE_IM_PROXY, cl) ?: return false
            val method = XposedHelpers.findMethodExactIfExists(cls, "LJII") ?: return false
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    param.result = null
                    HostRuntime.recordPerfTaskBlocked("[生活服务IM静默预载] LifeServiceImProxy.LJII")
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * 斩断财经私藏端智能 JS 引擎 caijing_pay_intelligence（释放 QuickJS/PrimJS Heap），
     * 绝不触碰支付主链路。
     */
    private fun hookCaijingPitayaDisable(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(CAIJING_PITAYA_SERVICE, cl) ?: return false
            var count = 0
            listOf(
                "starRunVmJSWorker",
                "init",
                "LIZ",
                "runTask",
                "registerApplogRunEventCallback",
                "registerHostSetupListener",
                "onSubmitEvent"
            ).forEach { methodName ->
                val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordPerfTaskBlocked("[财经端智能JS] PitayaServiceImpl.$methodName")
                    }
                })
                count += hooks.size
            }
            val readyHooks = XposedBridge.hookAllMethods(cls, "isReady", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    param.result = false
                    HostRuntime.recordPerfTaskBlocked("[财经端智能JS] PitayaServiceImpl.isReady")
                }
            })
            count += readyHooks.size
            count > 0
        }.getOrDefault(false)
    }

    /**
     * 精确阻断 3：财经钱包后台静默预载、推送预唤醒与延迟 APK MD5 扫描（41.5.0 版本锁）；
     * - 阻断 X.1F3f.LIZJ(String, ...)、X.1F3f.LIZLLL(String)、X.1F3d.onDataUpdate(ISyncClient$Data)、X.0Q7C.LIZ(X.0Q7D)；
     * - 加强 X.1F3f.ensureCJPluginEnvReady(String, ...)：仅当 triggerFrom 含后台静默关键词时阻断；
     * - 100% 放行 X.1F3f.LIZIZ 及用户主动支付/钱包/卡包场景，并对冷启 25s 内放行调用记录前 3 次溯源栈。
     */
    private fun hookCjSilentPreload(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        var hooked = false
        runCatching {
            val envCls = XposedHelpers.findClassIfExists(OBF_415_CJ_HOST_ENV, cl) ?: return@runCatching
            envCls.declaredMethods.forEach { m ->
                val p = m.parameterTypes
                when {
                    m.name == "LIZIZ" && p.size == 2 && p[0] == String::class.java -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val triggerFrom = param.args?.firstOrNull() as? String ?: ""
                                if (pitayaDisabled && isCjBackgroundTrigger(triggerFrom)) {
                                    param.result = null
                                    HostRuntime.recordPerfTaskBlocked("[财经静默通道] X.1F3f.LIZIZ($triggerFrom)")
                                    return
                                }
                                recordColdProbeIfEligible(cjProbeCount, "CJ-LIZIZ", "X.1F3f.LIZIZ($triggerFrom)")
                            }
                        })
                        hooked = true
                    }
                    m.name == "LIZJ" && p.size == 2 && p[0] == String::class.java -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!pitayaDisabled) return
                                applySafeDefaultReturn(param)
                                HostRuntime.recordPerfTaskBlocked("[后台财经预载] CJHostEnvController.LIZJ")
                            }
                        })
                        hooked = true
                    }
                    m.name == "LIZLLL" && p.size == 1 && p[0] == String::class.java -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!pitayaDisabled) return
                                applySafeDefaultReturn(param)
                                HostRuntime.recordPerfTaskBlocked("[财经MD5后台扫描] CJHostEnvController.LIZLLL")
                            }
                        })
                        hooked = true
                    }
                    m.name == "ensureCJPluginEnvReady" && p.size >= 1 && p[0] == String::class.java -> {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val triggerFrom = param.args?.firstOrNull() as? String ?: ""
                                if (pitayaDisabled && isCjBackgroundTrigger(triggerFrom)) {
                                    applySafeDefaultReturn(param)
                                    HostRuntime.recordPerfTaskBlocked("[财经静默触发] ensureCJPluginEnvReady($triggerFrom)")
                                    return
                                }
                                // 只读溯源探针（不拦截，仅冷启 25s 内前 3 次）
                                recordColdProbeIfEligible(cjProbeCount, "CJ-PASS", "ensureCJPluginEnvReady($triggerFrom)")
                            }
                        })
                        hooked = true
                    }
                }
            }
        }
        runCatching {
            val fkmCls = XposedHelpers.findClassIfExists(OBF_415_CJ_FKM_SYNC, cl) ?: return@runCatching
            fkmCls.declaredMethods.forEach { m ->
                val p = m.parameterTypes
                if (m.name == "onDataUpdate" && p.size == 1 && p[0].name == SYNC_CLIENT_DATA_CLS) {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!pitayaDisabled) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[财经FKM同步预载] CJFkm.onDataUpdate")
                        }
                    })
                    hooked = true
                }
            }
        }
        runCatching {
            val syncCls = XposedHelpers.findClassIfExists(OBF_415_CJ_BYTE_SYNC, cl) ?: return@runCatching
            syncCls.declaredMethods.forEach { m ->
                val p = m.parameterTypes
                if (m.name == "LIZ" && p.size == 1 && p[0].name == OBF_415_CJ_BYTE_SYNC_ARG) {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!pitayaDisabled) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[财经推送预唤醒] CJByteSync.LIZ")
                        }
                    })
                    hooked = true
                }
            }
        }
        return hooked
    }

    private fun isCjBackgroundTrigger(triggerFrom: String): Boolean {
        if (triggerFrom.isBlank()) return false
        val lower = triggerFrom.lowercase()
        // 主动支付白名单优先放行，绝不误伤用户付款/钱包/卡包场景
        if (CJ_PAY_WHITELIST_KEYWORDS.any { lower.contains(it) }) return false
        return CJ_BG_TRIGGER_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * 冷启 25s 内 TENativeLibsLoader 只读溯源探针（绝不拦截，仅记录前 3 次调用栈前 5 帧）。
     */
    private fun hookVeNativeLoadProbe(cl: ClassLoader) {
        runCatching {
            val veCls = XposedHelpers.findClassIfExists(TE_NATIVE_LIBS_LOADER, cl) ?: return
            listOf("LIZJ", "LJI", "LJII", "LJIIIZ").forEach { methodName ->
                XposedBridge.hookAllMethods(veCls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        recordColdProbeIfEligible(veProbeCount, "VE-LOAD", "TENativeLibsLoader.$methodName")
                    }
                })
            }
        }
    }

    /**
     * 精确阻断 4：搜索与 UGC 场景调用 X.05cP.LIZIZ() 无缓存时提前拉起 ~15.8 MB NLE/VE/Effect 动态库；
     * - Keva 有 cached_bits 则直接复用返回；
     * - 无缓存时仅在调用栈前 18 帧命中真实拍摄/创作/剪辑入口才放行，并回写 cached_bits；
     * - 非拍摄场景直接返回 ""（与原生异常兜底一致）。
     */
    private fun hookNleFeatureBitsLazyGuard(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(OBF_415_NLE_FEATURE_BITS, cl) ?: return false
            val targetMethod = XposedHelpers.findMethodExactIfExists(cls, "LIZIZ") ?: return false
            if (targetMethod.returnType != String::class.java || !Modifier.isStatic(targetMethod.modifiers)) {
                return false
            }

            val kevaGetterMethod: Method? = XposedHelpers.findMethodExactIfExists(cls, "LIZJ")
                ?.takeIf { Modifier.isStatic(it.modifiers) }
            val kevaGetStringRef = java.util.concurrent.atomic.AtomicReference<Method?>(null)
            val kevaStoreStringRef = java.util.concurrent.atomic.AtomicReference<Method?>(null)

            fun resolveKevaObj(): Any? {
                val getter = kevaGetterMethod ?: return null
                val kevaObj = runCatching { getter.invoke(null) }.getOrNull() ?: return null
                if (kevaGetStringRef.get() == null) {
                    val found = XposedHelpers.findMethodExactIfExists(
                        kevaObj.javaClass, "getString", String::class.java, String::class.java
                    )
                    if (found != null) kevaGetStringRef.compareAndSet(null, found)
                }
                if (kevaStoreStringRef.get() == null) {
                    val found = XposedHelpers.findMethodExactIfExists(
                        kevaObj.javaClass, "storeString", String::class.java, String::class.java
                    )
                    if (found != null) kevaStoreStringRef.compareAndSet(null, found)
                }
                return kevaObj
            }

            XposedBridge.hookMethod(targetMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    val cachedBits = runCatching {
                        val kevaObj = resolveKevaObj() ?: return@runCatching null
                        val getM = kevaGetStringRef.get() ?: return@runCatching null
                        getM.invoke(kevaObj, KEY_NLE_CACHED_BITS, "") as? String
                    }.getOrNull()

                    if (!cachedBits.isNullOrBlank()) {
                        param.result = cachedBits
                        return
                    }

                    if (isInvokedFromCreationContext()) {
                        param.setObjectExtra(EXTRA_NLE_PASSTHROUGH, true)
                        return
                    }

                    param.result = ""
                    HostRuntime.recordPerfTaskBlocked("[NLE按需防预载] X.05cP.LIZIZ")
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.getObjectExtra(EXTRA_NLE_PASSTHROUGH) != true) return
                    val res = param.result as? String ?: return
                    if (res.isBlank()) return
                    runCatching {
                        val kevaObj = resolveKevaObj() ?: return@runCatching
                        val storeM = kevaStoreStringRef.get() ?: return@runCatching
                        storeM.invoke(kevaObj, KEY_NLE_CACHED_BITS, res)
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    private fun isInvokedFromCreationContext(): Boolean {
        val stack = Throwable().stackTrace
        var scanned = 0
        for (i in 2 until stack.size) {
            if (scanned >= 18) break
            scanned++
            val cn = stack[i].className
            if (cn.startsWith("com.dyclean.")) continue
            if (NLE_CREATION_KEYWORDS.any { cn.contains(it, ignoreCase = true) }) {
                return true
            }
        }
        return false
    }

    /**
     * 冷启 25s 内 Hive.getPlugin / loadService 触及 cjplugin / ICJPluginService 的只读溯源探针（绝不拦截，仅前 3 次）。
     */
    private fun hookHiveCjProbe(cl: ClassLoader) {
        if (!isDouyin41501()) return
        runCatching {
            val hiveCls = XposedHelpers.findClassIfExists(HIVE_EXT_CLASS, cl) ?: return
            listOf("getPlugin", "loadService").forEach { methodName ->
                XposedBridge.hookAllMethods(hiveCls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (cjHiveProbeCount.get() >= COLD_PROBE_MAX_HITS) return
                        if (SystemClock.elapsedRealtime() - startElapsedMs > COLD_PROBE_WINDOW_MS) return
                        val arg0 = param.args?.firstOrNull() ?: return
                        val matchTag = when (arg0) {
                            is String -> if (arg0.contains("cjplugin")) arg0 else null
                            is Class<*> -> if (arg0.name.contains("ICJPluginService")) arg0.simpleName else null
                            else -> null
                        } ?: return
                        recordColdProbeIfEligible(cjHiveProbeCount, "CJ-HIVE", "Hive.$methodName($matchTag)")
                    }
                })
            }
        }
    }

    private fun recordColdProbeIfEligible(counter: AtomicInteger, label: String, event: String) {
        if (counter.get() >= COLD_PROBE_MAX_HITS) return
        if (SystemClock.elapsedRealtime() - startElapsedMs > COLD_PROBE_WINDOW_MS) return
        val hit = counter.incrementAndGet()
        if (hit > COLD_PROBE_MAX_HITS) return
        val frames = formatCompactStack(skipFrames = 3, maxFrames = 5)
        HostRuntime.log(
            LogLevel.HIT,
            "PERF",
            "[探针:$label #$hit] $event",
            frames
        )
    }

    private fun formatCompactStack(skipFrames: Int, maxFrames: Int): String {
        val stack = Throwable().stackTrace
        val out = StringBuilder(160)
        var picked = 0
        val limit = minOf(stack.size, skipFrames + 32)
        for (i in skipFrames until limit) {
            if (picked >= maxFrames) break
            val el = stack[i]
            val cn = el.className
            val dot = cn.indexOf('.')
            if (dot <= 0) continue // 跳过不含 '.' 的无包名框架代理帧（如 c4 / w2 / d4）
            val topPkg = cn.substring(0, dot)
            if (topPkg != "X" && topPkg.length <= 3) continue // 跳过顶级包段 <=3 且非 X. 的混淆桥接帧
            if (cn.startsWith("de.robv.android.xposed.") ||
                cn.startsWith("org.lsposed.") ||
                cn.startsWith("LSPHooker_") ||
                cn.startsWith("java.lang.reflect.") ||
                cn.startsWith("com.dyclean.searchmid.hook.PerfTurboEngine")
            ) {
                continue
            }
            val simple = cn.substringAfterLast('.')
            if (out.isNotEmpty()) out.append(" <- ")
            out.append(simple).append('.').append(el.methodName)
            picked++
        }
        return out.toString()
    }

    private fun hookPitayaDelegateCore(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(PITAYA_DELEGATE_CORE, cl) ?: return false
            var count = 0
            listOf("setup", "runTask").forEach { methodName ->
                val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        param.result = null
                        if (methodName == "setup") {
                            HostRuntime.recordPerfTaskBlocked("[端智能总闸] DelegateCore.setup")
                        }
                    }
                })
                count += hooks.size
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun hookGpuSuperResAndBenchDisable(cl: ClassLoader): Boolean {
        var count = 0
        runCatching {
            val sr = XposedHelpers.findClassIfExists(SMART_SR_SERVICE, cl) ?: return@runCatching
            listOf("enable", "LJIIIIZZ", "LJIIIZ", "LJIIJJI", "LJIILJJIL").forEach { m ->
                XposedBridge.hookAllMethods(sr, m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        if (m == "LJIIIZ") HostRuntime.recordPerfTaskBlocked("[省电/禁GPU超分] SmartSuperResolution.$m")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        runCatching {
            val bmf = XposedHelpers.findClassIfExists(BMF_INIT_TASK, cl) ?: return@runCatching
            listOf("LJIIIIZZ", "run").forEach { m ->
                XposedBridge.hookAllMethods(bmf, m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordPerfTaskBlocked("[省电/禁BMF超分] BMFInitTask.$m")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        runCatching {
            val bench = XposedHelpers.findClassIfExists(SMART_BYTEBENCH_SERVICE, cl) ?: return@runCatching
            listOf("LIZIZ", "LIZJ", "LJIIIIZZ").forEach { m ->
                XposedBridge.hookAllMethods(bench, m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        if (m == "LIZIZ") HostRuntime.recordPerfTaskBlocked("[省电/禁跑分] SmartByteBench.$m")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        runCatching {
            val sharpenCls = XposedHelpers.findClassIfExists(SIM_PLAYER_SHARPEN_CONFIG, cl) ?: return@runCatching
            XposedBridge.hookAllConstructors(sharpenCls, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    val obj = param.thisObject ?: return
                    runCatching { XposedHelpers.setBooleanField(obj, "enable", false) }
                    runCatching { XposedHelpers.setBooleanField(obj, "enableDash", false) }
                    runCatching { XposedHelpers.setBooleanField(obj, "enableHorizontalVideo", false) }
                    runCatching { XposedHelpers.setIntField(obj, "poolSize", 0) }
                    runCatching { XposedHelpers.setIntField(obj, "enableAdaptive", 0) }
                }
            }).also { if (it.isNotEmpty()) count++ }
        }
        runCatching {
            val engineCls = XposedHelpers.findClassIfExists(TT_VIDEO_ENGINE, cl) ?: return@runCatching
            listOf("setSrMaxTextureSize", "setSrMaxTexureSize").forEach { m ->
                XposedBridge.hookAllMethods(engineCls, m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        param.result = null
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        // v3.5.0：斩断 Fresco 图片超分 libbmf_hydra_lite.so 加载（返回 false 安全回退普通图片显示）
        runCatching {
            val bmfSrCls = XposedHelpers.findClassIfExists(FRESCO_BMF_JNI_SR, cl) ?: return@runCatching
            val loadM = XposedHelpers.findMethodExactIfExists(bmfSrCls, "loadBmfHydraLiteSo") ?: return@runCatching
            if (Modifier.isStatic(loadM.modifiers) && loadM.returnType == java.lang.Boolean.TYPE) {
                XposedBridge.hookMethod(loadM, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        param.result = false
                        HostRuntime.recordPerfTaskBlocked("[省电/禁图片BMF超分] BmfJniSr.loadBmfHydraLiteSo")
                    }
                })
                count++
            }
        }
        runCatching {
            val benchPort = XposedHelpers.findClassIfExists(
                "com.benchmark.runtime.nativePort.ByteBenchContextPort",
                cl
            ) ?: return@runCatching
            listOf("nativeInit", "nativeInitAsync", "native_init", "native_initAsync").forEach { m ->
                XposedBridge.hookAllMethods(benchPort, m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordPerfTaskBlocked("[省电/禁跑分Native] ByteBenchContextPort.$m")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        // v4.1.0：扩展 GlobalProxyLancet.LLLIIII 拦截集合（保留 bmf_hydra_lite 并新增端侧大模型/跑分库，绝不碰风控库）
        if (isDouyin41501()) {
            val blockedSoLibs = setOf("bmf_hydra_lite", "bytennllm", "bytennllm-jni", "bytebench")
            runCatching {
                val lancetCls = XposedHelpers.findClassIfExists(GLOBAL_PROXY_LANCET, cl) ?: return@runCatching
                val lllM = XposedHelpers.findMethodExactIfExists(lancetCls, "LLLIIII", String::class.java)
                    ?: return@runCatching
                if (Modifier.isStatic(lllM.modifiers)) {
                    XposedBridge.hookMethod(lllM, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!pitayaDisabled) return
                            val libName = param.args?.firstOrNull() as? String ?: return
                            if (libName !in blockedSoLibs) return
                            // 必须通过 param.throwable 抛回，避免直接 throw 被 XposedBridge 吞掉放行原方法
                            param.throwable = UnsatisfiedLinkError("$libName disabled by DySearchClean")
                            HostRuntime.recordPerfTaskBlocked("[省电/禁原生库] GlobalProxyLancet.LLLIIII($libName)")
                        }
                    })
                    count++
                }
            }
        }
        return count > 0
    }

    /**
     * v4.1.0：精准阻断电商 SDK、商城红点、电商反馈监控与动态优化初始化入口（绝不触碰 verify.zijieapi.com 与 ECSdk.getService）
     */
    private fun hookEcommerceAndMallDisable(cl: ClassLoader): Boolean {
        val targets = listOf(
            "com.bytedance.android.ec.sdk.initalizer.ECInitializer" to listOf("init"),
            "com.ss.android.ugc.aweme.commerce.sdk.service.XTabMallDotService" to listOf("LIZ"),
            "com.bytedance.android.shopping.events.ECGoodsApiFeedbackMonitor" to listOf("LJIIIIZZ", "LJIIL"),
            "com.ss.android.ugc.aweme.commerce.sdk.service.initializer.ECHostDynamicOptInitializer" to listOf("init")
        )
        var count = 0
        targets.forEach { (clsName, methods) ->
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val simple = cls.simpleName
                methods.forEach { m ->
                    XposedBridge.hookAllMethods(cls, m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!adLuckyDisabled && !pitayaDisabled) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[去电商/商城] $simple.$m")
                        }
                    }).also { if (it.isNotEmpty()) count++ }
                }
            }
        }
        return count > 0
    }

    private fun isExplicitLocationCall(): Boolean {
        val trace = Thread.currentThread().stackTrace
        for (el in trace) {
            val cn = el.className
            if (cn.contains("Publish", ignoreCase = true) ||
                cn.contains("Poi", ignoreCase = true) ||
                cn.contains("LocationActivity", ignoreCase = true) ||
                cn.contains("MapActivity", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    /**
     * v4.1.0：阻断非显式定位场景下的高德后台定位与常驻 APSService。
     */
    private fun hookAmapBackgroundLocationDisable(cl: ClassLoader): Boolean {
        var count = 0
        runCatching {
            val clientCls = XposedHelpers.findClassIfExists("com.amap.api.location.AMapLocationClient", cl)
                ?: return@runCatching
            listOf("startLocation", "enableBackgroundLocation", "startAssistantLocation").forEach { m ->
                XposedBridge.hookAllMethods(clientCls, m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!telemetryMuted) return
                        if (isExplicitLocationCall()) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordPerfTaskBlocked("[禁高德后台定位] AMapLocationClient.$m")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        runCatching {
            val svcCls = XposedHelpers.findClassIfExists("com.amap.api.location.APSService", cl)
                ?: return@runCatching
            XposedBridge.hookAllMethods(svcCls, "onStartCommand", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!telemetryMuted) return
                    if (isExplicitLocationCall()) return
                    (param.thisObject as? android.app.Service)?.let { svc ->
                        runCatching { svc.stopSelf() }
                    }
                    param.result = android.app.Service.START_NOT_STICKY
                    HostRuntime.recordPerfTaskBlocked("[禁高德常驻服务] APSService.onStartCommand")
                }
            }).also { if (it.isNotEmpty()) count++ }
            XposedBridge.hookAllMethods(svcCls, "onBind", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!telemetryMuted) return
                    if (isExplicitLocationCall()) return
                    (param.thisObject as? android.app.Service)?.let { svc ->
                        runCatching { svc.stopSelf() }
                    }
                    param.result = null
                    HostRuntime.recordPerfTaskBlocked("[禁高德常驻服务] APSService.onBind")
                }
            }).also { if (it.isNotEmpty()) count++ }
        }
        runCatching {
            val ctxImplCls = XposedHelpers.findClassIfExists("android.app.ContextImpl", cl)
                ?: return@runCatching
            listOf("bindServiceCommon", "bindService").forEach { mName ->
                XposedBridge.hookAllMethods(ctxImplCls, mName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!telemetryMuted) return
                        val args = param.args ?: return
                        val intent = args.firstOrNull { it is android.content.Intent } as? android.content.Intent
                            ?: return
                        if (intent.component?.className != "com.amap.api.location.APSService") return
                        if (isExplicitLocationCall()) return
                        param.result = false
                        HostRuntime.recordPerfTaskBlocked("[禁高德常驻服务] ContextImpl.bindService(APSService)")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }
        return count > 0
    }

    /**
     * 补封 EcgServiceImpl，并精确锁死 keva_thread_count_ab = 3：
     * 1. 在 41.5.0 下短路云端同步写库方法 X.094W.LIZ()V 与 X.1J7x.LIZ()V（防止覆盖本地 SP）；
     * 2. 保持精确的 SP("keva_thread_count_ab").getInt("count")（含 WeakReference 指针快路）返回 3。
     */
    private fun hookEcgAndKevaThreadCap(cl: ClassLoader): Boolean {
        var count = 0
        runCatching {
            val ecgCls = XposedHelpers.findClassIfExists(ECG_SERVICE_IMPL, cl) ?: return@runCatching
            val blockedEcgMethods = setOf("init", "initEcg", "start", "record", "report", "LIZ", "LIZIZ")
            ecgCls.declaredMethods.forEach { method ->
                if (method.name !in blockedEcgMethods || Modifier.isStatic(method.modifiers)) return@forEach
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!telemetryMuted) return
                        applySafeDefaultReturn(param)
                        if (method.name == "initEcg") {
                            HostRuntime.recordPerfTaskBlocked("[禁ECG追踪库] EcgServiceImpl.initEcg")
                        }
                    }
                })
                count++
            }
        }
        var abSyncHooked = false
        if (isDouyin41501()) {
            listOf(OBF_415_KEVA_THREAD_AB_SYNC_1, OBF_415_KEVA_THREAD_AB_SYNC_2).forEach { syncClsName ->
                runCatching {
                    val syncCls = XposedHelpers.findClassIfExists(syncClsName, cl) ?: return@runCatching
                    val m = XposedHelpers.findMethodExactIfExists(syncCls, "LIZ") ?: return@runCatching
                    if (m.returnType == Void.TYPE) {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!telemetryMuted) return
                                param.result = null
                            }
                        })
                        abSyncHooked = true
                        count++
                    }
                }
            }
        }
        runCatching {
            val ctxImplCls = XposedHelpers.findClassIfExists("android.app.ContextImpl", cl) ?: return@runCatching
            XposedBridge.hookAllMethods(ctxImplCls, "getSharedPreferences", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val name = param.args?.firstOrNull() as? String ?: return
                    if (name != "keva_thread_count_ab") return
                    val sp = param.result ?: return
                    kevaAbSpRef = WeakReference(sp)
                    // 精确拦截 X.1J7w.LIZ(Context) 对 SP("keva_thread_count_ab").getInt("count", 0) 的读取
                    if (kevaSpGetIntHooked.compareAndSet(false, true)) {
                        runCatching {
                            XposedBridge.hookAllMethods(sp.javaClass, "getInt", object : XC_MethodHook() {
                                override fun beforeHookedMethod(p: MethodHookParam) {
                                    if (!telemetryMuted) return
                                    val cached = kevaAbSpRef?.get() ?: return
                                    if (p.thisObject !== cached) return
                                    val key = p.args?.firstOrNull() as? String ?: return
                                    if (key == "count" || key == "keva_thread_count_ab") {
                                        p.result = 3
                                    }
                                }
                            })
                        }
                    }
                }
            }).also { if (it.isNotEmpty() || abSyncHooked) count++ }
        }
        return count > 0
    }

    private fun hookMdlP2pDisable(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(AVMDL_LOADER, cl) ?: return false
            var count = 0
            listOf("tryLoadP2pPluginInternal", "startPcdn", "startPcdnInternal", "_p2pPredown").forEach { name ->
                val hooks = XposedBridge.hookAllMethods(cls, name, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        if (name == "tryLoadP2pPluginInternal" || name == "startPcdn") {
                            HostRuntime.recordPerfTaskBlocked("[P2P/PCDN斩断] AVMDLDataLoader.$name")
                        }
                    }
                })
                count += hooks.size
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun hookTTWebSdkDowngrade(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(TTWEB_SDK, cl) ?: return false
            var count = 0
            listOf("initTTWebView", "downloadIfNeeded", "prerenderUrl", "preloadUrl", "preconnectUrl").forEach { name ->
                val hooks = XposedBridge.hookAllMethods(cls, name, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!ttWebDowngradeEnabled) return
                        applySafeDefaultReturn(param)
                        if (name == "initTTWebView") {
                            HostRuntime.recordMiniAppPreloadBlocked("已将 TTWebView 降级为系统原生 WebView（免加载 110MB 内核）")
                        }
                    }
                })
                count += hooks.size
            }
            runCatching {
                val m = cls.getDeclaredMethod("isTTWebView")
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!ttWebDowngradeEnabled) return
                        param.result = false
                    }
                })
                count++
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun hookSearchPhotoFullscreen(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(PHOTOS_DETAIL_SERVICE_IMPL, cl) ?: return false
            var hooked = 0
            cls.declaredMethods.forEach { method ->
                val ret = method.returnType
                if (ret != java.lang.Boolean.TYPE && ret != java.lang.Boolean::class.java) return@forEach
                val params = method.parameterTypes
                val isAwemeCheck = params.size == 1 && params[0].name == "com.ss.android.ugc.aweme.feed.model.Aweme"
                val isEntryConditionCheck = method.name == "LIZIZ" && params.size == 1
                if (!isAwemeCheck && !isEntryConditionCheck) return@forEach

                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!photoFullscreenEnabled) return
                        // O(1) 零分配快路：非搜索场景彻底跳过 Throwable().stackTrace
                        if (lifecycleRegistered.get() && activeSearchPageDepth.get() <= 0) return
                        if (!isInvokedFromSearchContext()) return
                        param.result = false
                        val now = System.currentTimeMillis()
                        val prev = lastPhotoRedirectLogAt.get()
                        if (now - prev >= 3_000L && lastPhotoRedirectLogAt.compareAndSet(prev, now)) {
                            HostRuntime.log(
                                LogLevel.HIT,
                                "PURIFY",
                                "搜索图文已恢复全屏视频流样式",
                                "已跳过小红书式二级图文详情页（${cls.simpleName}.${method.name}）"
                            )
                        }
                    }
                })
                hooked++
            }
            hooked > 0
        }.getOrDefault(false)
    }

    private fun isInvokedFromSearchContext(): Boolean {
        val stack = Throwable().stackTrace
        val limit = minOf(stack.size, 24)
        for (i in 2 until limit) {
            if (isSearchContextClassName(stack[i].className)) {
                return true
            }
        }
        return false
    }

    private fun hookTaskRun(
        cl: ClassLoader,
        clsName: String,
        category: String,
        enabledCheck: () -> Boolean
    ): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return false
            val simple = cls.simpleName
            val hooks = XposedBridge.hookAllMethods(cls, "run", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!enabledCheck()) return
                    applySafeDefaultReturn(param)
                    HostRuntime.recordPerfTaskBlocked("[$category] $simple.run")
                }
            })
            hooks.isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * 短路 Java 层 ALog.v / d / i / w（保留 e 以便排查崩溃）；
     * 热路径仅读取单个 @Volatile boolean + AtomicBoolean 一次性打点，消除时钟读取开销。
     */
    private fun hookAlogQuiet(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(ALOG_CLASS, cl) ?: return false
            var count = 0
            listOf("v", "d", "i", "w").forEach { methodName ->
                val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!telemetryMuted) return
                        param.result = null
                        if (alogSilentLoggedOnce.compareAndSet(false, true)) {
                            HostRuntime.recordPerfTaskBlocked("[ALog静音] 已短路低级原生日志写盘")
                        }
                    }
                })
                count += hooks.size
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun hookNativeAlogDisable(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(NATIVE_ALOG_CLASS, cl) ?: return false
            var count = 0
            XposedBridge.hookAllMethods(cls, "setEnableWriteLog", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!telemetryMuted) return
                    if (param.args.isNotEmpty() && param.args[0] is Boolean) {
                        param.args[0] = false
                    }
                }
            }).also { count += it.size }
            XposedBridge.hookAllMethods(cls, "nativeSetEnableWrite", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!telemetryMuted) return
                    if (param.args.isNotEmpty() && param.args[0] is Int) {
                        param.args[0] = 0
                    }
                }
            }).also { count += it.size }
            count > 0
        }.getOrDefault(false)
    }

    private fun hookAdPreloadServices(cl: ClassLoader): Int {
        var count = 0
        listOf(FEED_AD_HYBRID_PRELOAD, SEARCH_AD_PRELOAD).forEach { clsName ->
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val simple = cls.simpleName
                val preloadMethods = cls.declaredMethods
                    .map { it.name }
                    .distinct()
                    .filter { name ->
                        val lower = name.lowercase()
                        lower.contains("preload") || lower.contains("prefetch")
                    }
                var hooked = false
                preloadMethods.forEach { methodName ->
                    val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!adLuckyDisabled) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[广告预载] $simple.$methodName")
                        }
                    })
                    if (hooks.isNotEmpty()) hooked = true
                }
                if (hooked) count++
            }
        }
        return count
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
