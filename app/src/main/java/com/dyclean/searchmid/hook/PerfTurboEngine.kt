package com.dyclean.searchmid.hook

import android.app.Activity
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.dyclean.searchmid.model.LogLevel
import com.dyclean.searchmid.model.ModuleConfig
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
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
 * 抖音性能优化与底层治理引擎（PerfTurbo v5.3.0）：
 * 所有目标类与方法均基于已核实 DEX 签名，
 * 严守安全红线：放行 InitApplog / ApplogUserTask / RouteMonitor / LaunchAB、DBgPlayService 及用户主动操作。
 */
object PerfTurboEngine {
    private const val DOUYIN_41_5_0_VER_CODE = 410501L
    private const val KEVA_PATCH_PREFS = "dyclean_keva_patch_state"
    private const val KEY_KEVA_PATCHED = "telemetry_keva_patched"
    private const val KEY_R4_KEVA_PATCHED = "r4_mem_opt_keva_patched"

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
    @Volatile private var memOptEnabled: Boolean = true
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

    // 41.5.0 EnginePreloader 实例弱引用（用于后台温和修剪零淘汰的 LJJIIJ/LJJIIJZLJL Map）
    @Volatile private var enginePreloaderRef: WeakReference<Any>? = null
    private const val ENGINE_PRELOADER_CLS =
        "com.ss.android.ugc.aweme.video.preload.enginepreloader.EnginePreloader"
    private const val LYNX_ENV_CLS = "com.lynx.tasm.LynxEnv"
    private const val MDL_KEY_MAX_CACHE_SIZE = 1
    private const val MDL_KEY_MAX_CACHE_SIZE_ALT = 0x1d19 // 7449 -> ik=57 -> MDLConfigCenter+0x790 (main_cache_max_size)
    private const val MDL_KEY_PRELOAD_PARALLEL_NUM = 0x66 // 102 -> ik=17 -> MDLConfigCenter+0x50 (preload_parallel_num)
    private const val MDL_KEY_RING_BUFFER_SIZE = 0x1ce0   // 7392 -> MDLConfigCenter+0x48
    private const val MDL_KEY_QUEUE_LIMIT = 0x1d0f        // 7439 -> MDLConfigCenter+0x418
    private const val MAX_MDL_PRELOAD_PARALLEL_NUM = 2    // X.0Ebq.LJIJJ 默认 1，仅防 AB 拉爆
    private const val MAX_MDL_RING_BUFFER_SIZE = 8192     // X.0Ebq.LLIILII 默认 0x2000
    private const val MAX_MDL_QUEUE_LIMIT = 20            // X.0Ebq.LLLLL 默认 20
    private const val MAX_PRELOAD_EXEC_COUNT = 2L       // X.0Ebp.LJ.LIZJ 默认 4
    private const val MAX_PRELOAD_ADD_COUNT = 8L        // X.0Ebp.LIZLLL.LIZJ 默认 20
    private const val MAX_PRELOADER_MAP_HIGH = 64
    private const val MAX_PRELOADER_MAP_TARGET = 32
    private const val MAX_LYNX_QUICK_CTX_POOL_SIZE = 2  // 原默认 5

    // Round 4 字节码实证常量（41.5.0）
    private const val THREAD_POOL_HELPER_CLS = "com.ss.android.ugc.aweme.thread.ThreadPoolHelper"
    private const val OBF_415_TP_IO_FACTORY = "X.1jBe"
    private const val OBF_415_KEVA_PRELOAD_SYNC = "X.1JtJ"
    private const val OBF_415_AB_REPO_SYNC = "X.1JEA"
    private const val AB_MANAGER_CLS = "com.bytedance.ies.abmock.ABManager"
    private const val MAX_TP_IO_POOL_SIZE = 24
    private const val MAX_TP_KEEP_ALIVE_SEC = 12
    private const val MAX_TP_SERIAL_FIXED_KEEP_ALIVE_SEC = 15
    private const val MAX_SEARCH_PRE_RENDER_POOL_SIZE = 2
    // Round 6 字节码与 libttmplayer.so 实证常量
    private const val AJ_MEDIA_CODEC_CLS = "com.ss.ttm.player.AJMediaCodec"
    private const val MAX_MEDIA_CODEC_PERSIST_POOL_SIZE = 2 // LX/1f3x 默认 2，AB 可拉高至 5
    private const val OBF_415_KEVA_PRELOAD_DUMP_TASK = "X.1Jji"
    private const val MAX_KEVA_PRELOAD_NAMES_SIZE = 64
    private const val DPLAYER_PRELOAD_HELPER_CLS =
        "com.ss.android.ugc.aweme.o.strategy.preload.DStrategyPreloadVideoHelper"
    private const val OBF_415_PINCH_PRESENTER = "X.10oC"
    private const val OBF_415_PINCH_LEAK_FIX_FLAG = "X.00U6"
    private const val PINCH_VM_CLS = "com.ss.android.ugc.aweme.pinch.vm.PinchViewModel"
    private const val OBF_415_HIGH_THREAD_OPT = "X.1J8U"
    // Round 7 字节码实证常量（41.5.0）
    private const val BDX_WEBVIEW_PRELOAD_TASK_CLS =
        "com.ss.android.ugc.aweme.legoImp.task.BDXWebViewPreloadTask"
    private const val OBF_415_AUDIO_TRACK_POOL_LEGACY = "X.1f4P"
    private const val OBF_415_AUDIO_TRACK_POOL_REFACTOR = "X.1f4Q"
    private const val REVERTED_PRELOAD_MSG_RECYCLE_KEY = "com/bytedance/ies/im/core/exp/PreloadMessageRecycleExp"
    // 41.5.0 字节码实证：
    // - SharePreferencePreloadTask.run (classes35.dex 0099..009b) 仅在 keva_repo_preload_ab == 1 时走精简预加载名单（值 3 跳过）；
    // - LX/0946.LIZ() (classes50.dex 0018..001b) 在 keva_repo_preload_ab == 1 || 3（且 KevaDisablePreloadAB == 1 且 LX/1JtJ.LIZ == false）时返回 true，
    //   跳过旧版全量 SP/Keva 预加载任务。故统一取 1。
    private const val KEVA_REPO_PRELOAD_AB_DISABLE_LEGACY_PRELOAD = 1
    private const val STARTUP_EXTREME_FORCE_DOWNGRADE = 0x8000
    private const val COLD_BOOT_REPO_NAME = "ab_repo_cold_boot"

    // ThreadPoolHelper 原始值快照（仅用于 memOptEnabled 由开切关时安全还原）
    private val tpStateLock = Any()
    @Volatile private var tpHelperClsRef: Class<*>? = null
    private var tpOrigIoPoolSize: Int? = null
    private var tpOrigKeepAliveSec: Int? = null
    private var tpOrigSerialKeepAliveSec: Int? = null
    private var tpOrigExistingIoMaxSize: Int? = null
    private var tpOrigExistingIoKeepAliveMs: Long? = null
    private var tpExistingIoRef: java.lang.ref.WeakReference<java.util.concurrent.ThreadPoolExecutor>? = null
    private val highThreadPoolTimeoutApplied = AtomicBoolean(false)
    @Volatile private var highThreadPoolRef: WeakReference<java.util.concurrent.ThreadPoolExecutor>? = null
    @Volatile private var abRepoNameField: Field? = null
    @Volatile private var abRepoNameFieldResolved: Boolean = false

    private val R4_COLD_BOOT_BOOL_KEYS: Map<String, Boolean> = mapOf(
        "com/ss/android/ugc/aweme/ab/NetworkResponseMemOptExp" to true,
        "com/ss/android/ugc/aweme/experiment/ConnectManagerLeakOptAB" to true,
        "com/ss/android/ugc/aweme/experiment/JatoDisableGCAfterLaunch" to true,
        // 实证：NetXCacheHandler 内 LX/1FiJ.run() 严格持锁仅清理已超过 TTL 过期时间的 SsResponse 内存缓存，
        // 空表自动 shutdownNow()，LX/1FiK 在 NetworkService.LIZJ 中本来就已构造，零弱网副作用
        "com/ss/android/ugc/aweme/experiment/NetXCacheCleanEnableOpt" to true,
        // LX/1JZY.LIZJ(0x8000, ...) 内部强依赖 LX/03Vk.LIZ()，必须同步开启作为 forceDowngrade 总闸门
        "com/ss/android/ugc/aweme/experiment/AnrStartDowngradeOpt" to true
        // 已实证排除 PreloadMessageRecycleExp：classes43.dex :: LX/1ZNI.LIZJ..LJI 全是非线程安全 LinkedHashMap，
        // LIZIZ() 与 LIZLLL() 均在 monitor-exit 后无锁读 LIZLLL/LJ/LJFF，与 LX/1T1y.LJIIJ -> LX/1ZM9.LJIJI 持锁 remove() 存在跨线程 TOCTOU 竞态。
    )

    // 注：未写入 HighThreadSizeExperiment（classes35.dex :: LX/1J8U.LIZIZ 线程池构造确有读取 LX/03he，
    // 默认值为 5；并非死键，保持宿主默认即可）及 io_pool_size_repo=2（LX/1Isx.LIZ 会直接将其 sput 进 ThreadPoolHelper.LIZLLL 饿死全局 tp-io）。
    // Round 5 字节码实证常量（41.5.0）
    private const val OBF_415_COMMENT_HIGH_MEM_REDUCE = "X.00uX"
    private const val OBF_415_CONNECT_MGR_LEAK_OPT = "X.1J6C"
    private const val OBF_415_COLD_BOOT_IO_OVERRIDE = "X.1Isx"
    private const val OBF_415_COLD_LAUNCH_FLAG = "X.1Im1"
    private const val NITA_CONFIG_SERVICE_IMPL_CLS = "com.ss.android.ugc.aweme.services.NitaConfigServiceImpl"

    // X.00uX.LIZ() 原为 Kotlin Lazy 进程内恒定值；首次命中用 AtomicInteger 锁存（-1=未定, 0=false, 1=true），
    // 消除 AtomicReference<Boolean?> 装箱警告并杜绝动态切开关造成 LX/0a33 强/弱引用错位。
    // 初始化顺序保障：HostRuntime.init() 先同步 loadInitialConfig()，install() 注册 listener 时同步回调 syncFlags(config)，故不会早于本地配置初始化。
    private val commentHighMemEffective = AtomicInteger(-1)
    @Volatile private var coldLaunchFlagField: Field? = null
    @Volatile private var coldLaunchFlagFieldResolved: Boolean = false

