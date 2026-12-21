package com.dyclean.searchmid.hook

import android.view.View
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 抖音全域 AI 引擎与界面 AI 入口彻底清零器（AiKiller v3.1.0）：
 * 统一受「禁端智能 AI 与重型预载（disablePitayaAndHeavyPreload）」开关控制。
 * 热路径采用 @Volatile 快路 + 反射 Method 句柄缓存（带哨兵零异常）。
 */
object AiKillerEngine {
    private val installed = AtomicBoolean(false)
    private val lastUiBlockLogAt = AtomicLong(0L)
    private val commentAiTabLoggedOnce = AtomicBoolean(false)

    @Volatile
    private var aiKillerEnabled: Boolean = true

    private val NO_METHOD = Any()
    private val rootViewMethodCache = ConcurrentHashMap<Class<*>, Any>()

    private val AI_COLD_TASKS = listOf(
        "com.ss.android.legoimpl.FlowerInitTask",
        "com.ss.android.ugc.aweme.legoImp.task.CommunitySmartClientInitTask"
    )

    private const val SMART_LLM_SERVICE = "com.ss.android.ugc.aweme.ml.llm.service.SmartClientLLMServiceImpl"
    private const val LANG_RES_DOWNLOAD = "com.ss.android.ugc.aweme.ml.llm.download.LangResourceDownloadSpi"
    private const val SMART_BYTENN_SERVICE = "com.ss.android.ugc.aweme.ml.bytenn.SmartByteNNServiceImpl"
    private const val BYTENN_LLM_LOADER = "com.ugc.android.clientai.lang.forward.bytenn.ByteNNLLMLoader"
    private const val APP_SMART_INIT = "com.ss.android.ugc.aweme.ml.infra.AppSmartServiceInitializeImpl"
    private const val LAUNCH_ML_INIT = "com.ss.android.ugc.aweme.ml.infra.init.LaunchInitTaskImpl"
    private const val CLIENT_AI_PLUGIN = "com.ss.android.ugc.aweme.ml.infra.ClientAiPluginServiceImpl"
    private const val SMART_HAR_SERVICE = "com.ss.android.ugc.aweme.ml.impl.har.SmartHARServiceImpl"
    private const val SMART_OHR_SERVICE = "com.ss.android.ugc.aweme.ml.impl.ohr.SmartOHRServiceImpl"

    private const val AWEME_CLASS = "com.ss.android.ugc.aweme.feed.model.Aweme"
    private const val COMMENT_AI_TAB_STRUCT = "com.ss.ugc.aweme.FeedCommentPanelAiTabStruct"
    private const val SEARCH_AI_FAB_PRESENTER =
        "com.ss.android.ugc.aweme.search.component.ui.presenter.SearchAiFloatingInputButtonPresenter"
    private const val LPP_ASK_AI_FACTORY =
        "com.ss.android.ugc.aweme.feed.long_press_panel.modules.business.search.LPPAskAIEntranceModuleFactory"
    private const val FLOWER_ENTRY_SERVICE =
        "com.ss.android.ugc.aweme.search.ai.specificbiz.service.FlowerAssistantEntryService"