    private val R4_COLD_BOOT_INT_KEYS: Map<String, Int> = mapOf(
        "com/ss/android/ugc/aweme/experiment/ThinMemoryLeakFix" to 1,
        "com/ss/android/ugc/aweme/experiment/ViewLeakFixV1" to 1,
        // Round 5 实证：LX/1NlX.LJIIIZ 与 LX/1Nlc.LJIIIZ 仅在 == 1 时移除 LinkedHashSet 并清空 View[] 槽位
        "com/ss/android/ugc/aweme/experiment/ViewPagerSyncFrameStateLeakFix" to 1,
        // Round 6 实证：LX/090Q -> HunterCardContainerView.LIZ 绑定 feedItemFragment.lifecycle（为空置 null 防复用残留）
        "com/ss/android/ugc/aweme/experiment/AlienCardHunterLifecycleLeakFix" to 1,
        // Round 6 实证：LX/090N -> LX/10dY.onRecycle 回收时调 HunterContainerView.destroy() 释放离屏容器
        "com/ss/android/ugc/aweme/experiment/AlienCardHunterDestroyOnRecycleExp" to 1,
        // Round 6 实证：仅开启 bit 1 (2) -> LX/1J8U.LJ 收敛 LX/1J8O 每文件裸 TransmitThread 进 5 线程有界池，不动 FeedCacheLoader(bit 0) 和 LX/1It4(bit 2)
        "com/ss/android/ugc/aweme/experiment/HighThreadOptExperiment" to 2,
        // Round 7 实证：InitApplog.LIZIZ 写入 LX/1hT3.LIZJ（默认 200），限制冷启 AppLog 未就绪前 LinkedList 事件队列上限，超限 poll() 丢弃最旧事件
        "com/ss/android/ugc/aweme/experiment/AppLogCacheLimitOpt" to 64,
        // Round 7 实证：MemoryThinTask.run 调 LX/1In3.setSkipCheckWhenDetached(true)，仅在 detached View 非主线程刷新时跳过抓堆栈与上报埋点
        "com/ss/android/ugc/aweme/experiment/ThinMemorySafeViewSkipDetach" to 1,
        // 与 keva_repo_preload_ab=1 配套，防止云端改成 0 使 LX/0946.LIZ() 失效（默认 1）
        "com/ss/android/ugc/aweme/experiment/KevaDisablePreloadAB" to 1,
        "com/ss/android/ugc/aweme/experiment/StartupECViewPreloadDowngradeAB" to STARTUP_EXTREME_FORCE_DOWNGRADE,
        "com/ss/android/ugc/aweme/experiment/StartupIMViewPreloadDowngradeAB" to STARTUP_EXTREME_FORCE_DOWNGRADE,
        "com/ss/android/ugc/aweme/experiment/StartupLiveViewPreloadDowngradeAB" to STARTUP_EXTREME_FORCE_DOWNGRADE,
        "com/ss/android/ugc/aweme/experiment/StartupLynxPreloadDowngradeAB" to STARTUP_EXTREME_FORCE_DOWNGRADE,
        "com/ss/android/ugc/aweme/experiment/CommentNitaOnSelectExtremeDowngradeAB" to STARTUP_EXTREME_FORCE_DOWNGRADE
    )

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
        "com.ss.android.ugc.aweme.legoImp.task.allProcessTask.SniperInitTask",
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
        val prevMemOpt = memOptEnabled
        memOptEnabled = guard
        telemetryMuted = guard && cfg.disableTelemetryMonitors
        pitayaDisabled = guard && cfg.disablePitayaAndHeavyPreload
        adLuckyDisabled = guard && cfg.disableAdAndLuckyPreload
        ttWebDowngradeEnabled = guard && cfg.blockMiniAppPreload
        photoFullscreenEnabled = cfg.masterEnabled
        if (prevMemOpt != guard && tpHelperClsRef != null) {
            applyOrRestoreThreadPoolCaps(guard)
        }
        if (prevMemOpt != guard) {
            applyOrRestoreHighThreadPoolTimeout(guard)
        }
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
        hookedTelemetry += hookExtraTelemetrySdks(cl)

        PITAYA_AND_HEAVY_PRELOAD_TASKS.forEach { clsName ->
            if (hookTaskRun(cl, clsName, "端智能/重预载") { pitayaDisabled }) {
                hookedPitaya++
            }
        }
        if (hookPitayaDelegateCore(cl)) hookedPitaya++
        if (hookMdlP2pDisable(cl)) hookedPitaya++
        if (hookGpuSuperResAndBenchDisable(cl)) hookedPitaya++

        val ttWebHooked = hookTTWebSdkDowngrade(cl)
        val deadProcBlocked = hookDeadProcessLaunchInterceptors(cl)
        val videoWindowTuned = hookVideoCacheAndPreloadWindow(cl)
        val lynxPoolCapped = hookLynxQuickContextPoolCap(cl)
        val tpStormCapped = hookThreadPoolStormCaps(cl)
        val preRenderCapped = hookSearchVideoPreRenderPoolCap(cl)
        val kevaPreloadGuarded = hookKevaPreloadSyncGuard(cl)
        val coldBootAbGuarded = hookColdBootAbWriteGuard(cl)
        val commentHighMemHooked = hookCommentHighMemoryReduce(cl)
        val nitaDisableCacheHooked = hookNitaDisablePreCreateCache(cl)
        val connectLeakGuarded = hookConnectManagerLeakOptGuard(cl)
        val codecPoolCapped = hookMediaCodecPersistPoolCap(cl)
        val kevaDumpBounded = hookKevaPreloadNamesDumpCap(cl)
        val dplayerLeakFixed = hookDPlayerPreloadCacheLeakFix(cl)
        val pinchLeakFixed = hookPinchVMLeakFix(cl)
        val bdxPreloadBlocked = hookBdxWebViewPreloadDisable(cl)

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
            "性能优化与治理引擎（PerfTurbo v5.3.0）已挂载",
            "遥测/ALog $hookedTelemetry · 端智能/P2P $hookedPitaya · 广告/金币 $hookedAdLucky · " +
                "静默插件/电商/定位 $hookedSilentPlugins · 死进程拦截 $deadProcBlocked · " +
                "视频窗口限流=${if (videoWindowTuned) "ON" else "OFF"} · " +
                "Lynx池限幅=${if (lynxPoolCapped) "ON" else "OFF"} · " +
                "线程池收敛=${if (tpStormCapped) "ON" else "OFF"} · " +
                "预渲染池限幅=${if (preRenderCapped) "ON" else "OFF"} · " +
                "Keva预载防护=${if (kevaPreloadGuarded) "ON" else "OFF"} · " +
                "AB写保护=${if (coldBootAbGuarded) "ON" else "OFF"} · " +
                "评论区省内存=${if (commentHighMemHooked) "ON" else "OFF"} · " +
                "Nita禁预建=${if (nitaDisableCacheHooked) "ON" else "OFF"} · " +
                "ConnLeak护栏=${if (connectLeakGuarded) "ON" else "OFF"} · " +
                "解码池限幅=${if (codecPoolCapped) "ON" else "OFF"} · " +
                "Keva预载封顶=${if (kevaDumpBounded) "ON" else "OFF"} · " +
                "DPlayer清缓存=${if (dplayerLeakFixed) "ON" else "OFF"} · " +
                "Pinch解绑=${if (pinchLeakFixed) "ON" else "OFF"} · " +
                "BDX预建拦截=${if (bdxPreloadBlocked) "ON" else "OFF"} · " +
                "TTWeb降级=${if (ttWebHooked) "ON" else "OFF"} · " +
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
     * 后台线程通过原生 Keva.getRepo(...) 同步或关闭还原底层配置：
     * - telemetryMuted 管原有 5 项（alog_instance_settings / monitor_downgrade / monitor_switch_config / mem_low_opt / signal_stack_madvise_opt）；
     * - memOptEnabled 管 Round 4/5/6/7 字节码实证的 20 项官方省内存/防泄漏/降预载开关（仅 41.5.0，独立持久化状态键避免误还原）。
     *   注：X.1JEA.<init>/LJ() 与 SignalStackClassDexCacheOptTask.run 均对 ab_repo_cold_boot 严格使用单进程模式（mode=0），故必须走 getSingleRepo。
     */
    private fun patchOrRestoreDataKevaConfigsSafely(cl: ClassLoader): Int {
        val ctx = HostRuntime.appContext
        val statePrefs = runCatching {
            ctx?.getSharedPreferences(KEVA_PATCH_PREFS, android.content.Context.MODE_PRIVATE)
        }.getOrNull()
        val previouslyPatched = statePrefs?.getBoolean(KEY_KEVA_PATCHED, false) == true
        val previouslyR4Patched = statePrefs?.getBoolean(KEY_R4_KEVA_PATCHED, false) == true
        val shouldPatch = telemetryMuted
        val shouldPatchR4 = memOptEnabled && isDouyin41501()
        val needTelemetryOp = shouldPatch || previouslyPatched
        val needR4Op = shouldPatchR4 || previouslyR4Patched

        if (!needTelemetryOp && !needR4Op) return 0

        var count = 0
        var r4Count = 0
        runCatching {
            val kevaCls = XposedHelpers.findClassIfExists(KEVA_CLASS, cl) ?: return 0

            fun getRepo(name: String): Any? = runCatching {
                XposedHelpers.callStaticMethod(kevaCls, "getRepo", name, 1)
            }.recoverCatching {
                XposedHelpers.callStaticMethod(kevaCls, "getRepo", name)
            }.getOrNull()

            fun getSingleRepo(name: String): Any? = runCatching {
                XposedHelpers.callStaticMethod(kevaCls, "getRepo", name)
            }.recoverCatching {
                XposedHelpers.callStaticMethod(kevaCls, "getRepo", name, 0)
            }.getOrNull()

            if (needTelemetryOp) {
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
                    // 安全白名单键：SignalStackOpt（SignalStackClassDexCacheOptTask 实证单参 Keva.getRepo("ab_repo_cold_boot")，严禁触碰黑名单 4 键）
                    getSingleRepo(COLD_BOOT_REPO_NAME)?.let { repo ->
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
                    getSingleRepo(COLD_BOOT_REPO_NAME)?.let { repo ->
                        runCatching { XposedHelpers.callMethod(repo, "erase", "signal_stack_madvise_opt") }
                        count++
                    }
                    statePrefs?.edit()?.putBoolean(KEY_KEVA_PATCHED, false)?.apply()
                }
            }

            if (needR4Op) {
                if (shouldPatchR4) {
                    // X.1JEA.<init>/LJ() 严格使用单进程 Keva.getRepo("ab_repo_cold_boot") / getRepoSync(..., 0)
                    getSingleRepo(COLD_BOOT_REPO_NAME)?.let { repo ->
                        // 清理旧版曾误写入的已回退竞态键（幂等）
                        runCatching { XposedHelpers.callMethod(repo, "erase", REVERTED_PRELOAD_MSG_RECYCLE_KEY) }
                        R4_COLD_BOOT_BOOL_KEYS.forEach { (key, value) ->
                            runCatching {
                                XposedHelpers.callMethod(repo, "storeBoolean", key, value)
                                r4Count++
                            }
                        }
                        R4_COLD_BOOT_INT_KEYS.forEach { (key, value) ->
                            runCatching {
                                XposedHelpers.callMethod(repo, "storeInt", key, value)
                                r4Count++
                            }
                        }
                    }
                    // SharePreferencePreloadTask.run 与 LX/0946.LIZ 均用单参 Keva.getRepo("keva_preload_names_")
                    getSingleRepo("keva_preload_names_")?.let { repo ->
                        runCatching {
                            XposedHelpers.callMethod(
                                repo,
                                "storeInt",
                                "keva_repo_preload_ab",
                                KEVA_REPO_PRELOAD_AB_DISABLE_LEGACY_PRELOAD
                            )
                            r4Count++
                        }
                    }
                    if (r4Count > 0) {
                        statePrefs?.edit()?.putBoolean(KEY_R4_KEVA_PATCHED, true)?.apply()
                    }
                } else {
                    getSingleRepo(COLD_BOOT_REPO_NAME)?.let { repo ->
                        runCatching { XposedHelpers.callMethod(repo, "erase", REVERTED_PRELOAD_MSG_RECYCLE_KEY) }
                        R4_COLD_BOOT_BOOL_KEYS.keys.forEach { key ->
                            runCatching { XposedHelpers.callMethod(repo, "erase", key) }
                            r4Count++
                        }
                        R4_COLD_BOOT_INT_KEYS.keys.forEach { key ->
                            runCatching { XposedHelpers.callMethod(repo, "erase", key) }
                            r4Count++
                        }
                    }
                    getSingleRepo("keva_preload_names_")?.let { repo ->
                        runCatching { XposedHelpers.callMethod(repo, "erase", "keva_repo_preload_ab") }
                        r4Count++
                    }
                    statePrefs?.edit()?.putBoolean(KEY_R4_KEVA_PATCHED, false)?.apply()
                }
            }
        }
        val totalCount = count + r4Count
        if (count > 0) {
            HostRuntime.log(
                LogLevel.INFO,
                "PERF",
                if (shouldPatch) "Keva 底层参数后台同步完成 ($count 项)" else "Keva 底层参数已按开关关闭还原 ($count 项)"
            )
        }
        if (r4Count > 0) {
            HostRuntime.log(
                LogLevel.INFO,
                "PERF",
                if (shouldPatchR4) "官方低内存 AB 参数后台同步完成 ($r4Count 项)" else "官方低内存 AB 参数已按开关关闭还原 ($r4Count 项)"
            )
        }
        return totalCount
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
     * 停用财经端智能 JS 引擎 caijing_pay_intelligence（释放 QuickJS/PrimJS Heap），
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
        // v3.5.0：停用 Fresco 图片超分 libbmf_hydra_lite.so 加载（返回 false 安全回退普通图片显示）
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
                            HostRuntime.recordPerfTaskBlocked("[禁P2P/PCDN] AVMDLDataLoader.$name")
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

    /**
     * 经过字节码与调用方实证的零崩溃 Java 层监控 SDK 阻断：
     * - CompactDiskMonitor/IOMonitor/MethodDiscover/NativeCoverageJni/NativeResourceHandler 严禁在 C 层盲拦 dlopen，
     *   统一在 Java 入口处短路返回（并在 41.5.0 下抢在 <clinit> 前拦截启动入口）。
     * - 绝不触碰 CoffeeNative（被 coffee.json.NativeBridge.<clinit> 依赖用于 JSON 解析）与 BDLocationBridge。
     */
    private fun hookExtraTelemetrySdks(cl: ClassLoader): Int {
        var count = 0
        val targets = listOf(
            "com.bytedance.ies.ugc.disktracing.CompactDiskMonitor" to listOf("start", "startNewWatching", "initNewFileMonitor"),
            "com.bytedance.ies.ugc.disktracing.IOMonitor" to listOf("init", "startIOMonitoring", "nativeIOInit", "nativeStartIOMonitoring"),
            "com.bytedance.nativecoverage.internal.NativeCoverageJni" to listOf("nativeInit", "nativeStartSoLoadMonitor"),
            "com.bytedance.method_discover.MethodDiscover" to listOf("init", "quickInit", "startHookAndLog", "dumpAllExecutedMethodSorted"),
            "com.bytedance.badger.collect.impl.manager.NativeLogManager" to listOf("ensureLoaded"),
            "com.bytedance.android.sniper.NativeResourceHandler" to listOf("start"),
            "com.bytedance.jarvis.core.Jarvis" to listOf("init"),
            "com.bytedance.monitor.collector.PerfMonitorManager" to listOf("loadLibrary")
        )
        for ((clsName, methods) in targets) {
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val simple = cls.simpleName
                var hookedAny = false
                for (m in methods) {
                    val hooks = XposedBridge.hookAllMethods(cls, m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!telemetryMuted) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[监控SDK阻断] $simple.$m")
                        }
                    })
                    if (hooks.isNotEmpty()) hookedAny = true
                }
                if (hookedAny) count++
            }
        }
        if (isDouyin41501()) {
            // 在 X.0BvD.LIZIZ 中仅阻断 monitorcollector-lib（返回 false，杜绝 fallback LIZJ 解压 IO）
            runCatching {
                val bvCls = XposedHelpers.findClassIfExists("X.0BvD", cl) ?: return@runCatching
                val hooks = XposedBridge.hookAllMethods(bvCls, "LIZIZ", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!telemetryMuted) return
                        val libName = param.args?.getOrNull(1) as? String ?: return
                        if (libName == "monitorcollector-lib") {
                            param.result = false
                            HostRuntime.recordPerfTaskBlocked("[监控SO阻断] X.0BvD.LIZIZ(monitorcollector-lib)")
                        }
                    }
                })
                if (hooks.isNotEmpty()) count++
            }
            // 抢在 CompactDiskMonitor.<clinit> 与 MethodDiscover.<clinit> 加载 .so / 开 DB 之前阻断启动器
            listOf(
                "X.1LRu" to "run",
                "com.aweme.storage.FileCacheManagerServiceImpl" to "LJJJI",
                "X.1Zwt" to "LIZIZ"
            ).forEach { (clsName, mName) ->
                runCatching {
                    val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                    val hooks = XposedBridge.hookAllMethods(cls, mName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!telemetryMuted) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[监控初始化阻断] ${cls.simpleName}.$mName")
                        }
                    })
                    if (hooks.isNotEmpty()) count++
                }
            }
        }
        return count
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

    /**
     * 主进程死进程发起方三层拦截（:diskclean / :push / :pushservice / :smp / :bm / :miniapp* 静默预加载）：
     * 100% 放行 DBgPlayService、:ttplayer 及用户主动打开的小程序页面。
     */
    private fun hookDeadProcessLaunchInterceptors(cl: ClassLoader): Int {
        var count = 0
        val is41501 = HostRuntime.getHostVersionCode() == DOUYIN_41_5_0_VER_CODE

        // 1. :diskclean 发起方拦截
        val diskCleanMethods = listOf(
            "com.ss.android.ugc.aweme.legoImp.task.StorageTask" to "run",
            "com.aweme.storage.FileCacheManager" to "LJIIJJI",
            "com.aweme.storage.FileCacheManager" to "LJIILIIL",
            "com.aweme.storage.CompatJobService" to "LIZ"
        )
        for ((clsName, mName) in diskCleanMethods) {
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val hooks = XposedBridge.hookAllMethods(cls, mName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordPerfTaskBlocked("[禁后台磁盘清理进程] ${cls.simpleName}.$mName")
                    }
                })
                if (hooks.isNotEmpty()) count++
            }
        }

        // 2. :push / :pushservice / :smp 发起方拦截
        runCatching {
            val allianceCls = XposedHelpers.findClassIfExists(
                "com.bytedance.alliance.core.AllianceServiceImpl",
                cl
            ) ?: return@runCatching
            val hooks = XposedBridge.hookAllMethods(allianceCls, "onMainProcessStart", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    applySafeDefaultReturn(param)
                    HostRuntime.recordPerfTaskBlocked("[禁Push互保] AllianceServiceImpl.onMainProcessStart")
                }
            })
            if (hooks.isNotEmpty()) count++
        }

        if (is41501) {
            listOf(
                "X.0D8P" to "LJJIJL",
                "X.0D6R" to "LJJIJL",
                "X.0C9i" to "run"
            ).forEach { (clsName, mName) ->
                runCatching {
                    val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                    val hooks = XposedBridge.hookAllMethods(cls, mName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!pitayaDisabled) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[禁Push保活] $clsName.$mName")
                        }
                    })
                    if (hooks.isNotEmpty()) count++
                }
            }
            runCatching {
                val d1pCls = XposedHelpers.findClassIfExists("X.0D1p", cl) ?: return@runCatching
                val hooks = XposedBridge.hookAllMethods(d1pCls, "LIZ", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        val procEnumName = param.args?.firstOrNull()?.toString() ?: return
                        if (procEnumName.contains("PUSH", ignoreCase = true) ||
                            procEnumName.contains("SMP", ignoreCase = true)
                        ) {
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[禁Push/SMP拉起] X.0D1p.LIZ($procEnumName)")
                        }
                    }
                })
                if (hooks.isNotEmpty()) count++
            }
            // 3. :bm 基准测速进程发起方拦截
            listOf(
                "X.1h1d" to "LIZ",
                "com.ss.android.ugc.aweme.benchmark.BenchmarkInitRequest" to "request"
            ).forEach { (clsName, mName) ->
                runCatching {
                    val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                    val hooks = XposedBridge.hookAllMethods(cls, mName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!pitayaDisabled) return
                            applySafeDefaultReturn(param)
                            HostRuntime.recordPerfTaskBlocked("[禁Benchmark拉起] ${cls.simpleName}.$mName")
                        }
                    })
                    if (hooks.isNotEmpty()) count++
                }
            }
        }

        // 4. :miniapp* 静默预加载 Task 拦截（放行用户主动启动的小程序）
        runCatching {
            val miniPreloadCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.legoImp.task.MiniAppPreloadProcessTask",
                cl
            ) ?: return@runCatching
            val hooks = XposedBridge.hookAllMethods(miniPreloadCls, "run", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    applySafeDefaultReturn(param)
                    HostRuntime.recordMiniAppPreloadBlocked("已拦截主进程 MiniAppPreloadProcessTask 静默预加载")
                }
            })
            if (hooks.isNotEmpty()) count++
        }

        // 5. ContextImpl.bindService / startService 出口精准拦截非用户显式操作的后台进程拉起
        val blockedTargetServices = setOf(
            "com.aweme.storage.CompatJobService",
            "com.aweme.storage.JobService",
            "com.aweme.storage.EnlargeJobService",
            "com.aweme.storage.EnlargeCompatJobService",
            "com.ss.android.ugc.aweme.storage.service.ExtendSystemCleanService",
            "com.oplus.phonemanager.appselfclean.service.AppSelfCleanService",
            "com.ss.android.message.PushJobService",
            "com.ss.android.message.NotifyService",
            "com.ss.android.message.log.LogService",
            "com.ss.android.ugc.aweme.process.KeepPushLaunchService",
            "com.ss.android.newmedia.redbadge.RedBadgePushProcessService",
            "com.xiaomi.push.service.XMPushService",
            "com.xiaomi.push.service.XMJobService",
            "com.taobao.accs.internal.AccsJobService",
            "com.taobao.accs.ChannelService",
            "com.taobao.accs.ChannelService\$KernelService",
            "com.bytedance.sdk.account.sync.AccountSyncService",
            "com.ss.android.ugc.aweme.legoImp.task.appkiller.push.BackgroundPushService",
            "com.ss.android.ugc.aweme.legoImp.task.appkiller.push.BackgroundPushV2Service",
            "com.ss.android.ugc.aweme.legoImp.task.appkiller.RestartApplicationService",
            "com.ss.android.ugc.aweme.legoImp.task.appkiller.RestartApplicationV2Service",
            "com.ss.android.ugc.aweme.impl.ListenMainProcessService",
            "com.bytedance.common.process.service.CrossProcessServiceForPush",
            "com.bytedance.common.process.service.CrossProcessServiceForPushService",
            "com.bytedance.common.process.service.CrossProcessServiceForSmp",
            "com.bytedance.push.alliance.DsProcessService",
            "com.benchmark.BenchmarkService",
            "com.benchmark.collection.service.ByteBenchService"
        )
        val blockedJobServices = setOf(
            "com.aweme.storage.CompatJobService",
            "com.aweme.storage.EnlargeCompatJobService",
            "com.taobao.accs.internal.AccsJobService",
            "com.ss.android.message.PushJobService",
            "com.xiaomi.push.service.XMJobService"
        )
        val diskCleanJobId = 0x123451

        // 5.1 主进程侧同步阻断存储清理组件（严格区分 JobService 子类与普通 Service 子类）
        listOf(
            "com.aweme.storage.CompatJobService",
            "com.aweme.storage.EnlargeCompatJobService"
        ).forEach { jobClsName ->
            runCatching {
                val cls = XposedHelpers.findClassIfExists(jobClsName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(cls, "onStartJob", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        param.result = false
                        HostRuntime.recordPerfTaskBlocked("[禁后台磁盘清理Job] ${cls.simpleName}.onStartJob")
                    }
                }).also { if (it.isNotEmpty()) count++ }
                XposedBridge.hookAllMethods(cls, "onStopJob", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        param.result = false
                    }
                })
            }
        }
        listOf(
            "com.aweme.storage.JobService",
            "com.aweme.storage.EnlargeJobService",
            "com.oplus.phonemanager.appselfclean.service.AppSelfCleanService"
        ).forEach { svcClsName ->
            runCatching {
                val cls = XposedHelpers.findClassIfExists(svcClsName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(cls, "onCreate", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!pitayaDisabled) return
                        (param.thisObject as? android.app.Service)?.let { svc ->
                            runCatching { svc.stopSelf() }
                        }
                        param.result = null
                        HostRuntime.recordPerfTaskBlocked("[禁后台磁盘清理服务] ${cls.simpleName}.onCreate")
                    }
                }).also { if (it.isNotEmpty()) count++ }
            }
        }

        // 5.2 主进程侧拦截 JobScheduler.schedule / enqueue，杜绝持久化清理与推送 Job 反复登记
        runCatching {
            val runtimeSchedulerCls = runCatching {
                HostRuntime.appContext?.getSystemService(Context.JOB_SCHEDULER_SERVICE)?.javaClass
            }.getOrNull()
            val jsImplCls = runtimeSchedulerCls
                ?: XposedHelpers.findClassIfExists("android.app.JobSchedulerImpl", cl)
                ?: XposedHelpers.findClassIfExists("android.app.JobSchedulerImpl", null)
                ?: return@runCatching
            val jobHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    val info = param.args?.firstOrNull { it is JobInfo } as? JobInfo ?: return
                    val svcName = info.service?.className ?: ""
                    if (svcName.contains("DBgPlayService") || svcName.contains("ttplayer", ignoreCase = true)) {
                        return
                    }
                    if (info.id == diskCleanJobId || svcName in blockedJobServices) {
                        param.result = JobScheduler.RESULT_SUCCESS
                        HostRuntime.recordPerfTaskBlocked("[禁注册后台Job] ${svcName.substringAfterLast('.')}#${info.id}")
                    }
                }
            }
            listOf("schedule", "enqueue").forEach { m ->
                XposedBridge.hookAllMethods(jsImplCls, m, jobHook).also {
                    if (it.isNotEmpty()) count++
                }
            }
        }

        // 5.3 启动后异步取消历史已登记的被治理 PendingJob（不触碰 OriginalSoundUploadService 等业务任务）
        Thread({
            runCatching {
                val ctx = HostRuntime.appContext ?: return@runCatching
                val scheduler = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return@runCatching
                val jobs = scheduler.allPendingJobs ?: return@runCatching
                var cancelled = 0
                for (job in jobs) {
                    val svcName = job.service?.className ?: ""
                    if (svcName.contains("DBgPlayService") || svcName.contains("ttplayer", ignoreCase = true)) {
                        continue
                    }
                    if (job.id == diskCleanJobId || svcName in blockedJobServices) {
                        runCatching {
                            scheduler.cancel(job.id)
                            cancelled++
                        }
                    }
                }
                if (cancelled > 0) {
                    HostRuntime.log(
                        LogLevel.HIT,
                        "PERF",
                        "已取消历史残留后台定时任务",
                        "cancelled=$cancelled"
                    )
                }
            }
        }, "DyClean-JobClean").apply {
            isDaemon = true
            start()
        }
        runCatching {
            val ctxImplCls = XposedHelpers.findClassIfExists("android.app.ContextImpl", cl)
                ?: Class.forName("android.app.ContextImpl")
            val interceptHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pitayaDisabled) return
                    val intent = param.args?.firstOrNull { it is Intent } as? Intent ?: return
                    val comp: ComponentName = intent.component ?: return
                    val clsName = comp.className
                    // 100% 放行后台听声 DBgPlayService、播放器及用户显式打开的小程序
                    if (clsName.contains("DBgPlayService") ||
                        clsName.contains("ttplayer", ignoreCase = true)
                    ) {
                        return
                    }
                    val isBlockedTarget = clsName in blockedTargetServices ||
                        clsName.startsWith("com.bytedance.alliance.") ||
                        clsName.contains("MiniAppPreload", ignoreCase = true) ||
                        clsName.contains("BdpHostPreload", ignoreCase = true)
                    if (!isBlockedTarget) return

                    val method = param.method as? Method ?: return
                    param.result = when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        else -> null // ComponentName? for startService / startForegroundService
                    }
                    HostRuntime.recordPerfTaskBlocked("[禁后台拉起] ${clsName.substringAfterLast('.')}")
                }
            }
            listOf("startService", "startForegroundService", "bindService", "bindServiceCommon").forEach { m ->
                XposedBridge.hookAllMethods(ctxImplCls, m, interceptHook).also {
                    if (it.isNotEmpty()) count++
                }
            }
        }
        return count
    }

    /**
     * 温和收紧 TTVideoEngine / AVMDLDataLoader / EnginePreloader 真正生效的缓存与队列上限（严禁触碰 4 个黑名单键）。
     * Round 3/复核 汇编实证纠偏（libavmdlv2.so 0x5ff8c + 0x1f58c0 + 0x22c4e0 + X.0Ebq.<init>）：
     * - key=1 / key=0x1d19(7449) (X.0Ebq.LIZ -> +0x790)：main_cache_max_size（默认 300MB），仅封顶 128MB，绝不放大 <=0；
     * - key=2 (X.0Ebq.LIZJ -> +0x10)：open_timeout_sec（MDLVcnDownloaderV3::config 0x9e2cc 乘 1000），严禁误压到 2；
     * - key=3 (X.0Ebq.LIZIZ -> +0x14)：rw_timeout_sec（0x942d8 / 0x22c7dc），严禁误压到 2；
     * - key=7 / key=8 在 v2 0x5ff8c 直接返回 -1 被忽略，移除冗余死分支；
     * - key=0x66(102) (X.0Ebq.LJIJJ -> +0x50)：preload_parallel_num（默认 1），仅 >2 时封顶 2，不动正常默认值；
     * - key=0x1ce0 (X.0Ebq.LLIILII -> +0x48)：MDLRingBufferPool / MDLN80PreIOManager buffer 大小（默认 8192），防 AB 拉爆；
     * - key=0x1d0f (X.0Ebq.LLLLL -> +0x418)：队列上限（0x777bc 默认 20），防 AB 拉爆；
     * - 真正的预加载并发/排队上限位于 X.0Ebp.LJJLI() 读取的 LJ.LIZJ (默认 4) / LIZLLL.LIZJ (默认 20)。
     */
    private fun hookVideoCacheAndPreloadWindow(cl: ClassLoader): Boolean {
        var hooked = false
        val is41501 = HostRuntime.getHostVersionCode() == DOUYIN_41_5_0_VER_CODE
        val maxCacheCapBytes = 128 * 1024 * 1024 // 128 MB（原默认 300 MB）

        fun capConfigObject(cfgObj: Any) {
            runCatching {
                val curCache = XposedHelpers.getIntField(cfgObj, "LIZ")
                if (curCache > maxCacheCapBytes) {
                    XposedHelpers.setIntField(cfgObj, "LIZ", maxCacheCapBytes)
                }
                val preloadParallel = XposedHelpers.getIntField(cfgObj, "LJIJJ")
                if (preloadParallel > MAX_MDL_PRELOAD_PARALLEL_NUM) {
                    XposedHelpers.setIntField(cfgObj, "LJIJJ", MAX_MDL_PRELOAD_PARALLEL_NUM)
                }
                val ringBuf = XposedHelpers.getIntField(cfgObj, "LLIILII")
                if (ringBuf > MAX_MDL_RING_BUFFER_SIZE) {
                    XposedHelpers.setIntField(cfgObj, "LLIILII", MAX_MDL_RING_BUFFER_SIZE)
                }
                val queueLimit = XposedHelpers.getIntField(cfgObj, "LLLLL")
                if (queueLimit > MAX_MDL_QUEUE_LIMIT) {
                    XposedHelpers.setIntField(cfgObj, "LLLLL", MAX_MDL_QUEUE_LIMIT)
                }
            }
        }

        if (is41501) {
            runCatching {
                val cfgCls = XposedHelpers.findClassIfExists("X.0Ebq", cl) ?: return@runCatching
                XposedBridge.hookAllConstructors(cfgCls, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val inst = param.thisObject ?: return
                        capConfigObject(inst)
                    }
                })
                hooked = true
            }

            // 字节码实证 X.0Ebp.LJJLI() 设置 execute_preload_task_max_count (LJ.LIZJ, 默认 4) 与 add_preload_task_max_count (LIZLLL.LIZJ, 默认 20)
            runCatching {
                val ebpCls = XposedHelpers.findClassIfExists("X.0Ebp", cl) ?: return@runCatching
                val m = XposedHelpers.findMethodExactIfExists(ebpCls, "LJJLI") ?: return@runCatching
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val inst = param.thisObject ?: return
                        runCatching {
                            val execQ = XposedHelpers.getObjectField(inst, "LJ") ?: return@runCatching
                            val curExec = XposedHelpers.getLongField(execQ, "LIZJ")
                            if (curExec > MAX_PRELOAD_EXEC_COUNT) {
                                XposedHelpers.setLongField(execQ, "LIZJ", MAX_PRELOAD_EXEC_COUNT)
                            }
                        }
                        runCatching {
                            val addQ = XposedHelpers.getObjectField(inst, "LIZLLL") ?: return@runCatching
                            val curAdd = XposedHelpers.getLongField(addQ, "LIZJ")
                            if (curAdd > MAX_PRELOAD_ADD_COUNT) {
                                XposedHelpers.setLongField(addQ, "LIZJ", MAX_PRELOAD_ADD_COUNT)
                            }
                        }
                    }
                })
                hooked = true
            }

            // 字节码实证 EnginePreloader.LJJIIJ (LJLZ) 与 LJJIIJZLJL (LJLLILLLL) 为零淘汰 ConcurrentHashMap
            runCatching {
                val epCls = XposedHelpers.findClassIfExists(ENGINE_PRELOADER_CLS, cl) ?: return@runCatching
                val makeTrimHook = { fieldName: String ->
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val inst = param.thisObject ?: return
                            if (enginePreloaderRef?.get() !== inst) {
                                enginePreloaderRef = WeakReference(inst)
                            }
                            val model = param.args?.firstOrNull()
                            val keepKey = if (model != null) {
                                runCatching { XposedHelpers.callMethod(model, "LJJJJLL") }.getOrNull()
                            } else null
                            val map = runCatching {
                                XposedHelpers.getObjectField(inst, fieldName) as? ConcurrentHashMap<*, *>
                            }.getOrNull() ?: return
                            trimConcurrentMapBounded(
                                map,
                                maxSize = MAX_PRELOADER_MAP_HIGH,
                                targetSize = MAX_PRELOADER_MAP_TARGET,
                                keepKey = keepKey
                            )
                        }
                    }
                }
                XposedBridge.hookAllMethods(epCls, "LJLZ", makeTrimHook("LJJIIJ"))
                XposedBridge.hookAllMethods(epCls, "LJLLILLLL", makeTrimHook("LJJIIJZLJL"))
                hooked = true
            }
        }

        runCatching {
            val mdlCls = XposedHelpers.findClassIfExists(AVMDL_LOADER, cl) ?: return@runCatching
            val cfgHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfgObj = param.args?.firstOrNull() ?: return
                    if (is41501 && cfgObj.javaClass.name == "X.0Ebq") {
                        capConfigObject(cfgObj)
                    }
                }
            }
            XposedBridge.hookAllMethods(mdlCls, "setConfigure", cfgHook)
            // 字节码实证 startInternal(J) 直接调用 setConfigureInternal(X.0Ebq)，补充拦截防绕过
            XposedBridge.hookAllMethods(mdlCls, "setConfigureInternal", cfgHook)
            XposedBridge.hookAllMethods(mdlCls, "setIntValue", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val key = param.args?.getOrNull(0) as? Int ?: return
                    val value = param.args?.getOrNull(1) as? Int ?: return
                    if ((key == MDL_KEY_MAX_CACHE_SIZE || key == MDL_KEY_MAX_CACHE_SIZE_ALT) && value > maxCacheCapBytes) {
                        param.args[1] = maxCacheCapBytes
                    } else if (key == MDL_KEY_PRELOAD_PARALLEL_NUM && value > MAX_MDL_PRELOAD_PARALLEL_NUM) {
                        param.args[1] = MAX_MDL_PRELOAD_PARALLEL_NUM
                    } else if (key == MDL_KEY_RING_BUFFER_SIZE && value > MAX_MDL_RING_BUFFER_SIZE) {
                        param.args[1] = MAX_MDL_RING_BUFFER_SIZE
                    } else if (key == MDL_KEY_QUEUE_LIMIT && value > MAX_MDL_QUEUE_LIMIT) {
                        param.args[1] = MAX_MDL_QUEUE_LIMIT
                    }
                }
            })
            hooked = true
        }
        return hooked
    }

    /**
     * 纯内存收敛 Lynx QuickJS 全局 Context 预热池大小（原默认 5 -> 2，绝不修改持久化本地 env）。
     * 实证依据（liblynx.so + classes39.dex）：
     * - LynxEnv::GetGlobalQuickContextPoolSize(5) 读 Key=0x29 ("global_quick_context_pool_size", EnvType=1)；
     * - LynxEnv::DisableAppServiceFactoryCache() 默认值本身为 true，无需改动；
     * - LynxEnv.prepareLynxGlobalPoolByContextType(1, -1) 按默认池大小预创建 QuickJS Context。
     */
    private fun hookLynxQuickContextPoolCap(cl: ClassLoader): Boolean {
        var hooked = false
        runCatching {
            val lynxCls = XposedHelpers.findClassIfExists(LYNX_ENV_CLS, cl) ?: return@runCatching
            // 复核修复：改用 afterHookedMethod，仅在未配置/非法/<0/>2 时封顶为 "2"，绝不把宿主已配置的 "0" 或 "1" 反向放大为 "2"。
            XposedHelpers.findMethodExactIfExists(
                lynxCls,
                "getStringFromExternalEnv",
                String::class.java
            )?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args?.firstOrNull() as? String ?: return
                        if (key != "global_quick_context_pool_size") return
                        val orig = param.result as? String
                        val parsed = orig?.trim()?.toIntOrNull()
                        if (parsed == null || parsed < 0 || parsed > MAX_LYNX_QUICK_CTX_POOL_SIZE) {
                            param.result = MAX_LYNX_QUICK_CTX_POOL_SIZE.toString()
                        }
                    }
                })
                hooked = true
            }
            // liblynx.so 0x329b14 实证：ctxType == 1 && poolSize <= 0 时调用 GetGlobalQuickContextPoolSize(5)；
            // 此处先查询外部有效值：0 直接跳过 JNI（防 C++ 回退默认 5），1..2 保留原值，其余封顶 2。
            XposedHelpers.findMethodExactIfExists(
                lynxCls,
                "prepareLynxGlobalPoolByContextType",
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE
            )?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val ctxType = param.args?.getOrNull(0) as? Int ?: return
                        val poolSize = param.args?.getOrNull(1) as? Int ?: return
                        if (ctxType != 1) return
                        if (poolSize > MAX_LYNX_QUICK_CTX_POOL_SIZE) {
                            param.args[1] = MAX_LYNX_QUICK_CTX_POOL_SIZE
                        } else if (poolSize <= 0) {
                            val extVal = runCatching {
                                XposedHelpers.callStaticMethod(
                                    lynxCls,
                                    "getStringFromExternalEnv",
                                    "global_quick_context_pool_size"
                                ) as? String
                            }.getOrNull()?.trim()?.toIntOrNull()
                            when {
                                extVal == 0 -> param.result = null
                                extVal != null && extVal in 1..MAX_LYNX_QUICK_CTX_POOL_SIZE -> param.args[1] = extVal
                                else -> param.args[1] = MAX_LYNX_QUICK_CTX_POOL_SIZE
                            }
                        }
                    }
                })
                hooked = true
            }
        }
        return hooked
    }

    /**
     * 安全温和修剪 EnginePreloader 两个零淘汰 ConcurrentHashMap（保留最近/指定条目，绝不 clear()）。
     */
    internal fun trimEnginePreloaderMapsSafely(maxKeep: Int = 16): Int {
        val inst = enginePreloaderRef?.get() ?: return 0
        val keep = maxKeep.coerceAtLeast(8)
        var removedTotal = 0
        listOf("LJJIIJ", "LJJIIJZLJL").forEach { fieldName ->
            val map = runCatching {
                XposedHelpers.getObjectField(inst, fieldName) as? ConcurrentHashMap<*, *>
            }.getOrNull() ?: return@forEach
            removedTotal += trimConcurrentMapBounded(
                map,
                maxSize = keep,
                targetSize = keep,
                keepKey = null
            )
        }
        return removedTotal
    }

    private fun trimConcurrentMapBounded(
        map: ConcurrentHashMap<*, *>,
        maxSize: Int,
        targetSize: Int,
        keepKey: Any?
    ): Int {
        val cur = map.size
        if (cur <= maxSize) return 0
        val budget = (cur - targetSize).coerceAtLeast(0)
        if (budget == 0) return 0
        var removed = 0
        val it = map.keys.iterator()
        while (removed < budget && map.size > targetSize && it.hasNext()) {
            val k = it.next()
            if (keepKey != null && k == keepKey) continue
            it.remove()
            removed++
        }
        return removed
    }

    /**
     * 防止 41.5.0 下 X.1JtJ.LIZ() 将云端默认 keva_preload_ab=0 或 3 回写覆盖 keva_repo_preload_ab=1。
     */
    private fun hookKevaPreloadSyncGuard(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val syncCls = XposedHelpers.findClassIfExists(OBF_415_KEVA_PRELOAD_SYNC, cl) ?: return false
            val m = XposedHelpers.findMethodExactIfExists(syncCls, "LIZ") ?: return false
            if (m.returnType != Void.TYPE) return false
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    param.result = null
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * 拦截 X.1JEA.LJIIL(String, Z) / LJIILL(String, I)，仅在 repoName == "ab_repo_cold_boot"
     * 且键命中已实证白名单的 17 个类路径 AB 键时保底，防止 LX/08tM.LIZ() 运行期按云端默认值冲掉优化值；
     * 开关关闭或非目标 repo 时完全放行。
     */
    private fun isColdBootRepoInstance(inst: Any?): Boolean {
        if (inst == null) return false
        var f = abRepoNameField
        if (!abRepoNameFieldResolved) {
            f = XposedHelpers.findFieldIfExists(inst.javaClass, "LIZJ")?.apply { isAccessible = true }
            abRepoNameField = f
            abRepoNameFieldResolved = true
        }
        val repoName = f?.let { runCatching { it.get(inst) as? String }.getOrNull() } ?: return false
        return repoName == COLD_BOOT_REPO_NAME
    }

    private fun hookColdBootAbWriteGuard(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        var hooked = false
        runCatching {
            val syncCls = XposedHelpers.findClassIfExists(OBF_415_AB_REPO_SYNC, cl) ?: return@runCatching
            XposedHelpers.findMethodExactIfExists(
                syncCls,
                "LJIIL",
                String::class.java,
                java.lang.Boolean.TYPE
            )?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!memOptEnabled) return
                        if (!isColdBootRepoInstance(param.thisObject)) return
                        val key = param.args?.firstOrNull() as? String ?: return
                        val overrideVal = R4_COLD_BOOT_BOOL_KEYS[key] ?: return
                        param.args[1] = overrideVal
                    }
                })
                hooked = true
            }
            XposedHelpers.findMethodExactIfExists(
                syncCls,
                "LJIILL",
                String::class.java,
                java.lang.Integer.TYPE
            )?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!memOptEnabled) return
                        if (!isColdBootRepoInstance(param.thisObject)) return
                        val key = param.args?.firstOrNull() as? String ?: return
                        val overrideVal = R4_COLD_BOOT_INT_KEYS[key] ?: return
                        param.args[1] = overrideVal
                    }
                })
                hooked = true
            }
        }
        return hooked
    }

    /**
     * 应用或安全还原 ThreadPoolHelper 静态上限及已提前创建的 LIZJ (tp-io) 实例；
     * 还原时仅当字段仍等于本模块写入的上限值才回写，避免覆盖宿主后续动态调整。
     */
    private fun applyOrRestoreThreadPoolCaps(enable: Boolean) {
        synchronized(tpStateLock) {
            val helperCls = tpHelperClsRef ?: return
            if (enable) {
                val curIo = runCatching { XposedHelpers.getStaticIntField(helperCls, "LIZLLL") }.getOrDefault(0)
                if (curIo <= 0 || curIo > MAX_TP_IO_POOL_SIZE) {
                    if (tpOrigIoPoolSize == null) tpOrigIoPoolSize = curIo
                    runCatching { XposedHelpers.setStaticIntField(helperCls, "LIZLLL", MAX_TP_IO_POOL_SIZE) }
                }
                val curKeepAlive = runCatching { XposedHelpers.getStaticIntField(helperCls, "LJ") }.getOrDefault(30)
                if (curKeepAlive > MAX_TP_KEEP_ALIVE_SEC) {
                    if (tpOrigKeepAliveSec == null) tpOrigKeepAliveSec = curKeepAlive
                    runCatching { XposedHelpers.setStaticIntField(helperCls, "LJ", MAX_TP_KEEP_ALIVE_SEC) }
                }
                val curSerialKeepAlive = runCatching { XposedHelpers.getStaticIntField(helperCls, "LJFF") }.getOrDefault(30)
                if (curSerialKeepAlive > MAX_TP_SERIAL_FIXED_KEEP_ALIVE_SEC) {
                    if (tpOrigSerialKeepAliveSec == null) tpOrigSerialKeepAliveSec = curSerialKeepAlive
                    runCatching { XposedHelpers.setStaticIntField(helperCls, "LJFF", MAX_TP_SERIAL_FIXED_KEEP_ALIVE_SEC) }
                }
                // 兜底：若 LIZJ (tp-io) 在 install() 之前已按 128 创建，则在不破坏 corePoolSize 前提下收敛上限
                val existingIo = runCatching {
                    XposedHelpers.getStaticObjectField(helperCls, "LIZJ") as? java.util.concurrent.ThreadPoolExecutor
                }.getOrNull()
                if (existingIo != null && existingIo.corePoolSize <= MAX_TP_IO_POOL_SIZE) {
                    if (existingIo.maximumPoolSize > MAX_TP_IO_POOL_SIZE) {
                        if (tpOrigExistingIoMaxSize == null) {
                            tpOrigExistingIoMaxSize = existingIo.maximumPoolSize
                            tpExistingIoRef = java.lang.ref.WeakReference(existingIo)
                        }
                        runCatching { existingIo.maximumPoolSize = MAX_TP_IO_POOL_SIZE }
                    }
                    val curKaMs = existingIo.getKeepAliveTime(java.util.concurrent.TimeUnit.MILLISECONDS)
                    val maxKaMs = MAX_TP_KEEP_ALIVE_SEC * 1000L
                    if (curKaMs > maxKaMs) {
                        if (tpOrigExistingIoKeepAliveMs == null) {
                            tpOrigExistingIoKeepAliveMs = curKaMs
                            tpExistingIoRef = java.lang.ref.WeakReference(existingIo)
                        }
                        runCatching { existingIo.setKeepAliveTime(maxKaMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
                    }
                }
            } else {
                tpOrigIoPoolSize?.let { orig ->
                    val cur = runCatching { XposedHelpers.getStaticIntField(helperCls, "LIZLLL") }.getOrNull()
                    if (cur == MAX_TP_IO_POOL_SIZE) {
                        runCatching { XposedHelpers.setStaticIntField(helperCls, "LIZLLL", orig) }
                    }
                    tpOrigIoPoolSize = null
                }
                tpOrigKeepAliveSec?.let { orig ->
                    val cur = runCatching { XposedHelpers.getStaticIntField(helperCls, "LJ") }.getOrNull()
                    if (cur == MAX_TP_KEEP_ALIVE_SEC) {
                        runCatching { XposedHelpers.setStaticIntField(helperCls, "LJ", orig) }
                    }
                    tpOrigKeepAliveSec = null
                }
                tpOrigSerialKeepAliveSec?.let { orig ->
                    val cur = runCatching { XposedHelpers.getStaticIntField(helperCls, "LJFF") }.getOrNull()
                    if (cur == MAX_TP_SERIAL_FIXED_KEEP_ALIVE_SEC) {
                        runCatching { XposedHelpers.setStaticIntField(helperCls, "LJFF", orig) }
                    }
                    tpOrigSerialKeepAliveSec = null
                }
                val ioExec = tpExistingIoRef?.get()
                if (ioExec != null) {
                    tpOrigExistingIoMaxSize?.let { orig ->
                        if (ioExec.maximumPoolSize == MAX_TP_IO_POOL_SIZE) {
                            runCatching { ioExec.maximumPoolSize = orig }
                        }
                    }
                    tpOrigExistingIoKeepAliveMs?.let { orig ->
                        val maxKaMs = MAX_TP_KEEP_ALIVE_SEC * 1000L
                        if (ioExec.getKeepAliveTime(java.util.concurrent.TimeUnit.MILLISECONDS) == maxKaMs) {
                            runCatching { ioExec.setKeepAliveTime(orig, java.util.concurrent.TimeUnit.MILLISECONDS) }
                        }
                    }
                }
                tpOrigExistingIoMaxSize = null
                tpOrigExistingIoKeepAliveMs = null
                tpExistingIoRef = null
            }
        }
    }

    /**
     * 线程风暴安全收敛（classes48.dex 字节码实证）：
     * - ThreadPoolHelper.LIZLLL 默认 0（代表 getIOExecutor 128），仅 <=0 或 >24 时封顶为 24，绝不放大 1..24；
     * - ThreadPoolHelper.LJ 默认 30s（tp-io / tp-default / tp-reject），仅 >12s 时封顶为 12s；
     * - ThreadPoolHelper.LJFF 默认 30s（tp-serial / tp-fixed，当 options.LJFF < 0 时），仅 >15s 时封顶为 15s；
     * - 若 LIZJ (tp-io) 在 install 前已创建，同步收敛其 maximumPoolSize/keepAliveTime，并支持开关切回还原；
     * - X.1jBe.LIZ(ThreadPoolOptions) 封顶 options.LJII 与返回执行器 maximumPoolSize <= 24（含 options==null 分支）。
     */
    private fun hookThreadPoolStormCaps(cl: ClassLoader): Boolean {
        var hooked = false
        runCatching {
            val helperCls = XposedHelpers.findClassIfExists(THREAD_POOL_HELPER_CLS, cl) ?: return@runCatching
            tpHelperClsRef = helperCls
            if (memOptEnabled) {
                applyOrRestoreThreadPoolCaps(true)
            }
            hooked = true
        }
        if (isDouyin41501()) {
            runCatching {
                val tpFactoryCls = XposedHelpers.findClassIfExists(OBF_415_TP_IO_FACTORY, cl) ?: return@runCatching
                val optsCls = XposedHelpers.findClassIfExists("com.ss.android.ugc.aweme.thread.ThreadPoolOptions", cl)
                val m = if (optsCls != null) {
                    XposedHelpers.findMethodExactIfExists(tpFactoryCls, "LIZ", optsCls)
                } else {
                    tpFactoryCls.declaredMethods.firstOrNull { it.name == "LIZ" && it.parameterTypes.size == 1 }
                } ?: return@runCatching
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!memOptEnabled) return
                        val opts = param.args?.firstOrNull() ?: return
                        runCatching {
                            val cur = XposedHelpers.getIntField(opts, "LJII")
                            if (cur <= 0 || cur > MAX_TP_IO_POOL_SIZE) {
                                XposedHelpers.setIntField(opts, "LJII", MAX_TP_IO_POOL_SIZE)
                            }
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!memOptEnabled) return
                        val exec = param.result as? java.util.concurrent.ThreadPoolExecutor ?: return
                        runCatching {
                            if (exec.maximumPoolSize > MAX_TP_IO_POOL_SIZE && exec.corePoolSize <= MAX_TP_IO_POOL_SIZE) {
                                exec.maximumPoolSize = MAX_TP_IO_POOL_SIZE
                            }
                        }
                    }
                })
                hooked = true
            }
            // Round 5 实证护栏：LX/1Isx.LIZ(Context) 晚于 install() 运行时会无条件将 io_pool_size_repo sput 进 ThreadPoolHelper.LIZLLL
            runCatching {
                val isxCls = XposedHelpers.findClassIfExists(OBF_415_COLD_BOOT_IO_OVERRIDE, cl) ?: return@runCatching
                val m = XposedHelpers.findMethodExactIfExists(isxCls, "LIZ", Context::class.java) ?: return@runCatching
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!memOptEnabled) return
                        applyOrRestoreThreadPoolCaps(true)
                    }
                })
                hooked = true
            }
        }
        return hooked
    }

    /**
     * Round 5 实证：comment_high_memory_reduce_use (X.00uX.LIZ()Z)。
     * 全 53 DEX 核实 LX/00uX.LIZIZ 仅 <clinit>/LIZ() 访问，LX/0a33 强引用字段零外部直读，
     * 15 处消费点（classes13.dex 14 处 + LY/AObjectS346S0000000_39.invoke$1）覆盖 WeakReference 包装组件/VM、
     * Fragment 生命周期绑定、RecyclerView attach/detach EventBus 解绑（3 个子类均调用 LJJIIZI）；
     * 高内存回调 DDPFCommentBridgeImpl 已校验 checkShowing=true 不误关正在显示的评论区。
     * 注：首次调用锁存进程级结果以对齐 Kotlin Lazy 语义，防止运行期动态切换导致 LX/0a33 强/弱引用字段错位。
     */
    private fun hookCommentHighMemoryReduce(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(OBF_415_COMMENT_HIGH_MEM_REDUCE, cl) ?: return false
            val m = XposedHelpers.findMethodExactIfExists(cls, "LIZ") ?: return false
            if (!Modifier.isStatic(m.modifiers) || m.returnType != java.lang.Boolean.TYPE) return false
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    var eff = commentHighMemEffective.get()
                    if (eff == -1) {
                        val candidate = if (memOptEnabled) 1 else 0
                        commentHighMemEffective.compareAndSet(-1, candidate)
                        eff = commentHighMemEffective.get()
                    }
                    if (eff != 1) return
                    param.result = true
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * 保守读取宿主冷启动阶段标志 LX/1Im1.LIZ（默认 true，首屏结束后由 AppLaunchFpsReportHelp.LIZJ 置 false）。
     * 仅使用 findLoadedClass 避免提前触发 <clinit>；读取失败或尚未加载时保守视为仍在冷启动阶段。
     */
    private fun isHostColdLaunchPhase(cl: ClassLoader): Boolean {
        var f = coldLaunchFlagField
        if (!coldLaunchFlagFieldResolved) {
            val loaded = runCatching {
                val flc = ClassLoader::class.java.getDeclaredMethod("findLoadedClass", String::class.java)
                    .apply { isAccessible = true }
                flc.invoke(cl, OBF_415_COLD_LAUNCH_FLAG) as? Class<*>
            }.getOrNull() ?: return true
            f = XposedHelpers.findFieldIfExists(loaded, "LIZ")?.takeIf {
                Modifier.isStatic(it.modifiers) && it.type == java.lang.Boolean.TYPE
            }?.apply { isAccessible = true }
            coldLaunchFlagField = f
            coldLaunchFlagFieldResolved = true
        }
        return f?.let { runCatching { it.getBoolean(null) }.getOrNull() } ?: true
    }

    /**
     * Round 5 实证：NitaConfigServiceImpl.LIZIZ()Z 读取 key_nita_mem_opt_force_disable_cache，
     * 全 53 DEX 唯一消费者为 Nita.preCreateView(String, int, Context)，返回 true 直接跳过后台预建 View（LX/1X5q.LIZ 100% 按需 inflate）。
     * 严格尊重宿主冷启动保护 LX/1Im1.LIZ：冷启动阶段（true）不强改，首屏结束后（false）生效，与官方语义完全一致。
     */
    private fun hookNitaDisablePreCreateCache(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(NITA_CONFIG_SERVICE_IMPL_CLS, cl) ?: return false
            val m = XposedHelpers.findMethodExactIfExists(cls, "LIZIZ") ?: return false
            if (m.returnType != java.lang.Boolean.TYPE) return false
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    if (isHostColdLaunchPhase(cl)) return
                    param.result = true
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * Round 5 实证加固：ConnectManagerLeakOptAB (X.1J6C.LIZ(Application)，实例方法) 内部仅捕获
     * NoSuchMethodException/NoSuchFieldException，外层 JatoBootFinishTask.run 0302 无 try/catch；
     * 在 Android 14+ 严格 hiddenapi 下若抛 SecurityException 会打断后续 Tlab/GC 优化任务。
     * 致命 JVM 错误（VirtualMachineError/ThreadDeath）立即重抛，绝不吞并。
     */
    private fun hookConnectManagerLeakOptGuard(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(OBF_415_CONNECT_MGR_LEAK_OPT, cl) ?: return false
            val m = XposedHelpers.findMethodExactIfExists(cls, "LIZ", Application::class.java) ?: return false
            if (Modifier.isStatic(m.modifiers) || m.returnType != Void.TYPE) return false
            XposedBridge.hookMethod(m, object : XC_MethodReplacement() {
                override fun replaceHookedMethod(param: MethodHookParam): Any? {
                    try {
                        return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args)
                    } catch (t: Throwable) {
                        if (t is VirtualMachineError || t is ThreadDeath) throw t
                        HostRuntime.log(
                            LogLevel.WARN,
                            "PERF",
                            "ConnectManagerLeakOpt 初始化异常已隔离",
                            t.javaClass.simpleName + ": " + (t.message ?: "")
                        )
                        return null
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * Round 6 实证（libttmplayer.so 0x204d94/0x2240dc/0x2a649c + classes46.dex AJMediaCodec）：
     * 宿主默认硬件解码持久化池 pPool 容量为 2（LX/1f3x.<init>），但云端/AB 可经 av_key=25539 / direct_key_48889
     * 调 AJMediaCodec.setUnifyCodecPersistPoolSize(int) 拉高至 5。
     * 仅在 memOptEnabled 时将 >2 的请求封顶为 2（保留 <=2 与 <=0 原路径，不影响秒播复用）。
     */
    private fun hookMediaCodecPersistPoolCap(cl: ClassLoader): Boolean {
        return runCatching {
            val codecCls = XposedHelpers.findClassIfExists(AJ_MEDIA_CODEC_CLS, cl) ?: return false
            val m = XposedHelpers.findMethodExactIfExists(
                codecCls,
                "setUnifyCodecPersistPoolSize",
                java.lang.Integer.TYPE
            ) ?: return false
            if (Modifier.isStatic(m.modifiers) || m.returnType != Void.TYPE) return false
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    val requested = param.args?.getOrNull(0) as? Int ?: return
                    if (requested > MAX_MEDIA_CODEC_PERSIST_POOL_SIZE) {
                        param.args[0] = MAX_MEDIA_CODEC_PERSIST_POOL_SIZE
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * Round 6 实证（classes35.dex :: LX/1Jji.run 与 LX/1JtJ）：
     * LX/1Jji.run() 将启动期收集到的 LX/1JtJ.LIZIZ (LinkedHashSet) 无上限全量写入 keva_repo_preload_names_array。
     * 在 beforeHookedMethod 中先置 LIZ=false，并有限次尝试 LIZJ AtomicInteger CAS(0,1)（防自旋死锁）；
     * 仅保留前 64 个早期打开的核心 repo，删除多余尾部项，并在 finally 立即释放锁。
     * 注：仅当抢锁失败（20 次 yield 后仍忙）时保守放行原方法，绝不自旋死锁。
     */
    private fun hookKevaPreloadNamesDumpCap(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val taskCls = XposedHelpers.findClassIfExists(OBF_415_KEVA_PRELOAD_DUMP_TASK, cl) ?: return false
            val holderCls = XposedHelpers.findClassIfExists(OBF_415_KEVA_PRELOAD_SYNC, cl) ?: return false
            val runMethod = XposedHelpers.findMethodExactIfExists(taskCls, "run") ?: return false
            if (runMethod.returnType != Void.TYPE) return false
            val flagField = XposedHelpers.findFieldIfExists(holderCls, "LIZ")?.takeIf {
                Modifier.isStatic(it.modifiers) && it.type == java.lang.Boolean.TYPE
            }?.apply { isAccessible = true } ?: return false
            val setField = XposedHelpers.findFieldIfExists(holderCls, "LIZIZ")?.takeIf {
                Modifier.isStatic(it.modifiers) && java.util.Set::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true } ?: return false
            val lockField = XposedHelpers.findFieldIfExists(holderCls, "LIZJ")?.takeIf {
                Modifier.isStatic(it.modifiers) && AtomicInteger::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true } ?: return false

            XposedBridge.hookMethod(runMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    runCatching {
                        flagField.setBoolean(null, false)
                        val lock = lockField.get(null) as? AtomicInteger ?: return@runCatching
                        var acquired = false
                        for (attempt in 0 until 20) {
                            if (lock.compareAndSet(0, 1)) {
                                acquired = true
                                break
                            }
                            Thread.yield()
                        }
                        if (!acquired) return@runCatching
                        try {
                            val set = setField.get(null) as? MutableSet<*> ?: return
                            if (set.size > MAX_KEVA_PRELOAD_NAMES_SIZE) {
                                val it = set.iterator()
                                var kept = 0
                                while (it.hasNext()) {
                                    it.next()
                                    if (kept >= MAX_KEVA_PRELOAD_NAMES_SIZE) {
                                        it.remove()
                                    } else {
                                        kept++
                                    }
                                }
                            }
                        } finally {
                            lock.set(0)
                        }
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * Round 6 审查重构（classes35.dex :: DStrategyPreloadVideoHelper.onDestroy）：
     * 全 53 DEX 实证 fix_dplayer_preload_memory_cache_leak 唯一消费点为 DStrategyPreloadVideoHelper.onDestroy()；
     * 绝不拦截全局高频 ABManager.getBooleanValue，改为精准 Hook DStrategyPreloadVideoHelper.onDestroy() (private final ()V)
     * afterHookedMethod：零热路径开销、幂等执行 i.evictAll() + 清 j/k 列表 + 置 m=null / l=false，开关关闭即时恢复。
     */
    private fun hookDPlayerPreloadCacheLeakFix(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val helperCls = XposedHelpers.findClassIfExists(DPLAYER_PRELOAD_HELPER_CLS, cl) ?: return false
            val onDestroyMethod = XposedHelpers.findMethodExactIfExists(helperCls, "onDestroy") ?: return false
            if (Modifier.isStatic(onDestroyMethod.modifiers) || onDestroyMethod.returnType != Void.TYPE) return false
            val fieldI = XposedHelpers.findFieldIfExists(helperCls, "i")?.takeIf {
                android.util.LruCache::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true } ?: return false
            val fieldJ = XposedHelpers.findFieldIfExists(helperCls, "j")?.takeIf {
                java.util.List::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true }
            val fieldK = XposedHelpers.findFieldIfExists(helperCls, "k")?.takeIf {
                java.util.List::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true }
            val fieldM = XposedHelpers.findFieldIfExists(helperCls, "m")?.apply { isAccessible = true }
            val fieldL = XposedHelpers.findFieldIfExists(helperCls, "l")?.takeIf {
                it.type == java.lang.Boolean.TYPE
            }?.apply { isAccessible = true }

            XposedBridge.hookMethod(onDestroyMethod, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null || !memOptEnabled) return
                    val self = param.thisObject ?: return
                    runCatching {
                        (fieldI.get(self) as? android.util.LruCache<*, *>)?.evictAll()
                        (fieldJ?.get(self) as? MutableList<*>)?.clear()
                        (fieldK?.get(self) as? MutableList<*>)?.clear()
                        fieldM?.set(self, null)
                        fieldL?.setBoolean(self, false)
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * Round 6 审查新增（classes.dex :: LX/00U6 + classes26.dex :: LX/10oC.LJII(Z)V）：
     * PinchVMLeakFix 全 53 DEX 唯一消费点在 X.10oC.LJII(boolean)（继承 X.10tH.LJII 解绑路径）。
     * 精准 Hook X.10oC.LJII(boolean) afterHookedMethod，零全局 ABManager 开销：
     * 仅在 memOptEnabled && X.00U6.LIZIZ == false 时调用 PinchViewModel.tG(x) 移除 LiveData Observer（含非空守卫）。
     */
    private fun hookPinchVMLeakFix(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val presenterCls = XposedHelpers.findClassIfExists(OBF_415_PINCH_PRESENTER, cl) ?: return false
            val ljiiMethod = XposedHelpers.findMethodExactIfExists(
                presenterCls,
                "LJII",
                java.lang.Boolean.TYPE
            ) ?: return false
            if (Modifier.isStatic(ljiiMethod.modifiers) || ljiiMethod.returnType != Void.TYPE) return false
            val vmCls = XposedHelpers.findClassIfExists(PINCH_VM_CLS, cl) ?: return false
            val observerCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.compat.nullable.Observer",
                cl
            ) ?: return false
            val removeMethod = XposedHelpers.findMethodExactIfExists(vmCls, "tG", observerCls) ?: return false
            val sField = XposedHelpers.findFieldIfExists(presenterCls, "s")?.apply { isAccessible = true } ?: return false
            val xField = XposedHelpers.findFieldIfExists(presenterCls, "x")?.apply { isAccessible = true } ?: return false
            val flagCls = XposedHelpers.findClassIfExists(OBF_415_PINCH_LEAK_FIX_FLAG, cl)
            val flagField = flagCls?.let {
                XposedHelpers.findFieldIfExists(it, "LIZIZ")?.takeIf { f ->
                    Modifier.isStatic(f.modifiers) && f.type == java.lang.Boolean.TYPE
                }?.apply { isAccessible = true }
            }

            XposedBridge.hookMethod(ljiiMethod, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    val self = param.thisObject ?: return
                    if (flagField != null && runCatching { flagField.getBoolean(null) }.getOrDefault(false)) {
                        return
                    }
                    runCatching {
                        val vm = sField.get(self) ?: return
                        if (!vmCls.isInstance(vm)) return
                        val observer = xField.get(self) ?: return
                        removeMethod.invoke(vm, observer)
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * 针对 HighThreadOptExperiment=2 启用的 X.1J8U.LIZIZ 固定 5 线程池（keepAlive=30s 但宿主未开启核心线程超时）：
     * 仅通过 findLoadedClass + Lazy.isInitialized() 惰性检查（绝不提前触发 <clinit> 或创建线程池），
     * 若已初始化则开启 allowCoreThreadTimeOut(true)，让冷启后空闲 30s 的 SP 读取线程自动回收栈内存。
     */
    internal fun allowHighThreadPoolCoreTimeoutIfInitialized(cl: ClassLoader): Boolean {
        if (!memOptEnabled || !isDouyin41501()) return false
        return runCatching {
            val loaded = runCatching {
                val flc = ClassLoader::class.java.getDeclaredMethod("findLoadedClass", String::class.java)
                    .apply { isAccessible = true }
                flc.invoke(cl, OBF_415_HIGH_THREAD_OPT) as? Class<*>
            }.getOrNull() ?: return false
            val lazyField = XposedHelpers.findFieldIfExists(loaded, "LIZIZ")?.takeIf {
                Modifier.isStatic(it.modifiers)
            }?.apply { isAccessible = true } ?: return false
            val lazyObj = lazyField.get(null) ?: return false
            val initialized = runCatching {
                XposedHelpers.callMethod(lazyObj, "isInitialized") as? Boolean
            }.getOrNull() ?: return false
            if (!initialized) return false
            val exec = runCatching {
                XposedHelpers.callMethod(lazyObj, "getValue") as? java.util.concurrent.ThreadPoolExecutor
            }.getOrNull() ?: return false
            if (exec.allowsCoreThreadTimeOut()) return false
            if (exec.getKeepAliveTime(java.util.concurrent.TimeUnit.MILLISECONDS) <= 0L) return false
            exec.allowCoreThreadTimeOut(true)
            highThreadPoolRef = WeakReference(exec)
            highThreadPoolTimeoutApplied.set(true)
            true
        }.getOrDefault(false)
    }

    private fun applyOrRestoreHighThreadPoolTimeout(enable: Boolean) {
        if (enable) {
            highThreadPoolRef?.get()?.let { exec ->
                if (!exec.allowsCoreThreadTimeOut() &&
                    exec.getKeepAliveTime(java.util.concurrent.TimeUnit.MILLISECONDS) > 0L
                ) {
                    runCatching {
                        exec.allowCoreThreadTimeOut(true)
                        highThreadPoolTimeoutApplied.set(true)
                    }
                }
            }
        } else if (highThreadPoolTimeoutApplied.compareAndSet(true, false)) {
            highThreadPoolRef?.get()?.let { exec ->
                if (exec.allowsCoreThreadTimeOut()) {
                    runCatching { exec.allowCoreThreadTimeOut(false) }
                }
            }
        }
    }

    /**
     * Round 7 实证（classes47.dex :: BDXWebViewPreloadTask.run + classes39.dex :: ALambdaS1749S0200000_43.invoke）：
     * BOOT_FINISH 主进程预创建 BDX WebView（依赖 bdx_web_cold_start_pre_create_switch）。
     * 直接精准 Hook BDXWebViewPreloadTask.run(Context) beforeHookedMethod，零全局 ABManager 开销：
     * 开关开启时跳过冷启预建，用户打开 H5/WebView 时宿主按需创建，100% 可逆无副作用。
     */
    private fun hookBdxWebViewPreloadDisable(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        return runCatching {
            val taskCls = XposedHelpers.findClassIfExists(BDX_WEBVIEW_PRELOAD_TASK_CLS, cl) ?: return false
            val runMethod = XposedHelpers.findMethodExactIfExists(
                taskCls,
                "run",
                android.content.Context::class.java
            ) ?: return false
            if (Modifier.isStatic(runMethod.modifiers) || runMethod.returnType != Void.TYPE) return false
            XposedBridge.hookMethod(runMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    param.result = null
                }
            })
            true
        }.getOrDefault(false)
    }

    /**
     * Round 7 实证（classes46.dex :: LX/1f4P 旧版 & LX/1f4Q 新版 AudioTrackPool）：
     * 队列仅存放已 pause()+flush() 的空闲 AudioTrack，取空时宿主按需新建，不伤播放链路。
     * 仅通过 findLoadedClass 检查已加载单例（零 <clinit> 副作用）；
     * 在 synchronized(inst) 内按宿主锁语义将超出 keepMax 的空闲轨出队到局部列表，释放锁后再异步调 LJI/LJIIIIZZ 释放。
     * 注意：LX/1f4Q.LJIIIZ(int) 对 <=0 直接 return，故 keepMax==0 时显式持锁出队并调 LJIIIIZZ 释放。
     * 返回提交释放的空闲 AudioTrack 数量。
     */
    internal fun trimAudioTrackPoolsSafely(cl: ClassLoader, keepMax: Int = 0): Int {
        if (!memOptEnabled || !isDouyin41501() || keepMax < 0) return 0
        val flc = runCatching {
            ClassLoader::class.java.getDeclaredMethod("findLoadedClass", String::class.java)
                .apply { isAccessible = true }
        }.getOrNull() ?: return 0

        fun drainPool(
            clsName: String,
            singletonFieldName: String,
            queueFieldName: String,
            releaseMethodName: String
        ): Int {
            val cls = runCatching { flc.invoke(cl, clsName) as? Class<*> }.getOrNull() ?: return 0
            val singletonField = XposedHelpers.findFieldIfExists(cls, singletonFieldName)?.takeIf {
                Modifier.isStatic(it.modifiers) && cls.isAssignableFrom(it.type)
            }?.apply { isAccessible = true } ?: return 0
            val inst = runCatching { singletonField.get(null) }.getOrNull() ?: return 0
            val queueField = XposedHelpers.findFieldIfExists(cls, queueFieldName)?.takeIf {
                !Modifier.isStatic(it.modifiers) && java.util.Queue::class.java.isAssignableFrom(it.type)
            }?.apply { isAccessible = true } ?: return 0
            val releaseMethod = XposedHelpers.findMethodExactIfExists(
                cls,
                releaseMethodName,
                android.media.AudioTrack::class.java
            )?.takeIf {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE
            } ?: return 0

            val toRelease = ArrayList<android.media.AudioTrack>()
            synchronized(inst) {
                val queue = runCatching { queueField.get(inst) as? java.util.Queue<*> }.getOrNull()
                    ?: return 0
                var size = queue.size
                while (size > keepMax && !queue.isEmpty()) {
                    // 先 peek 校验字段结构再 poll，防止反射不匹配时吞掉队列元素却未释放 AudioTrack
                    val head = queue.peek() ?: break
                    val trackField = XposedHelpers.findFieldIfExists(head.javaClass, "LIZ")?.takeIf {
                        !Modifier.isStatic(it.modifiers) &&
                            android.media.AudioTrack::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true } ?: break
                    val item = queue.poll() ?: break
                    size--
                    val track = runCatching { trackField.get(item) as? android.media.AudioTrack }.getOrNull()
                    if (track != null) {
                        toRelease.add(track)
                    }
                }
            }
            var released = 0
            for (track in toRelease) {
                runCatching {
                    releaseMethod.invoke(inst, track)
                    released++
                }
            }
            return released
        }

        var total = 0
        total += drainPool(OBF_415_AUDIO_TRACK_POOL_LEGACY, "LJIIIIZZ", "LJFF", "LJI")
        total += drainPool(OBF_415_AUDIO_TRACK_POOL_REFACTOR, "k", "b", "LJIIIIZZ")
        return total
    }

    /**
     * 搜索视频预渲染池上限收敛（LY/AObjectS307S0000000.invoke$12 实证默认 3，下限 2）：
     * 仅在 ABManager.getIntValue("search_video_pre_render_pool_size") 返回 >2 时收敛为 2，绝不放大 <=2 的值。
     */
    private fun hookSearchVideoPreRenderPoolCap(cl: ClassLoader): Boolean {
        return runCatching {
            val abCls = XposedHelpers.findClassIfExists(AB_MANAGER_CLS, cl) ?: return false
            val m = XposedHelpers.findMethodExactIfExists(
                abCls,
                "getIntValue",
                java.lang.Boolean.TYPE,
                String::class.java,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE
            ) ?: return false
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!memOptEnabled) return
                    val key = param.args?.getOrNull(1) as? String ?: return
                    if (key != "search_video_pre_render_pool_size") return
                    val cur = param.result as? Int ?: return
                    if (cur > MAX_SEARCH_PRE_RENDER_POOL_SIZE) {
                        param.result = MAX_SEARCH_PRE_RENDER_POOL_SIZE
                    }
                }
            })
            true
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