    fun install(cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        HostRuntime.addConfigListener { cfg ->
            aiKillerEnabled = cfg.leakGuardEnabled && cfg.disablePitayaAndHeavyPreload
        }

        var engineHooks = 0
        var uiHooks = 0

        // ---------- 一、底层 AI / LLM / ByteNN 引擎拦截 ----------
        AI_COLD_TASKS.forEach { clsName ->
            if (hookMethodsSafe(cl, clsName, listOf("run"), "AI冷启任务")) engineHooks++
        }
        if (hookMethodsSafe(cl, APP_SMART_INIT, listOf("tryInit"), "ClientAI总启")) engineHooks++
        if (hookMethodsSafe(cl, LAUNCH_ML_INIT, listOf("LIZ", "LIZJ"), "ML冷启")) engineHooks++
        if (hookMethodsSafe(cl, CLIENT_AI_PLUGIN, listOf("LIZJ", "LIZLLL", "LJII", "LJIIIIZZ"), "ClientAI插件")) engineHooks++
        if (hookMethodsSafe(
                cl,
                SMART_LLM_SERVICE,
                listOf("enable", "generate", "dolmForward", "dolmPrepareEngine", "LJJIII", "LJJJJ"),
                "端侧LLM"
            )
        ) engineHooks++
        if (hookMethodsSafe(
                cl,
                LANG_RES_DOWNLOAD,
                listOf("LIZ", "LIZIZ", "LIZJ", "LJFF", "LJII", "LJIIJ"),
                "LLM权重下载"
            )
        ) engineHooks++
        if (hookMethodsSafe(cl, SMART_BYTENN_SERVICE, listOf("LIZLLL"), "ByteNN引擎")) engineHooks++
        if (hookMethodsSafe(
                cl,
                BYTENN_LLM_LOADER,
                listOf("LJI", "LJII", "LJIIIIZZ", "LJIIIZ", "LJIILIIL"),
                "ByteNN-LLM加载器"
            )
        ) engineHooks++
        if (hookMethodsSafe(
                cl,
                SMART_HAR_SERVICE,
                listOf("LIZ", "LIZLLL", "LJII", "LJIILL", "LJIIZILJ", "LJIJ"),
                "姿态识别AI"
            )
        ) engineHooks++
        if (hookMethodsSafe(
                cl,
                SMART_OHR_SERVICE,
                listOf("LJIILIIL", "LJIILL"),
                "单手手势AI",
                logHit = false
            )
        ) engineHooks++

        // ---------- 二、界面各角落 AI 入口安全隐藏（绝不触碰评论区根容器 View） ----------
        if (hookAwemeCommentAiTabNull(cl)) uiHooks++
        if (hookSearchAiFabHide(cl)) uiHooks++
        if (hookMethodsSafe(cl, LPP_ASK_AI_FACTORY, listOf("LIZLLL"), "长按面板问AI", logHit = false)) uiHooks++
        if (hookMethodsSafe(cl, FLOWER_ENTRY_SERVICE, listOf("LIZ", "LIZJ", "LIZIZ", "LJ"), "全局AI助手入口", logHit = false)) uiHooks++

        HostRuntime.log(
            LogLevel.INFO,
            "PERF",
            "全域 AI 清零引擎（AiKiller v3.1）已挂载",
            "底层 AI/LLM/ByteNN 引擎 $engineHooks 项 · 评论/搜索/长按 UI 入口 $uiHooks 项"
        )
    }

    /**
     * 评论区「✨ AI」Tab 数据源头归零：热路径仅读 @Volatile + 一次性打点，消除高频时钟开销。
     */
    private fun hookAwemeCommentAiTabNull(cl: ClassLoader): Boolean {
        return runCatching {
            val awemeCls = XposedHelpers.findClassIfExists(AWEME_CLASS, cl) ?: return false
            var count = 0
            awemeCls.declaredMethods.forEach { m ->
                if (m.returnType.name == COMMENT_AI_TAB_STRUCT) {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!aiKillerEnabled) return
                            param.result = null
                            if (commentAiTabLoggedOnce.compareAndSet(false, true)) {
                                HostRuntime.recordPerfTaskBlocked("[AI界面隐藏] 评论区 AI Tab 数据已清零")
                            }
                        }
                    })
                    count++
                }
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun hookSearchAiFabHide(cl: ClassLoader): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(SEARCH_AI_FAB_PRESENTER, cl) ?: return false
            val hooks = XposedBridge.hookAllMethods(cls, "onBind", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!aiKillerEnabled) return
                    hidePresenterRootView(param.thisObject)
                    param.result = null
                    logUiBlockedThrottled("搜索页「AI继续追问」悬浮按钮已隐藏")
                }
            })
            hooks.isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * 按类缓存 getView / getRootView 反射句柄（未找到存 NO_METHOD 哨兵，零异常抛掷兜底）。
     */
    private fun hidePresenterRootView(target: Any?) {
        if (target == null) return
        val cls = target.javaClass
        val cached = rootViewMethodCache[cls]
        val method: Method? = when {
            cached === NO_METHOD -> null
            cached is Method -> cached
            else -> {
                val found = XposedHelpers.findMethodExactIfExists(cls, "getView")
                    ?: XposedHelpers.findMethodExactIfExists(cls, "getRootView")
                rootViewMethodCache[cls] = found ?: NO_METHOD
                found
            }
        }
        if (method != null) {
            runCatching {
                val view = method.invoke(target) as? View
                if (view != null) {
                    view.visibility = View.GONE
                }
            }
        }
    }

    private fun hookMethodsSafe(
        cl: ClassLoader,
        clsName: String,
        methods: List<String>,
        label: String,
        logHit: Boolean = true
    ): Boolean {
        return runCatching {
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return false
            val simple = cls.simpleName
            var count = 0
            methods.forEach { methodName ->
                val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!aiKillerEnabled) return
                        applySafeDefaultReturn(param)
                        if (logHit) {
                            HostRuntime.recordPerfTaskBlocked("[$label] $simple.$methodName")
                        }
                    }
                })
                count += hooks.size
            }
            count > 0
        }.getOrDefault(false)
    }

    private fun logUiBlockedThrottled(detail: String) {
        val now = System.currentTimeMillis()
        val prev = lastUiBlockLogAt.get()
        if (now - prev >= 15_000L && lastUiBlockLogAt.compareAndSet(prev, now)) {
            HostRuntime.recordPerfTaskBlocked("[AI界面隐藏] $detail")
        }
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
