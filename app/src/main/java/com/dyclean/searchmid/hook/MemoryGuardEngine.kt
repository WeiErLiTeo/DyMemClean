package com.dyclean.searchmid.hook

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.MessageQueue
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ImageView
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 抖音防套娃内存护卫引擎（LeakGuard v2.1.0）：
 * 1. 三层预热拦截：外层 Lego Task + 中层 Preload/JSC/Bullet/BootTrigger 服务 + 内层 initMiniApp 启动源白名单过滤
 * 2. 搜索/详情套娃页栈自动裁剪（严格白名单保护核心与前台 Activity）
 * 3. 7 大静态 GC Root 泄漏孤岛主动断链（页面销毁 + 高压放水双触发）
 * 4. 官方 DPF 全通道内存放水大闸 + Scudo/jemalloc 物理页 Purge（防重入 + 冷却锁 + 主线程安全）
 */
object MemoryGuardEngine {
    private const val DOUYIN_41_5_0_VER_CODE = 410501L

    // ------------------------------------------------------------------
    // 未混淆通用类名（跨版本安全）
    // ------------------------------------------------------------------
    private const val FRESCO_CLASS = "com.facebook.drawee.backends.pipeline.Fresco"
    private const val NITA_CLASS = "com.bytedance.nita.Nita"
    private const val NITA_MEMORY_MANAGER_CLASS = "com.bytedance.nita.memory.MemoryManager"
    private const val LYNX_ENV_CLASS = "com.lynx.tasm.LynxEnv"
    private const val LIGHTEN_CLASS = "com.bytedance.lighten.core.Lighten"
    private const val KEVA_IMPL_CLASS = "com.bytedance.keva.KevaImpl"
    private const val TRIM_MEMORY_UTILS_CLASS = "com.ss.android.ugc.aweme.utils.TrimMemoryUtils"
    private const val FOREST_COMPANION_CLASS = "com.bytedance.forest.Forest\$Companion"
    private const val EMOJI_SERVICE_IMPL_CLASS = "com.ss.android.ugc.aweme.emoji.service.EmojiServiceImpl"
    private const val TT_VIDEO_ENGINE_CLASS = "com.ss.ttvideoengine.TTVideoEngine"

    // 预热与保活拦截（真实实现类 + 兼容壳）
    private const val BDP_PRELOAD_SERVICE = "com.minigame.merge.miniapp.preload.BdpHostPreloadAppServiceImpl"
    private const val HOST_PRELOAD_MINIAPP_IMPL = "com.ss.android.ugc.aweme.minigame_impl.merge.dependImpl.HostPreloadMiniAppImpl"
    private const val MINIGAME_PRELOAD_DEGRADE = "com.ss.android.ugc.aweme.power.degrade.MiniGamePreloadDegrade"
    private const val HOST_MINIGAME_PRELOAD_SERVICE = "com.ss.android.ugc.aweme.miniapp_impl.bdp.service.preload.HostMiniGamePreloadService"
    private const val MINIAPP_SERVICE_IMPL = "com.ss.android.ugc.aweme.miniapp.MiniAppService"
    private const val MINIAPP_DEFAULT_WRAPPER = "com.ss.android.ugc.aweme.miniapp_impl.MiniAppServiceDefaultImplWrapper"
    private const val MAIN_INNER_IPC_PROVIDER_IMPL = "com.tt.miniapp.process.bdpipc.host.MainInnerIpcProviderImpl"
    private const val BULLET_SERVICE_CLASS = "com.ss.android.ugc.aweme.bullet.impl.BulletService"

    // 页面生命周期与泄漏监控（真实全限定类名）
    private const val BD_WEB_AUTH_ACTIVITY_1 = "com.bytedance.sdk.account.bdopen.impl.BaseBDWebAuthorizeActivity"
    private const val BD_WEB_AUTH_ACTIVITY_2 = "tt.com.bytedance.sdk.account.bdopen.impl.BaseBDWebAuthorizeActivity"
    private const val SEARCH_RESULT_ACTIVITY = "com.ss.android.ugc.aweme.search.activity.SearchResultActivity"
    private const val SEARCH_MIDDLE_ACTIVITY = "com.ss.android.ugc.aweme.search.activity.SearchMiddleActivity"
    private const val ULTRA_DETAIL_ACTIVITY = "com.ss.android.ugc.aweme.detail.ultra.ui.UltraDetailActivity"
    private const val ULTRA_DETAIL_FEED_FRAGMENT = "com.ss.android.ugc.aweme.detail.ultra.ui.UltraDetailFeedFragment"
    private const val DETAIL_ACTIVITY = "com.ss.android.ugc.aweme.detail.ui.DetailActivity"
    private const val DETAIL_FRAGMENT = "com.ss.android.ugc.aweme.detail.ui.DetailFragment"
    private const val FLOW_PAGE_ACTIVITY = "com.bytedance.ies.ugc.aweme.photos.detail.flow.page.FlowPageActivity"
    private const val USER_PROFILE_ACTIVITY = "com.ss.android.ugc.aweme.profile.ui.UserProfileActivity"
    private const val CHAT_ROOM_ACTIVITY = "com.ss.android.ugc.aweme.im.business.chat.root.ChatRoomActivity"
    private const val ANNIEX_HOST_ACTIVITY = "com.bytedance.android.anniex.container.AnnieXHostActivity"
    private const val EC_SEARCH_ENTER_VM = "com.ss.android.ugc.aweme.discover.viewmodel.ECSearchEnterViewModel"
    private const val LIFE_SERVICE_IM_PROXY = "com.ss.android.ugc.aweme.life_service.im.LifeServiceImProxy"

    // ------------------------------------------------------------------
    // 41.5.0 (410501) 实锤混淆类名（必须先校验 isDouyin41501() 与字段/方法类型）
    // ------------------------------------------------------------------
    private const val OBF_415_PRELOAD_MINIAPP_JSB = "X.1LnF"
    private const val OBF_415_BULLET_IDLE_PRELOAD = "X.0Pno"
    private const val OBF_415_LIGHTEN_POOL_HOLDER = "X.1LCI"
    private const val OBF_415_LIGHTEN_POOL = "X.1LCH"
    private const val OBF_415_EMOJI_POOL = "X.1LCM"
    private const val OBF_415_COMMENT_PAGE_HELPER = "X.0aFs"
    private const val OBF_415_SEARCH_SUG_BANNER = "X.0cfB"
    private const val OBF_415_BD_AUTH_WEBVIEW_1 = "X.0xcL"
    private const val OBF_415_BD_AUTH_WEBVIEW_2 = "X.0xcJ"
    private const val OBF_415_EC_ANCHOR_FRAG = "X.0uYy"
    private const val OBF_415_SEARCH_BULLET_POOL = "X.0d7O"
    private const val OBF_415_MUSIC_BULLET_CARD = "X.1c4Y"

    private val PRELOAD_TASK_CLASSES = listOf(
        "com.ss.android.ugc.aweme.legoImp.task.MiniAppPreloadProcessTask",
        "com.ss.android.ugc.aweme.legoImp.task.MiniAppScenePreloadProcessTask",
        "com.ss.android.ugc.aweme.legoImp.task.MiniAppCloudPreloadTask",
        "com.ss.android.ugc.aweme.legoImp.task.MiniGameScenePreloadProcessTask",
        "com.ss.android.ugc.aweme.legoImp.task.PreloadMiniAppPluginTask",
        "com.ss.android.ugc.aweme.legoImp.task.BDXWebViewPreloadTask",
        "com.ss.android.ugc.aweme.legoImp.task.ttwebview.TTWebWarmUpTask",
        "com.ss.android.ugc.aweme.legoImp.task.TTWebViewInitTask\$PreInitTask",
        "com.ss.android.ugc.aweme.legoImp.task.TTWebViewInitTask\$TTWebViewLegoTask",
        "com.ss.android.ugc.aweme.legoImp.task.WebViewAsyncInitTask",
        "com.ss.android.ugc.aweme.ttwebview.BrowserAsyncInitManager\$BootFinishTrigger",
        "com.ss.android.legoimpl.BulletPreloadTask"
    )

    private val EXACT_NESTED_CLASSES = setOf(
        ULTRA_DETAIL_ACTIVITY,
        DETAIL_ACTIVITY,
        ANNIEX_HOST_ACTIVITY,
        "com.bytedance.ies.ugc.aweme.photos.detail.flow.page.FlowPageActivity"
    )

    private val STRIP_ELIGIBLE_DESTROY_CLASSES = setOf(
        ULTRA_DETAIL_ACTIVITY,
        DETAIL_ACTIVITY,
        CHAT_ROOM_ACTIVITY,
        ANNIEX_HOST_ACTIVITY,
        SEARCH_RESULT_ACTIVITY,
        SEARCH_MIDDLE_ACTIVITY,
        FLOW_PAGE_ACTIVITY,
        USER_PROFILE_ACTIVITY
    )

    private val PAGE_RETURN_TRIGGER_CLASSES = setOf(
        SEARCH_RESULT_ACTIVITY,
        SEARCH_MIDDLE_ACTIVITY,
        ULTRA_DETAIL_ACTIVITY,
        DETAIL_ACTIVITY,
        USER_PROFILE_ACTIVITY,
        FLOW_PAGE_ACTIVITY
    )

    // 全量 144 个 Yue.* (com.yuexin.panel) 静态 UI/集合持有类（通过 findLoadedClass 零 <clinit> 风险扫描）
    private val YUE_ALL_STATIC_HOLDER_CLASSES = arrayOf(
        "Yue.\u06e5\u06df\u06e0\u06df\u06e3", "Yue.\u06e5\u06df\u06e0\u06e4\u06e3", "Yue.\u06e5\u06df\u06e0\u06e5\u06e0", "Yue.\u06e5\u06df\u06e1\u06df\u06df",
        "Yue.\u06e5\u06df\u06e1\u06e1", "Yue.\u06e5\u06df\u06e1\u06e4\u06e0", "Yue.\u06e5\u06df\u06e1\u06e5\u06df", "Yue.\u06e5\u06df\u06e1\u06e8\u06e5\$\u06e5\u06df",
        "Yue.\u06e5\u06df\u06e2\u06df\u06e4", "Yue.\u06e5\u06df\u06e2\u06e0\u06e4\$\u06e5\u06df\u06df\u06df\u06e5", "Yue.\u06e5\u06df\u06e2\u06e1\u06e3", "Yue.\u06e5\u06df\u06e2\u06e1\u06e8",
        "Yue.\u06e5\u06df\u06e2\u06e7\u06e8", "Yue.\u06e5\u06df\u06e3\u06df", "Yue.\u06e5\u06df\u06e3\u06e0\u06e0", "Yue.\u06e5\u06df\u06e4\u06e1\u06e1",
        "Yue.\u06e5\u06df\u06e4\u06e2\u06e2", "Yue.\u06e5\u06df\u06e4\u06e5\u06df", "Yue.\u06e5\u06df\u06e5\u06e3\u06e4", "Yue.\u06e5\u06df\u06e5\u06e7\u06e6",
        "Yue.\u06e5\u06df\u06e6\u06e0\u06df", "Yue.\u06e5\u06df\u06e6\u06e3", "Yue.\u06e5\u06df\u06e6\u06e7\u06e1", "Yue.\u06e5\u06df\u06e6\u06e7\u06e4",
        "Yue.\u06e5\u06df\u06e8\u06df\u06e3", "Yue.\u06e5\u06df\u06e8\u06e1\u06e7", "Yue.\u06e5\u06df\u06e8\u06e3\u06e5", "Yue.\u06e5\u06df\u06e8\u06e4\u06e2\$\u06e5\u06df\u06df\u06df\u06e0",
        "Yue.\u06e5\u06df\u06e8\u06e4\u06e2\$\u06e5\u06df\u06df\u06df\u06e2", "Yue.\u06e5\u06df\u06e8\u06e6\u06e1", "Yue.\u06e5\u06df\u06e8\u06e8\u06e2", "Yue.\u06e5\u06e0\u06df\u06e8\u06e3",
        "Yue.\u06e5\u06e0\u06e0\u06e1\u06e6", "Yue.\u06e5\u06e0\u06e0\u06e3\u06e4", "Yue.\u06e5\u06e0\u06e0\u06e3\u06e7", "Yue.\u06e5\u06e0\u06e0\u06e3\u06e8",
        "Yue.\u06e5\u06e0\u06e0\u06e6\u06e5", "Yue.\u06e5\u06e0\u06e1\u06e4\u06e2", "Yue.\u06e5\u06e0\u06e1\u06e6\u06df", "Yue.\u06e5\u06e0\u06e1\u06e6\u06e1",
        "Yue.\u06e5\u06e0\u06e1\u06e6\u06e3", "Yue.\u06e5\u06e0\u06e2\u06e3\u06e1\$\u06e5\u06df\u06df\u06df\u06e2", "Yue.\u06e5\u06e0\u06e2\u06e6\u06e3", "Yue.\u06e5\u06e0\u06e2\u06e7\u06e7",
        "Yue.\u06e5\u06e0\u06e4\u06e2\u06e1", "Yue.\u06e5\u06e0\u06e4\u06e7\u06e7", "Yue.\u06e5\u06e0\u06e5\u06df\u06e1", "Yue.\u06e5\u06e0\u06e5\u06df\u06e7",
        "Yue.\u06e5\u06e0\u06e6\u06df\u06e8", "Yue.\u06e5\u06e0\u06e6\u06e3\u06e1", "Yue.\u06e5\u06e0\u06e6\u06e3\u06e5", "Yue.\u06e5\u06e0\u06e7\u06df\u06e6",
        "Yue.\u06e5\u06e0\u06e7\u06e0\u06e0", "Yue.\u06e5\u06e0\u06e7\u06e3", "Yue.\u06e5\u06e0\u06e7\u06e6\u06e6", "Yue.\u06e5\u06e0\u06e8\u06e1\u06e0",
        "Yue.\u06e5\u06e0\u06e8\u06e6\u06e3", "Yue.\u06e5\u06e0\u06e8\u06e8\u06e5", "Yue.\u06e5\u06e1\u06df\u06e6\u06e0", "Yue.\u06e5\u06e1\u06df\u06e6\u06e7",
        "Yue.\u06e5\u06e1\u06e0", "Yue.\u06e5\u06e1\u06e0\u06e1\u06e1", "Yue.\u06e5\u06e1\u06e0\u06e5\u06e3", "Yue.\u06e5\u06e1\u06e2\u06e2\u06e4",
        "Yue.\u06e5\u06e1\u06e2\u06e3\u06e5", "Yue.\u06e5\u06e1\u06e3\u06e0\u06e0", "Yue.\u06e5\u06e1\u06e3\u06e1\u06e5", "Yue.\u06e5\u06e1\u06e4\u06df",
        "Yue.\u06e5\u06e1\u06e4\u06e2\u06df", "Yue.\u06e5\u06e1\u06e4\u06e3\u06e6", "Yue.\u06e5\u06e1\u06e4\u06e4\u06e7", "Yue.\u06e5\u06e1\u06e4\u06e5\u06e1",
        "Yue.\u06e5\u06e1\u06e4\u06e6\u06df", "Yue.\u06e5\u06e1\u06e5\u06e1\u06e0", "Yue.\u06e5\u06e1\u06e5\u06e7\u06df", "Yue.\u06e5\u06e1\u06e5\u06e7\u06e3\$\u06e5\u06df",
        "Yue.\u06e5\u06e1\u06e6\u06e5\u06e2", "Yue.\u06e5\u06e1\u06e6\u06e6\u06e4", "Yue.\u06e5\u06e1\u06e7\u06e5\u06e1", "Yue.\u06e5\u06e1\u06e8\u06df\u06df",
        "Yue.\u06e5\u06e1\u06e8\u06e2\$\u06e5", "Yue.\u06e5\u06e1\u06e8\u06e3\u06e7", "Yue.\u06e5\u06e1\u06e8\u06e5\u06e6", "Yue.\u06e5\u06e1\u06e8\u06e8\u06e7",
        "Yue.\u06e5\u06e2\u06df\u06e2\u06e6", "Yue.\u06e5\u06e2\u06e0\u06e1\u06e8", "Yue.\u06e5\u06e2\u06e0\u06e2\u06e0", "Yue.\u06e5\u06e2\u06e0\u06e2\u06e1",
        "Yue.\u06e5\u06e2\u06e1\u06e0\u06e4", "Yue.\u06e5\u06e2\u06e3\u06e6\u06e6", "Yue.\u06e5\u06e2\u06e4\u06e1\u06e0", "Yue.\u06e5\u06e2\u06e5\u06e4\u06e3",
        "Yue.\u06e5\u06e2\u06e6\u06e1\u06df", "Yue.\u06e5\u06e2\u06e6\u06e2\u06e5", "Yue.\u06e5\u06e2\u06e6\u06e6\u06e5", "Yue.\u06e5\u06e2\u06e7\u06e0\u06e5",
        "Yue.\u06e5\u06e3\u06df\u06e2\u06df", "Yue.\u06e5\u06e3\u06df\u06e2\u06e0\$\u06e5\u06df\u06df\$\u06e5\u06df\$\u06e5\$\u06e5", "Yue.\u06e5\u06e3\u06df\u06e3\u06e7", "Yue.\u06e5\u06e3\u06df\u06e4\u06df",
        "Yue.\u06e5\u06e3\u06df\u06e5\u06e8", "Yue.\u06e5\u06e3\u06df\u06e6\u06df", "Yue.\u06e5\u06e3\u06e0\u06e2\u06df", "Yue.\u06e5\u06e3\u06e0\u06e8\u06df",
        "Yue.\u06e5\u06e3\u06e0\u06e8\u06e2", "Yue.\u06e5\u06e3\u06e1\u06e2\u06e2", "Yue.\u06e5\u06e3\u06e2\u06e0\u06df", "Yue.\u06e5\u06e3\u06e2\u06e5\u06df\$\u06e5\u06df\u06df\u06df\u06e1",
        "Yue.\u06e5\u06e3\u06e4\u06df\u06e8", "Yue.\u06e5\u06e3\u06e4\u06e0\u06e1", "Yue.\u06e5\u06e3\u06e4\u06e2\u06e6", "Yue.\u06e5\u06e3\u06e4\u06e6\u06e7",
        "Yue.\u06e5\u06e3\u06e5\u06e8\u06df", "Yue.\u06e5\u06e3\u06e6\u06e8", "Yue.\u06e5\u06e3\u06e6\u06e8\u06df", "Yue.\u06e5\u06e3\u06e7\u06e1\u06e8",
        "Yue.\u06e5\u06e3\u06e7\u06e8\u06e3", "Yue.\u06e5\u06e4\u06df\u06e6\u06e1", "Yue.\u06e5\u06e4\u06df\u06e7\u06df\$\u06e5\u06df", "Yue.\u06e5\u06e4\u06e0\u06e7\u06e6",
        "Yue.\u06e5\u06e4\u06e0\u06e8\u06e4", "Yue.\u06e5\u06e4\u06e1\u06e4", "Yue.\u06e5\u06e4\u06e1\u06e6\u06df", "Yue.\u06e5\u06e4\u06e1\u06e6\u06e5",
        "Yue.\u06e5\u06e4\u06e2\u06e0\u06e2\$\u06e5\u06df\u06df\u06df", "Yue.\u06e5\u06e4\u06e2\u06e0\u06e2\$\u06e5\u06df\u06df\u06df\u06e0\$\u06e5\u06df\u06df\u06df\u06e1\$\u06e5\u06df", "Yue.\u06e5\u06e4\u06e2\u06e1\u06e2\$\u06e5\u06df", "Yue.\u06e5\u06e4\u06e3\u06e2\u06e8",
        "Yue.\u06e5\u06e4\u06e3\u06e3\u06e4", "Yue.\u06e5\u06e4\u06e3\u06e4", "Yue.\u06e5\u06e4\u06e3\u06e5\u06df", "Yue.\u06e5\u06e4\u06e4",
        "Yue.\u06e5\u06e4\u06e4\u06e1\u06e3", "Yue.\u06e5\u06e4\u06e4\u06e1\u06e4", "Yue.\u06e5\u06e4\u06e4\u06e8\u06e2", "Yue.\u06e5\u06e4\u06e4\u06e8\u06e7\$\u06e5\u06df\u06df\u06e0\u06e7",
        "Yue.\u06e5\u06e4\u06e5\u06e7\u06e3", "Yue.\u06e5\u06e4\u06e5\u06e7\u06e5", "Yue.\u06e5\u06e4\u06e7\u06e4\u06e3", "Yue.\u06e5\u06e4\u06e7\u06e4\u06e4",
        "Yue.\u06e5\u06e4\u06e7\u06e4\u06e5", "Yue.\u06e5\u06e4\u06e7\u06e4\u06e6", "Yue.\u06e5\u06e4\u06e7\u06e4\u06e7", "Yue.\u06e5\u06e4\u06e7\u06e5\u06e0",
        // 新增 44 个静态单例持有类（合计 188 类，穿透 Kotlin/Java 单例实例内嵌 Map/View）
        "Yue.\u06e5\u06df\u06e0\u06e8\u06e6", "Yue.\u06e5\u06df\u06e2\u06e1\u06e7", "Yue.\u06e5\u06df\u06e3\u06df\u06e0", "Yue.\u06e5\u06df\u06e6\u06df\u06e1",
        "Yue.\u06e5\u06df\u06e6\u06e2\u06e4", "Yue.\u06e5\u06df\u06e6\u06e4\u06e2\$\u06e5\u06df\u06df", "Yue.\u06e5\u06df\u06e7\u06e4\u06e1", "Yue.\u06e5\u06e0\u06e5\u06e4\u06df",
        "Yue.\u06e5\u06e0\u06e8\u06e7\u06e8", "Yue.\u06e5\u06e1\u06e1\u06e2\u06e4", "Yue.\u06e5\u06e1\u06e1\u06e6\u06e8", "Yue.\u06e5\u06e1\u06e1\u06e6\u06e8\$\u06e5\u06df\u06df",
        "Yue.\u06e5\u06e1\u06e3\u06e0\u06e2", "Yue.\u06e5\u06e1\u06e4\u06e3\u06e0", "Yue.\u06e5\u06e1\u06e4\u06e5\u06e6", "Yue.\u06e5\u06e1\u06e8\u06e5\u06e4",
        "Yue.\u06e5\u06e2", "Yue.\u06e5\u06e2\u06df\u06df\u06e3", "Yue.\u06e5\u06e2\u06df\u06e0\u06e3", "Yue.\u06e5\u06e2\u06df\u06e8\u06e4",
        "Yue.\u06e5\u06e2\u06e5\u06df\u06e8", "Yue.\u06e5\u06e2\u06e5\u06e5\u06e1", "Yue.\u06e5\u06e2\u06e5\u06e5\u06e2", "Yue.\u06e5\u06e2\u06e7\u06e0\u06e8",
        "Yue.\u06e5\u06e2\u06e7\u06e1\u06e5", "Yue.\u06e5\u06e2\u06e8\u06e2\u06e3", "Yue.\u06e5\u06e3\u06e0\u06e6\u06e1", "Yue.\u06e5\u06e3\u06e2\u06e5\u06df\$\u06e5\u06df\u06df\u06df\u06e0",
        "Yue.\u06e5\u06e3\u06e2\u06e5\u06e2", "Yue.\u06e5\u06e3\u06e2\u06e8\u06e2", "Yue.\u06e5\u06e3\u06e3\u06e1\u06e2", "Yue.\u06e5\u06e3\u06e4\u06e5\u06e8",
        "Yue.\u06e5\u06e3\u06e5\u06e4\u06df", "Yue.\u06e5\u06e3\u06e5\u06e4\u06e2", "Yue.\u06e5\u06e3\u06e7\u06e1\u06e0", "Yue.\u06e5\u06e3\u06e7\u06e6\u06e6",
        "Yue.\u06e5\u06e4\u06df\u06e4\u06e8", "Yue.\u06e5\u06e4\u06df\u06e8\u06df", "Yue.\u06e5\u06e4\u06e1\u06e2\u06e1", "Yue.\u06e5\u06e4\u06e1\u06e8\u06e6",
        "Yue.\u06e5\u06e4\u06e2\u06e3", "Yue.\u06e5\u06e4\u06e3\u06e7\u06e1", "Yue.\u06e5\u06e4\u06e5\u06df\u06e4\$\u06e5\u06df", "Yue.\u06e5\u06e4\u06e5\u06e6\u06e8"
    )
    private val yueStaticFieldsCache = ConcurrentHashMap<String, List<Field>>()
    private val yueInstanceFieldsCache = ConcurrentHashMap<String, List<Field>>()
    @Volatile private var findLoadedClassMethod: Method? = null
    private val findLoadedClassResolved = AtomicBoolean(false)
    private const val OBF_415_LIVEDATA_HOLDER = "X.0aEN"
    private const val YUE_KEEP_DETACHED_CAP = 4

    private const val SEARCH_ACTIVITY_PREFIX = "com.ss.android.ugc.aweme.search.activity.Search"

    private const val WARN_COOLDOWN_MS = 45_000L
    private const val CRITICAL_COOLDOWN_MS = 45_000L
    private const val MANUAL_TRIM_COOLDOWN_MS = 3_000L
    private const val BG_TRIM_COOLDOWN_MS = 20_000L
    private const val PAGE_RETURN_TRIM_COOLDOWN_MS = 6_000L
    private const val NATIVE_SENTINEL_INTERVAL_MS = 12_000L
    private const val NATIVE_SOFT_THRESHOLD_MB = 180L
    private const val NATIVE_HIGH_THRESHOLD_MB = 240L
    private const val NATIVE_SOFT_COOLDOWN_MS = 25_000L
    private const val NATIVE_HIGH_COOLDOWN_MS = 35_000L
    private const val FG_PSEUDO_BG_FIRST_DELAY_MS = 18_000L
    private const val FG_PSEUDO_BG_COOLDOWN_MS = 18_000L
    private const val FG_PSEUDO_BG_RSS_THRESHOLD_MB = 980L

    private val installed = AtomicBoolean(false)
    private val isTrimming = AtomicBoolean(false)
    private val idleTrimQueued = AtomicBoolean(false)
    private val hprofDumping = AtomicBoolean(false)
    private val hprofWatcherRunning = AtomicBoolean(false)
    private val lastWarnTrimAt = AtomicLong(0L)
    private val lastCriticalTrimAt = AtomicLong(0L)
    private val lastManualTrimAt = AtomicLong(0L)
    private val lastBgTrimAt = AtomicLong(0L)
    private val lastPageReturnTrimAt = AtomicLong(0L)
    private val lastNativeSoftTrimAt = AtomicLong(0L)
    private val lastNativeHighTrimAt = AtomicLong(0L)
    private val lastPseudoBgTrimAt = AtomicLong(0L)
    private val lastGetterLogAt = AtomicLong(0L)
    private val startedActivityCount = AtomicInteger(0)
    private val consecutiveZeroFreedCount = AtomicInteger(0)

    @Volatile
    private var pendingBgTrimRunnable: Runnable? = null

    private val stackLock = Any()
    private val nestedStack = ArrayList<WeakReference<Activity>>()
    private val activeSearchActivities = HashSet<Int>()
    private val activeUltraDetailActivities = HashSet<Int>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // 共享可回收单线程后台执行器：空闲 30s 自动销毁，取代零散 Thread { ... }.start()
    private val backgroundWorker = ThreadPoolExecutor(
        0,
        1,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue()
    ) { r ->
        Thread(r, "DyClean-MemWorker").apply { isDaemon = true }
    }

    private class MethodSlot(val method: Method?)

    private val setControllerMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val setAdapterMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val pagerGetAdapterMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getRecycledViewPoolMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val poolClearMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val clearOnPageChangeMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val destroyMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getViewMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getViewPagerMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getLlliMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getFjMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getLjjjMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getDetailPanelMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getActivityMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val panelAdapterFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val panelVpFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val panelRootViewFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val pipelineClearBitmapCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val pipelineClearAllCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val trimMemoryIntMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val isNativeLoadedMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val noArgLIZIZMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val noArgLJMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val noArgEmojiInitMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val getViewModelStoreMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val vmStoreClearMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val businessFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()

    private class FieldSlot(val field: Field?)
    private val vpItemsFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val itemInfoObjectFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val adapterPoolFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val feedPoolLIZJFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val feedPoolLJIILFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()

    private fun findCachedAdapterPoolField(cls: Class<*>): Field? {
        adapterPoolFieldCache[cls]?.let { return it.field }
        var resolved: Field? = null
        var cur: Class<*>? = cls
        var depth = 0
        while (cur != null && depth < 12) {
            val name = cur.name
            if (isSystemOrFrameworkClass(name) || isForbiddenTargetClass(name)) break
            val candidate = runCatching {
                cur.getDeclaredField("b")
            }.getOrNull()
            if (candidate != null && !Modifier.isStatic(candidate.modifiers) && candidate.type.name == "X.118s") {
                runCatching { candidate.isAccessible = true }
                resolved = candidate
                break
            }
            cur = cur.superclass
            depth++
        }
        adapterPoolFieldCache.putIfAbsent(cls, FieldSlot(resolved))
        return resolved
    }

    private fun findCachedField(
        cache: ConcurrentHashMap<Class<*>, FieldSlot>,
        cls: Class<*>,
        fieldName: String
    ): Field? {
        cache[cls]?.let { return it.field }
        val resolved = runCatching {
            XposedHelpers.findFieldIfExists(cls, fieldName)?.apply { isAccessible = true }
        }.getOrNull()
        cache.putIfAbsent(cls, FieldSlot(resolved))
        return resolved
    }

    @Volatile
    private var cachedTrimTargets: TrimTargetCache? = null

    @Volatile
    private var foregroundActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var mainActivityRef: WeakReference<Activity>? = null

    @Volatile
    private var yueClassLoaderRef: WeakReference<ClassLoader>? = null

    @Volatile
    private var yueFinderUnhook: XC_MethodHook.Unhook? = null

    private val yueFinderInstalled = AtomicBoolean(false)

    private fun findCachedMethod(
        cache: ConcurrentHashMap<Class<*>, MethodSlot>,
        cls: Class<*>,
        methodName: String,
        paramCount: Int
    ): Method? {
        cache[cls]?.let { return it.method }
        val resolved = runCatching {
            if (paramCount == 0) {
                XposedHelpers.findMethodExactIfExists(cls, methodName)
            } else {
                cls.methods.firstOrNull { it.name == methodName && it.parameterTypes.size == paramCount }
            }
        }.getOrNull()
        resolved?.isAccessible = true
        cache.putIfAbsent(cls, MethodSlot(resolved))
        return resolved
    }

    private fun findCachedIntMethod(
        cache: ConcurrentHashMap<Class<*>, MethodSlot>,
        cls: Class<*>,
        methodName: String
    ): Method? {
        cache[cls]?.let { return it.method }
        val resolved = runCatching {
            XposedHelpers.findMethodExactIfExists(cls, methodName, java.lang.Integer.TYPE)
        }.getOrNull()
        resolved?.isAccessible = true
        cache.putIfAbsent(cls, MethodSlot(resolved))
        return resolved
    }

    private class TrimTargetCache(val cl: ClassLoader) {
        val frescoCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(FRESCO_CLASS, cl)
        }
        val frescoHasBeenInitialized: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            frescoCls?.let { XposedHelpers.findMethodExactIfExists(it, "hasBeenInitialized") }
        }
        val frescoGetImagePipeline: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            frescoCls?.let { XposedHelpers.findMethodExactIfExists(it, "getImagePipeline") }
        }
        val nitaMmCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(NITA_MEMORY_MANAGER_CLASS, cl)
        }
        val nitaMmFieldM: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            nitaMmCls?.let { XposedHelpers.findFieldIfExists(it, "m") }
        }
        val nitaMmFieldF: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            nitaMmCls?.let { XposedHelpers.findFieldIfExists(it, "f") }
        }
        val nitaCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(NITA_CLASS, cl)
        }
        val nitaClearMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            nitaCls?.let { XposedHelpers.findMethodExactIfExists(it, "LJ") }
        }
        val lynxCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(LYNX_ENV_CLASS, cl)
        }
        val lynxInstanceField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lynxCls?.let { XposedHelpers.findFieldIfExists(it, "sInstance") }
        }
        val lynxInstMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lynxCls?.let { XposedHelpers.findMethodExactIfExists(it, "inst") }
        }
        val lynxClearBytecodeMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lynxCls?.let {
                XposedHelpers.findMethodExactIfExists(it, "clearBytecode", String::class.java, java.lang.Boolean.TYPE)
            }
        }
        val trimUtilsCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(TRIM_MEMORY_UTILS_CLASS, cl)
        }
        val trimUtilsMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            trimUtilsCls?.let { XposedHelpers.findMethodExactIfExists(it, "trimMemory", java.lang.Integer.TYPE) }
        }
        val lightenCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(LIGHTEN_CLASS, cl)
        }
        val lightenInitedField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lightenCls?.let { XposedHelpers.findFieldIfExists(it, "LIZLLL") }
        }
        val lightenLoaderField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lightenCls?.let { XposedHelpers.findFieldIfExists(it, "LIZ") }
        }
        val forestCompCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(FOREST_COMPANION_CLASS, cl)
        }
        val forestClearMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            forestCompCls?.let { XposedHelpers.findMethodExactIfExists(it, "LIZIZ") }
        }
        val lightenPoolHolderField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val cls = XposedHelpers.findClassIfExists(OBF_415_LIGHTEN_POOL_HOLDER, cl) ?: return@lazy null
            val field = XposedHelpers.findFieldIfExists(cls, "LIZ") ?: return@lazy null
            if (field.type.name == OBF_415_LIGHTEN_POOL) field else null
        }
        val emojiSvcGetMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(EMOJI_SERVICE_IMPL_CLASS, cl)?.let {
                XposedHelpers.findMethodExactIfExists(it, "LJJL")
            }
        }
        val emojiPoolCacheField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            val cls = XposedHelpers.findClassIfExists(OBF_415_EMOJI_POOL, cl) ?: return@lazy null
            val field = XposedHelpers.findFieldIfExists(cls, "LIZIZ") ?: return@lazy null
            if (field.type.name.contains("CountingMemoryCache")) field else null
        }
        val kevaClearMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(KEVA_IMPL_CLASS, cl)?.let {
                XposedHelpers.findMethodExactIfExists(it, "clearOnLowMemory", java.lang.Integer.TYPE)
            }
        }
        val ttCancelPreloadsMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(TT_VIDEO_ENGINE_CLASS, cl)?.let {
                XposedHelpers.findMethodExactIfExists(it, "cancelAllPreloadTasks")
            }
        }
        val hostFragActCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists("androidx.fragment.app.FragmentActivity", cl)
        }
        val hostFragmentCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists("androidx.fragment.app.Fragment", cl)
        }
        val fragmentMViewField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            hostFragmentCls?.let { XposedHelpers.findFieldIfExists(it, "mView") }
        }
        val fragmentMContainerField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            hostFragmentCls?.let { XposedHelpers.findFieldIfExists(it, "mContainer") }
        }
        val fragmentMViewLifecycleOwnerField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            hostFragmentCls?.let { XposedHelpers.findFieldIfExists(it, "mViewLifecycleOwner") }
        }
        val commentHelperRemoveMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(OBF_415_COMMENT_PAGE_HELPER, cl)?.let {
                XposedHelpers.findMethodExactIfExists(
                    it,
                    "LJIIIIZZ",
                    Activity::class.java,
                    java.lang.Boolean.TYPE,
                    java.lang.Boolean.TYPE
                )
            }
        }
        val lifeServiceImProxyCls: Class<*>? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            XposedHelpers.findClassIfExists(LIFE_SERVICE_IM_PROXY, cl)
        }
        val lifeServiceImInstanceField: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lifeServiceImProxyCls?.let { XposedHelpers.findFieldIfExists(it, "INSTANCE") }
        }
        val lifeServiceImGetLoadedMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lifeServiceImProxyCls?.let {
                XposedHelpers.findMethodExactIfExists(it, "getLoadedServiceWithoutInit")
            }
        }
        val lifeServiceImClearMethod: Method? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            lifeServiceImProxyCls?.let {
                XposedHelpers.findMethodExactIfExists(it, "clearRealService")
            }
        }
    }

    private fun getTrimTargetCache(cl: ClassLoader): TrimTargetCache {
        val current = cachedTrimTargets
        if (current != null && current.cl === cl) return current
        val created = TrimTargetCache(cl)
        cachedTrimTargets = created
        return created
    }

    private fun isDouyin41501(): Boolean = HostRuntime.getHostVersionCode() == DOUYIN_41_5_0_VER_CODE

    fun install(app: Application, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        HostRuntime.registerManualTrimHandler {
            triggerManualTrim(app, cl)
        }

        hookMiniAppPreloads(cl)
        hookPageDestroyLeaks(cl)
        installYueClassLoaderFinder()
        registerLifecycleTracker(app, cl)
        startNativeAndIdleSentinel(app, cl)
        syncHprofDumpWatcherState(app)
        HostRuntime.addListener { syncHprofDumpWatcherState(app) }
        refreshTelemetryOnly()

        HostRuntime.log(
            LogLevel.INFO,
            "LEAK",
            "防套娃内存护卫（LeakGuard v5.2.0）已就绪",
            "已启用返回主页专项清场、Yue死对象止血、前台假退后台瘦身(1.5GB封顶护栏)、全Panel碎树、Lazy穿透3层断链与Nita/LsIm清池"
        )
    }

    // ------------------------------------------------------------------
    // 1. 三层预热拦截（Task + Service/JSC/Bullet + initMiniApp 源白名单过滤）
    // ------------------------------------------------------------------

    private fun hookMiniAppPreloads(cl: ClassLoader) {
        var hookedCount = 0
        var totalTargets = 0

        // 外层：Lego 预热 Task + TTWebView BootFinishTrigger
        PRELOAD_TASK_CLASSES.forEach { clsName ->
            totalTargets++
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val simple = cls.simpleName
                val hooks = XposedBridge.hookAllMethods(cls, "run", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordMiniAppPreloadBlocked("已阻断预热任务: $simple.run")
                    }
                })
                if (hooks.isNotEmpty()) hookedCount++
            }.onFailure { err ->
                HostRuntime.log(LogLevel.WARN, "LEAK", "跳过预热任务挂载: $clsName", err.message ?: "")
            }
        }

        // 中层 A：真实小程序宿主预热服务 HostPreloadMiniAppImpl & 降级开关 MiniGamePreloadDegrade & HostMiniGamePreloadService
        totalTargets += 4
        runCatching {
            val cls = XposedHelpers.findClassIfExists(HOST_PRELOAD_MINIAPP_IMPL, cl)
            if (cls != null) {
                var implMatched = false
                listOf("hostPreloadMiniApp", "hostPreloadBoxMiniApp").forEach { methodName ->
                    val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                            applySafeDefaultReturn(param)
                            val appId = param.args?.firstOrNull() as? String ?: ""
                            HostRuntime.recordMiniAppPreloadBlocked(
                                "已阻断 HostPreloadMiniAppImpl.$methodName" + if (appId.isNotEmpty()) " ($appId)" else ""
                            )
                        }
                    })
                    if (hooks.isNotEmpty()) implMatched = true
                }
                if (implMatched) hookedCount++

                var flagMatched = false
                listOf("isMiniGamePreloadDisabled", "disablePreloadWhenAnrComing").forEach { methodName ->
                    val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                            param.result = true
                            recordThrottledPreloadLog("已启用宿主预热降级标志: HostPreloadMiniAppImpl.$methodName")
                        }
                    })
                    if (hooks.isNotEmpty()) flagMatched = true
                }
                if (flagMatched) hookedCount++
            }
        }

        runCatching {
            val degradeCls = XposedHelpers.findClassIfExists(MINIGAME_PRELOAD_DEGRADE, cl)
            if (degradeCls != null) {
                val hooks = XposedBridge.hookAllMethods(degradeCls, "LIZ", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        if ((param.method as? Method)?.returnType == java.lang.Boolean.TYPE) {
                            param.result = true
                            recordThrottledPreloadLog("已触发 MiniGamePreloadDegrade.LIZ 短路预热")
                        }
                    }
                })
                if (hooks.isNotEmpty()) hookedCount++
            }
        }

        runCatching {
            val gamePreloadCls = XposedHelpers.findClassIfExists(HOST_MINIGAME_PRELOAD_SERVICE, cl)
            if (gamePreloadCls != null) {
                val hooks = XposedBridge.hookAllMethods(gamePreloadCls, "preloadGameEnv", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordMiniAppPreloadBlocked("已阻断 HostMiniGamePreloadService.preloadGameEnv")
                    }
                })
                if (hooks.isNotEmpty()) hookedCount++
            }
        }

        // 中层 B：掐断主进程 51.5MB JSC 空闲预加载 + 小程序静默预热 + 内层 initMiniApp 启动源过滤
        listOf(MINIAPP_SERVICE_IMPL, MINIAPP_DEFAULT_WRAPPER, MAIN_INNER_IPC_PROVIDER_IMPL).forEach { clsName ->
            totalTargets++
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                val simple = cls.simpleName
                var subHooks = 0

                subHooks += XposedBridge.hookAllMethods(cls, "preloadIdleJscInMainProcess", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordMiniAppPreloadBlocked("已掐断主进程 JSC 空闲预加载: $simple")
                    }
                }).size

                subHooks += XposedBridge.hookAllMethods(cls, "preloadMiniApp", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        applySafeDefaultReturn(param)
                        val appId = param.args?.firstOrNull() as? String ?: ""
                        HostRuntime.recordMiniAppPreloadBlocked(
                            "已阻断 $simple.preloadMiniApp" + if (appId.isNotEmpty()) " ($appId)" else ""
                        )
                    }
                }).size

                // 对 initMiniApp(InitType, String) 仅阻断后台 boot_finish/preload 触发源，放行真实用户打开
                subHooks += XposedBridge.hookAllMethods(cls, "initMiniApp", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        val args = param.args ?: return
                        if (args.size < 2) return
                        val source = args[1] as? String ?: return
                        val isSilentBootPreload = source == "highEnd_boot_finish" ||
                            source == "scene_boot_finish" ||
                            source.contains("boot_finish", ignoreCase = true) ||
                            source.contains("preload", ignoreCase = true)
                        if (!isSilentBootPreload) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordMiniAppPreloadBlocked("已拦截静默 initMiniApp 源: $simple ($source)")
                    }
                }).size

                if (subHooks > 0) hookedCount++
            }.onFailure { err ->
                HostRuntime.log(LogLevel.WARN, "LEAK", "跳过小程序服务挂载: $clsName", err.message ?: "")
            }
        }

        // 中层 C：Bullet 冷启动空闲预初始化
        totalTargets++
        runCatching {
            val bulletSvcCls = XposedHelpers.findClassIfExists(BULLET_SERVICE_CLASS, cl)
            if (bulletSvcCls != null) {
                val hooks = XposedBridge.hookAllMethods(bulletSvcCls, "executePreloadTask", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                        applySafeDefaultReturn(param)
                        HostRuntime.recordMiniAppPreloadBlocked("已阻断 BulletService.executePreloadTask")
                    }
                })
                if (hooks.isNotEmpty()) hookedCount++
            }
        }

        // 41.5.0 混淆预热入口（严格校验版本 410501 + 方法参数签名）
        if (isDouyin41501()) {
            totalTargets += 2
            runCatching {
                val jsbCls = XposedHelpers.findClassIfExists(OBF_415_PRELOAD_MINIAPP_JSB, cl)
                if (jsbCls != null) {
                    var jsbHooked = false
                    jsbCls.declaredMethods.forEach { m ->
                        val p = m.parameterTypes
                        val matchL1 = m.name == "LIZ" && p.size == 2 && p[0] == String::class.java
                        val matchL2 = m.name == "LIZIZ" && p.size == 1 && m.returnType == java.lang.Boolean.TYPE
                        if (matchL1 || matchL2) {
                            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                                override fun beforeHookedMethod(param: MethodHookParam) {
                                    val cfg = HostRuntime.config
                                    if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                                    applySafeDefaultReturn(param)
                                    HostRuntime.recordMiniAppPreloadBlocked("已阻断 JSB 小程序预加载: $OBF_415_PRELOAD_MINIAPP_JSB.${m.name}")
                                }
                            })
                            jsbHooked = true
                        }
                    }
                    if (jsbHooked) hookedCount++
                }
            }

            runCatching {
                val pnoCls = XposedHelpers.findClassIfExists(OBF_415_BULLET_IDLE_PRELOAD, cl)
                if (pnoCls != null) {
                    val m = XposedHelpers.findMethodExactIfExists(pnoCls, "LIZ", java.lang.Boolean.TYPE)
                    if (m != null && m.returnType == Void.TYPE) {
                        XposedBridge.hookMethod(m, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val cfg = HostRuntime.config
                                if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                                // 仅当参数为 false（冷启动空闲预初始化）时拦截；true 放行正常通道
                                if (param.args?.firstOrNull() == false) {
                                    param.result = null
                                    HostRuntime.recordMiniAppPreloadBlocked("已阻断 Bullet 空闲预初始化: $OBF_415_BULLET_IDLE_PRELOAD.LIZ(false)")
                                }
                            }
                        })
                        hookedCount++
                    }
                }
            }
        }

        // 旧版兼容：BdpHostPreloadAppServiceImpl 兜底
        runCatching {
            val bdpCls = XposedHelpers.findClassIfExists(BDP_PRELOAD_SERVICE, cl) ?: return@runCatching
            listOf("hostPreloadMiniApp", "hostPreloadBoxMiniApp").forEach { methodName ->
                runCatching {
                    XposedBridge.hookAllMethods(bdpCls, methodName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                            applySafeDefaultReturn(param)
                            val appId = param.args?.firstOrNull() as? String ?: ""
                            HostRuntime.recordMiniAppPreloadBlocked(
                                "已阻断 BdpHostPreload.$methodName" + if (appId.isNotEmpty()) " ($appId)" else ""
                            )
                        }
                    })
                }
            }
            listOf("isMiniGamePreloadDisabled", "disablePreloadWhenAnrComing").forEach { methodName ->
                runCatching {
                    XposedBridge.hookAllMethods(bdpCls, methodName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.leakGuardEnabled || !cfg.blockMiniAppPreload) return
                            param.result = true
                        }
                    })
                }
            }
        }

        HostRuntime.log(LogLevel.INFO, "LEAK", "后台预热拦截挂载点: $hookedCount/$totalTargets 就绪")
    }

    private fun recordThrottledPreloadLog(summary: String) {
        val now = System.currentTimeMillis()
        val prev = lastGetterLogAt.get()
        if (now - prev >= 5_000L && lastGetterLogAt.compareAndSet(prev, now)) {
            HostRuntime.recordMiniAppPreloadBlocked(summary)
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

    // ------------------------------------------------------------------
    // 2. 特定基类 onDestroy Hook（双开放授权 WebView + SearchResultActivity）
    // ------------------------------------------------------------------

    private fun hookPageDestroyLeaks(cl: ClassLoader) {
        listOf(BD_WEB_AUTH_ACTIVITY_1, BD_WEB_AUTH_ACTIVITY_2).forEach { authClsName ->
            runCatching {
                val cls = XposedHelpers.findClassIfExists(authClsName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(cls, "onDestroy", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!HostRuntime.config.leakGuardEnabled) return
                        val act = param.thisObject as? Activity ?: return
                        runOnMainThread {
                            destroyActivityWebViewField(act, cls)
                            if (isDouyin41501()) {
                                val targetStaticCls = if (authClsName == BD_WEB_AUTH_ACTIVITY_1) {
                                    OBF_415_BD_AUTH_WEBVIEW_1
                                } else {
                                    OBF_415_BD_AUTH_WEBVIEW_2
                                }
                                destroyStaticWebViewField(cl, targetStaticCls, onlyIfDetached = false)
                            }
                        }
                    }
                })
            }
        }

        // 前移僵尸碎树至 UltraDetailFeedFragment & DetailFragment.onDestroyView，抢在视图树摘离前解绑并断开销毁态强引用
        listOf(ULTRA_DETAIL_FEED_FRAGMENT, DETAIL_FRAGMENT).forEach { fragClsName ->
            runCatching {
                val fragCls = XposedHelpers.findClassIfExists(fragClsName, cl) ?: return@runCatching
                val isUltraDetailFrag = fragClsName == ULTRA_DETAIL_FEED_FRAGMENT
                XposedBridge.hookAllMethods(fragCls, "onDestroyView", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                        val frag = param.thisObject ?: return
                        val counter = intArrayOf(0)
                        val savedRoots = ArrayList<WeakReference<View>>(6)
                        val act = runCatching {
                            findCachedMethod(getActivityMethodCache, frag.javaClass, "getActivity", 0)?.invoke(frag) as? Activity
                        }.getOrNull()
                        if (act != null) {
                            param.setObjectExtra("dyclean_frag_act", WeakReference(act))
                        }
                        val rootView = runCatching {
                            findCachedMethod(getViewMethodCache, frag.javaClass, "getView", 0)?.invoke(frag) as? View
                        }.getOrNull()
                        if (rootView != null) {
                            savedRoots.add(WeakReference(rootView))
                            stripViewTreeRecursive(rootView, depth = 0, strippedCounter = counter, removeChildren = false)
                        }
                        if (act != null && (act.isFinishing || act.isDestroyed)) {
                            val collectedPanels = collectAssociatedPanelViews(
                                frag = frag,
                                act = act,
                                isUltraDetailFrag = isUltraDetailFrag,
                                rootView = rootView,
                                counter = counter,
                                savedRoots = savedRoots
                            )
                            if (collectedPanels.isNotEmpty()) {
                                param.setObjectExtra("dyclean_saved_panels", collectedPanels)
                            }
                        }
                        if (savedRoots.isNotEmpty()) {
                            param.setObjectExtra("dyclean_saved_roots", savedRoots)
                        }
                    }

                    @Suppress("UNCHECKED_CAST")
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                        val frag = param.thisObject ?: return
                        val savedRoots = param.getObjectExtra("dyclean_saved_roots") as? List<WeakReference<View>>
                        val savedPanels = param.getObjectExtra("dyclean_saved_panels") as? List<WeakReference<Any>>
                        val cachedActRef = param.getObjectExtra("dyclean_frag_act") as? WeakReference<Activity>
                        // 根治 super.onDestroyView() 后 getActivity() == null 引发的静默早退
                        val act = runCatching {
                            findCachedMethod(getActivityMethodCache, frag.javaClass, "getActivity", 0)?.invoke(frag) as? Activity
                        }.getOrNull() ?: cachedActRef?.get() ?: return
                        if (act.isFinishing || act.isDestroyed) {
                            detachDestroyedFragmentAndContextRefs(frag, act)
                            val fragRef = WeakReference(frag)
                            val actRef = WeakReference(act)
                            val fragSimple = frag.javaClass.simpleName
                            mainHandler.postDelayed({
                                runCatching {
                                    val a = actRef.get() ?: return@runCatching
                                    val f = fragRef.get()
                                    if (a.isFinishing || a.isDestroyed) {
                                        if (f != null) {
                                            detachDestroyedFragmentAndContextRefs(f, a)
                                        }
                                        if (a.isDestroyed && a !== foregroundActivityRef?.get()) {
                                            if (f != null) {
                                                clearDestroyedFragmentFrameworkViews(f, a, getTrimTargetCache(cl))
                                            }
                                            if (!savedPanels.isNullOrEmpty()) {
                                                savedPanels.forEach { pRef ->
                                                    val panel = pRef.get() ?: return@forEach
                                                    clearPanelAdapterAndDetachedVp(panel, a)
                                                }
                                            }
                                            if (!savedRoots.isNullOrEmpty()) {
                                                val deepCounter = intArrayOf(0)
                                                val seenIds = HashSet<Int>(savedRoots.size)
                                                savedRoots.forEach { ref ->
                                                    val v = ref.get() ?: return@forEach
                                                    if (!v.isAttachedToWindow && seenIds.add(System.identityHashCode(v))) {
                                                        val ownerAct = unwrapActivity(v.context)
                                                        if (ownerAct == null || ownerAct === a) {
                                                            stripViewTreeRecursive(
                                                                v,
                                                                depth = 0,
                                                                strippedCounter = deepCounter,
                                                                removeChildren = true
                                                            )
                                                        }
                                                    }
                                                }
                                                if (deepCounter[0] > 0) {
                                                    HostRuntime.recordViewsStripped(fragSimple, deepCounter[0])
                                                }
                                            }
                                        }
                                    }
                                }
                            }, 450L)
                        }
                    }
                })
            }
        }

        // 通用二级页 Fragment.onDestroyView 碎树断链（覆盖搜索、个人主页、图文流、合集、评论等全部非 Detail 专属 Fragment）
        runCatching {
            val baseFragCls = XposedHelpers.findClassIfExists("androidx.fragment.app.Fragment", cl) ?: return@runCatching
            XposedHelpers.findAndHookMethod(baseFragCls, "onDestroyView", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = HostRuntime.config
                    if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                    val frag = param.thisObject ?: return
                    val fcn = frag.javaClass.name
                    if (fcn == ULTRA_DETAIL_FEED_FRAGMENT || fcn == DETAIL_FRAGMENT) return
                    val act = runCatching {
                        findCachedMethod(getActivityMethodCache, frag.javaClass, "getActivity", 0)?.invoke(frag) as? Activity
                    }.getOrNull() ?: return
                    if (!act.isFinishing && !act.isDestroyed) return
                    if (!isStripEligibleOnDestroy(act)) return
                    param.setObjectExtra("dyclean_gfrag_act", WeakReference(act))
                    val rootView = runCatching {
                        findCachedMethod(getViewMethodCache, frag.javaClass, "getView", 0)?.invoke(frag) as? View
                    }.getOrNull() ?: return
                    param.setObjectExtra("dyclean_gfrag_root", WeakReference(rootView))
                    stripViewTreeRecursive(rootView, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                }

                @Suppress("UNCHECKED_CAST")
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = HostRuntime.config
                    if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                    val frag = param.thisObject ?: return
                    val actRef = param.getObjectExtra("dyclean_gfrag_act") as? WeakReference<Activity> ?: return
                    val rootRef = param.getObjectExtra("dyclean_gfrag_root") as? WeakReference<View>
                    val fragRef = WeakReference(frag)
                    val fragSimple = frag.javaClass.simpleName
                    mainHandler.postDelayed({
                        runCatching {
                            val a = actRef.get() ?: return@runCatching
                            if (!a.isDestroyed || a === foregroundActivityRef?.get()) return@runCatching
                            if (!isStripEligibleOnDestroy(a)) return@runCatching
                            val f = fragRef.get()
                            if (f != null) {
                                clearDestroyedFragmentFrameworkViews(f, a, getTrimTargetCache(cl))
                            }
                            val rv = rootRef?.get()
                            if (rv != null && !rv.isAttachedToWindow) {
                                val ownerAct = unwrapActivity(rv.context)
                                if (ownerAct == null || ownerAct === a) {
                                    val cnt = intArrayOf(0)
                                    stripViewTreeRecursive(rv, depth = 0, strippedCounter = cnt, removeChildren = true)
                                    if (cnt[0] > 0) {
                                        HostRuntime.recordViewsStripped(fragSimple, cnt[0])
                                    }
                                }
                            }
                        }
                    }, 450L)
                }
            })
        }
    }

    /**
     * 完整覆盖 UltraDetailFeedFragment 与 DetailFragment 关联的 Panel 视图收集：
     * - UltraDetailFeedFragment: 优先调用 FJ() -> LJJJ() 获取 UltraDetailFeedPanel，兜底从 act.getDetailFragmentPanel() 获取；
     * - DetailFragment: 扫描业务字段中持有 DetailFragmentPanel 的实例；
     * - 对每个 Panel 提取 getView()/getViewPager()/LLLI() 及类层级（含父类 BaseListFragmentPanel）中的 f(VerticalViewPager)、i(View) 与其他 View 字段。
     */
    private fun collectAssociatedPanelViews(
        frag: Any,
        act: Activity,
        isUltraDetailFrag: Boolean,
        rootView: View?,
        counter: IntArray,
        savedRoots: MutableList<WeakReference<View>>?
    ): List<WeakReference<Any>> {
        val collectedPanels = ArrayList<WeakReference<Any>>(2)
        val seenPanelIds = HashSet<Int>(4)
        val strippedIds = HashSet<Int>(8)
        if (rootView != null) {
            strippedIds.add(System.identityHashCode(rootView))
        }

        val handlePanel: (Any) -> Unit = { panel ->
            val pId = System.identityHashCode(panel)
            if (seenPanelIds.add(pId)) {
                collectedPanels.add(WeakReference(panel))
                collectViewsFromPanel(panel, act, strippedIds, counter, savedRoots, removeChildren = false)
            }
        }

        runCatching {
            if (isUltraDetailFrag) {
                // 1. UltraDetailFeedFragment.FJ() -> UltraDetailFeedContextImpl.LJJJ() -> UltraDetailFeedPanel
                val ctx = runCatching {
                    findCachedMethod(getFjMethodCache, frag.javaClass, "FJ", 0)?.invoke(frag)
                }.getOrNull()
                if (ctx != null) {
                    val panel = runCatching {
                        findCachedMethod(getLjjjMethodCache, ctx.javaClass, "LJJJ", 0)?.invoke(ctx)
                    }.getOrNull()
                    if (panel != null) {
                        handlePanel(panel)
                    }
                }
                // 2. 兜底 UltraDetailActivity.getDetailFragmentPanel()
                if (act.javaClass.name == ULTRA_DETAIL_ACTIVITY) {
                    val actPanel = runCatching {
                        findCachedMethod(getDetailPanelMethodCache, act.javaClass, "getDetailFragmentPanel", 0)?.invoke(act)
                    }.getOrNull()
                    if (actPanel != null) {
                        handlePanel(actPanel)
                    }
                }
            }
        }

        // 扫描 Fragment 业务字段中的 DetailFragmentPanel / UltraDetailFeedPanel（含已初始化 Lazy）
        runCatching {
            forEachBusinessField(frag) { field ->
                val raw = field.get(frag) ?: return@forEachBusinessField
                val value = if (raw is Lazy<*>) {
                    if (!raw.isInitialized()) return@forEachBusinessField
                    runCatching { raw.value }.getOrNull() ?: return@forEachBusinessField
                } else {
                    raw
                }
                val valueClsName = value.javaClass.name
                val fieldTypeName = field.type.name
                if (isPanelClassName(valueClsName) || isPanelClassName(fieldTypeName)) {
                    handlePanel(value)
                }
            }
        }

        return collectedPanels
    }

    private fun isPanelClassName(clsName: String): Boolean {
        return clsName.contains("DetailFragmentPanel") ||
            clsName.contains("UltraDetailFeedPanel") ||
            clsName.contains("AbsUltraFeedPanel") ||
            clsName.contains("BaseListFragmentPanel")
    }

    private fun collectViewsFromPanel(
        panel: Any,
        act: Activity,
        strippedIds: MutableSet<Int>,
        counter: IntArray,
        savedRoots: MutableList<WeakReference<View>>?,
        removeChildren: Boolean
    ) {
        val processView: (View) -> Unit = { v ->
            val vId = System.identityHashCode(v)
            if (strippedIds.add(vId)) {
                val ownerAct = unwrapActivity(v.context)
                if (ownerAct == null || ownerAct === act) {
                    if (!removeChildren || !v.isAttachedToWindow) {
                        savedRoots?.add(WeakReference(v))
                        stripViewTreeRecursive(v, depth = 0, strippedCounter = counter, removeChildren = removeChildren)
                    }
                }
            }
        }

        // 1. 反射调用 getView() / getViewPager() / LLLI()
        runCatching {
            findCachedMethod(getViewMethodCache, panel.javaClass, "getView", 0)?.invoke(panel) as? View
        }.getOrNull()?.let(processView)
        runCatching {
            findCachedMethod(getViewPagerMethodCache, panel.javaClass, "getViewPager", 0)?.invoke(panel) as? View
        }.getOrNull()?.let(processView)
        runCatching {
            findCachedMethod(getLlliMethodCache, panel.javaClass, "LLLI", 0)?.invoke(panel) as? View
        }.getOrNull()?.let(processView)

        // 2. 沿类层级（含父类 BaseListFragmentPanel）精准读取 f(VerticalViewPager) 与 i(View)
        runCatching {
            (findCachedField(panelVpFieldCache, panel.javaClass, "f")?.get(panel) as? View)?.let(processView)
        }
        runCatching {
            (findCachedField(panelRootViewFieldCache, panel.javaClass, "i")?.get(panel) as? View)?.let(processView)
        }

        // 3. 沿类层级（最多 6 层覆盖 AbsUltraFeedPanel -> BaseListFragmentPanel）读取其他 View 类型实例字段
        runCatching {
            var panelCls: Class<*>? = panel.javaClass
            var panelDepth = 0
            while (panelCls != null && panelDepth < 6) {
                val pName = panelCls.name
                if (isSystemOrFrameworkClass(pName) || isForbiddenTargetClass(pName)) {
                    break
                }
                getCachedBusinessFields(panelCls).forEach { pf ->
                    if (!View::class.java.isAssignableFrom(pf.type)) return@forEach
                    val pv = runCatching { pf.get(panel) as? View }.getOrNull() ?: return@forEach
                    processView(pv)
                }
                panelCls = panelCls.superclass
                panelDepth++
            }
        }
    }

    /**
     * 在确认 Activity 已销毁且非前台时，断开 Panel 的 m(AbstractFeedAdapter) 并清理已脱离 ViewPager 的 mItems。
     */
    private fun clearPanelAdapterAndDetachedVp(panel: Any, deadAct: Activity) {
        if (!deadAct.isDestroyed || deadAct === foregroundActivityRef?.get()) return
        runCatching {
            val vp = (findCachedMethod(getViewPagerMethodCache, panel.javaClass, "getViewPager", 0)?.invoke(panel) as? View)
                ?: (findCachedField(panelVpFieldCache, panel.javaClass, "f")?.get(panel) as? View)
            if (vp != null && !vp.isAttachedToWindow) {
                val ownerAct = unwrapActivity(vp.context)
                if (ownerAct == null || ownerAct === deadAct) {
                    clearViewPagerItemsSafely(vp, depth = 0, strippedCounter = intArrayOf(0))
                }
            }
        }
        runCatching {
            val mField = findCachedField(panelAdapterFieldCache, panel.javaClass, "m") ?: return@runCatching
            val typeOrValName = mField.type.name
            val valObj = mField.get(panel) ?: return@runCatching
            val valClsName = valObj.javaClass.name
            if (typeOrValName.contains("Adapter") || valClsName.contains("Adapter")) {
                mField.set(panel, null)
            }
        }
    }

    private fun clearViewPagerItemsSafely(view: View, depth: Int, strippedCounter: IntArray) {
        if (!view.javaClass.name.contains("ViewPager") || view.isAttachedToWindow) return
        runCatching {
            findCachedMethod(setAdapterMethodCache, view.javaClass, "setAdapter", 1)?.invoke(view, null)
        }
        runCatching {
            findCachedMethod(clearOnPageChangeMethodCache, view.javaClass, "clearOnPageChangeListeners", 0)?.invoke(view)
        }
        runCatching {
            val mItemsField = findCachedField(vpItemsFieldCache, view.javaClass, "mItems")
            val items = mItemsField?.get(view) as? MutableList<*>
            if (items != null && items.isNotEmpty()) {
                for (idx in items.indices) {
                    val item = items[idx] ?: continue
                    val objField = findCachedField(itemInfoObjectFieldCache, item.javaClass, "object") ?: continue
                    val itemObj = objField.get(item)
                    if (itemObj is View && !itemObj.isAttachedToWindow) {
                        val ownerAct = unwrapActivity(itemObj.context)
                        if (ownerAct == null || (ownerAct.isDestroyed && ownerAct !== foregroundActivityRef?.get())) {
                            stripViewTreeRecursive(itemObj, depth + 1, strippedCounter, removeChildren = false)
                            runCatching { objField.set(item, null) }
                        }
                    }
                }
                runCatching { items.clear() }
            }
        }
    }

    private fun detachDestroyedFragmentAndContextRefs(fragment: Any, destroyedAct: Activity) {
        runCatching {
            var curCls: Class<*>? = fragment.javaClass
            while (curCls != null) {
                val clsName = curCls.name
                if (clsName.startsWith("androidx.") ||
                    clsName.startsWith("android.") ||
                    clsName.startsWith("java.")
                ) {
                    break
                }
                curCls.declaredFields.forEach { field ->
                    runCatching {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) return@runCatching
                        field.isAccessible = true
                        val value = field.get(fragment) ?: return@runCatching
                        if (value === destroyedAct) {
                            field.set(fragment, null)
                            return@runCatching
                        }
                        val valueClsName = value.javaClass.name
                        val fieldTypeName = field.type.name
                        if (valueClsName.contains("UltraDetailFeedContextImpl") ||
                            fieldTypeName.contains("UltraDetailFeedContextImpl") ||
                            valueClsName.contains("DetailFragmentPanel") ||
                            fieldTypeName.contains("DetailFragmentPanel")
                        ) {
                            clearContextStrongRefs(value, destroyedAct, fragment)
                        }
                    }
                }
                curCls = curCls.superclass
            }
        }
    }

    private fun clearContextStrongRefs(contextObj: Any, destroyedAct: Activity, fragment: Any) {
        runCatching {
            var curCls: Class<*>? = contextObj.javaClass
            while (curCls != null) {
                val clsName = curCls.name
                if (clsName.startsWith("androidx.") ||
                    clsName.startsWith("android.") ||
                    clsName.startsWith("java.")
                ) {
                    break
                }
                curCls.declaredFields.forEach { field ->
                    runCatching {
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) return@runCatching
                        field.isAccessible = true
                        val value = field.get(contextObj) ?: return@runCatching
                        if (value === destroyedAct || value === fragment) {
                            field.set(contextObj, null)
                        }
                    }
                }
                curCls = curCls.superclass
            }
        }
    }

    /**
     * 仅在开启详细调试日志（verboseLogEnabled）时启用按需 HPROF 信号轮询；
     * 平时关闭则彻底退出线程，避免每 3s 唤醒破坏 CPU 深睡。
     */
    private fun syncHprofDumpWatcherState(app: Application) {
        if (!HostRuntime.config.verboseLogEnabled) return
        if (!hprofWatcherRunning.compareAndSet(false, true)) return
        Thread({
            try {
                while (HostRuntime.config.verboseLogEnabled) {
                    runCatching {
                        Thread.sleep(3_000L)
                        if (!HostRuntime.config.verboseLogEnabled) return@runCatching
                        val triggerFile = File(app.cacheDir, ".dyclean_dump_hprof")
                        if (triggerFile.exists()) {
                            runCatching { triggerFile.delete() }
                            if (hprofDumping.compareAndSet(false, true)) {
                                Thread({
                                    val doneFile = File(app.cacheDir, ".dyclean_dump_done")
                                    val hprofFile = File(app.cacheDir, "dy_leak.hprof")
                                    try {
                                        runCatching { doneFile.delete() }
                                        runCatching { hprofFile.delete() }
                                        System.gc()
                                        Thread.sleep(250L)
                                        Debug.dumpHprofData(hprofFile.absolutePath)
                                        doneFile.writeText("OK\n")
                                        HostRuntime.log(
                                            LogLevel.INFO,
                                            "LEAK",
                                            "HPROF 堆转储完成",
                                            "${hprofFile.name} (${hprofFile.length() / 1048576L}MB)"
                                        )
                                    } catch (t: Throwable) {
                                        runCatching {
                                            doneFile.writeText("ERR: ${t.javaClass.simpleName}: ${t.message}\n")
                                        }
                                        HostRuntime.log(
                                            LogLevel.WARN,
                                            "LEAK",
                                            "HPROF 堆转储失败",
                                            "${t.javaClass.simpleName}: ${t.message}"
                                        )
                                    } finally {
                                        hprofDumping.set(false)
                                    }
                                }, "DyClean-HprofDump").apply {
                                    isDaemon = true
                                    start()
                                }
                            }
                        }
                    }
                }
            } finally {
                hprofWatcherRunning.set(false)
            }
        }, "DyClean-HprofWatcher").apply {
            isDaemon = true
            start()
        }
    }

    private fun destroyActivityWebViewField(act: Activity, baseCls: Class<*>) {
        runCatching {
            val field = XposedHelpers.findFieldIfExists(baseCls, "a") ?: return
            if (!WebView::class.java.isAssignableFrom(field.type)) return
            val wv = field.get(act) as? WebView ?: return
            destroyWebViewSafely(wv)
            field.set(act, null)
        }
    }

    // ------------------------------------------------------------------
    // 3. 搜索/详情套娃栈追踪、自动裁剪与销毁断链
    // ------------------------------------------------------------------

    private fun registerLifecycleTracker(app: Application, cl: ClassLoader) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                runCatching {
                    val clsName = activity.javaClass.name
                    if (isMainHostActivity(activity)) {
                        mainActivityRef = WeakReference(activity)
                    }
                    if (clsName == SEARCH_RESULT_ACTIVITY) {
                        synchronized(stackLock) { activeSearchActivities.add(System.identityHashCode(activity)) }
                    } else if (clsName == ULTRA_DETAIL_ACTIVITY) {
                        synchronized(stackLock) { activeUltraDetailActivities.add(System.identityHashCode(activity)) }
                    }
                    if (isTrackableNestedActivity(activity)) {
                        pushOrMoveToTop(activity)
                        trimNestedStackIfNeeded()
                    }
                }
            }

            override fun onActivityStarted(activity: Activity) {
                runCatching {
                    startedActivityCount.incrementAndGet()
                    pendingBgTrimRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingBgTrimRunnable = null
                }
            }

            override fun onActivityResumed(activity: Activity) {
                runCatching {
                    foregroundActivityRef = WeakReference(activity)
                    if (isMainHostActivity(activity)) {
                        mainActivityRef = WeakReference(activity)
                    }
                    if (isTrackableNestedActivity(activity)) {
                        pushOrMoveToTop(activity)
                        trimNestedStackIfNeeded()
                    } else {
                        pruneDeadReferences()
                    }
                    checkHeapAndAutoTrim(app, cl)
                }
            }

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivityStopped(activity: Activity) {
                runCatching {
                    val remainingStarted = startedActivityCount.decrementAndGet().coerceAtLeast(0)
                    if (remainingStarted == 0) {
                        startedActivityCount.set(0)
                        scheduleBackgroundDeepTrim(app, cl)
                    }
                    pruneDeadReferences()
                    checkHeapAndAutoTrim(app, cl)
                }
            }

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                runCatching {
                    val id = System.identityHashCode(activity)
                    var noActiveSearch = false
                    var noActiveUltraDetail = false
                    synchronized(stackLock) {
                        activeSearchActivities.remove(id)
                        activeUltraDetailActivities.remove(id)
                        noActiveSearch = activeSearchActivities.isEmpty()
                        noActiveUltraDetail = activeUltraDetailActivities.isEmpty()
                    }

                    if (foregroundActivityRef?.get() === activity) {
                        foregroundActivityRef = null
                    }
                    removeFromStack(activity)

                    val cfg = HostRuntime.config
                    if (cfg.leakGuardEnabled) {
                        cleanStaticLeakIslands(
                            cl = cl,
                            destroyedActivity = activity,
                            aggressive = false,
                            noActiveSearch = noActiveSearch,
                            noActiveUltraDetail = noActiveUltraDetail
                        )
                        if (cfg.stripDestroyedViews && isStripEligibleOnDestroy(activity)) {
                            stripDestroyedViewTreeImmediately(activity)
                            scheduleStripDestroyedViewTree(activity, cl)
                            clearImmLeakedActivityRefs(activity)
                        }
                        val destroyedName = activity.javaClass.name
                        if (destroyedName in PAGE_RETURN_TRIGGER_CLASSES) {
                            schedulePageReturnTrimIfBackHome(app, cl, destroyedName, noActiveSearch)
                        }
                    }
                    refreshTelemetryOnly()
                }
            }
        })
    }

    /**
     * 退后台 1.5s 后自动触发全通道深度放水 + Native Scudo/jemalloc 物理页归还，
     * 避免退后台后依然长期霸占 1.5~2GB RAM 拖卡整机。
     */
    @Suppress("DEPRECATION")
    private fun scheduleBackgroundDeepTrim(app: Application, cl: ClassLoader) {
        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
        pendingBgTrimRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            runCatching {
                if (startedActivityCount.get() > 0) return@runCatching
                val now = System.currentTimeMillis()
                if (now - lastBgTrimAt.get() < BG_TRIM_COOLDOWN_MS) return@runCatching
                if (!isTrimming.compareAndSet(false, true)) return@runCatching
                try {
                    lastBgTrimAt.set(now)
                    val (usedMb, maxMb) = readHeapMb()
                    executeTrimInternal(
                        app = app,
                        cl = cl,
                        beforeMb = usedMb,
                        maxMb = maxMb,
                        trimLevel = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
                        clearAllFresco = true,
                        extraTrimStackToTwo = cfg.trimStackEnabled,
                        callGcHint = false,
                        reason = "退后台自动深度放水",
                        allowVdexMadvise = true,
                        isAutoForegroundTrim = false,
                        isRealBackground = true
                    )
                } finally {
                    isTrimming.set(false)
                }
            }
        }
        pendingBgTrimRunnable = task
        mainHandler.postDelayed(task, 1000L)
    }

    /**
     * 终结“13 个僵尸 Activity 锁死 47,415 个 View 与 569 MB Native 内存”的终极外科手术（v3.4.0）：
     * 1. onDestroy 瞬间同步先拆核心 Adapter / DraweeController / UltraDetailFeedPanel（抢在 Fragment/ViewPager 脱离前）；
     * 2. 延迟 400ms 再次深度递归碎树（DraweeView/ImageView/ViewPager/RecyclerView/Lynx/background/removeAllViews）；
     * 3. 清理 Android InputMethodManager 静态字段持有的已销毁 Activity 根 View。
     */
    private fun stripDestroyedViewTreeImmediately(activity: Activity) {
        if (activity === foregroundActivityRef?.get()) return
        runCatching {
            val counter = intArrayOf(0)
            val root = activity.findViewById<View>(android.R.id.content)
                ?: activity.window?.decorView
            if (root != null) {
                stripViewTreeRecursive(root, depth = 0, strippedCounter = counter, removeChildren = false)
            }
            if (activity.javaClass.name == ULTRA_DETAIL_ACTIVITY) {
                stripUltraDetailActivityPanel(activity, counter, removeChildren = false, clearAdapter = false)
            }
        }
    }

    private fun scheduleStripDestroyedViewTree(activity: Activity, cl: ClassLoader) {
        val actRef = WeakReference(activity)
        val actSimpleName = activity.javaClass.simpleName
        mainHandler.postDelayed({
            runCatching {
                val act = actRef.get() ?: return@runCatching
                if (!act.isDestroyed) return@runCatching
                if (act === foregroundActivityRef?.get()) return@runCatching
                clearImmLeakedActivityRefs(act)
                val counter = intArrayOf(0)
                if (act.javaClass.name == ULTRA_DETAIL_ACTIVITY) {
                    stripUltraDetailActivityPanel(act, counter, removeChildren = true, clearAdapter = true)
                }
                val content = act.findViewById<View>(android.R.id.content)
                    ?: act.window?.decorView
                if (content != null) {
                    stripViewTreeRecursive(content, depth = 0, strippedCounter = counter, removeChildren = true)
                }
                if (counter[0] > 0) {
                    HostRuntime.recordViewsStripped(actSimpleName, counter[0])
                }
                // 页死即斩：不等回主页或退后台，立即清除已销毁 Activity 在全量 Yue.* 静态容器中的僵尸强引用
                cleanYuePluginDeadRefsSafely(aggressive = false)
                // 400ms 碎树后 600ms（约销毁后 1000ms）补刀截断已销毁 Activity 业务视图强引用
                mainHandler.postDelayed({
                    runCatching {
                        val deadAct = actRef.get() ?: return@runCatching
                        severDeadActivityBusinessViewRefs(deadAct, cl)
                    }
                }, 600L)
            }
        }, 400L)
    }

    private fun stripUltraDetailActivityPanel(
        activity: Activity,
        counter: IntArray,
        removeChildren: Boolean,
        clearAdapter: Boolean
    ) {
        if (activity === foregroundActivityRef?.get()) return
        runCatching {
            val panel = findCachedMethod(getDetailPanelMethodCache, activity.javaClass, "getDetailFragmentPanel", 0)
                ?.invoke(activity) ?: return@runCatching
            val strippedIds = HashSet<Int>(8)
            collectViewsFromPanel(
                panel = panel,
                act = activity,
                strippedIds = strippedIds,
                counter = counter,
                savedRoots = null,
                removeChildren = removeChildren
            )
            if (clearAdapter && activity.isDestroyed) {
                clearPanelAdapterAndDetachedVp(panel, activity)
            }
        }
    }

    /**
     * Wave 4 (v3.4.0) 核心外科手术：在 400ms 碎树后约 600ms 补刀，
     * 精准切断已销毁非保护 Activity（如 UltraDetailActivity / DetailActivity / AnnieXHostActivity）
     * 及其最多 3 层（depth=0->1->2）专属业务子对象（含已初始化的 kotlin.Lazy 包装）持有的
     * View/Drawable/Bitmap/Adapter/ViewBinding 强引用；
     * 使用 IdentityHashMap 防环、maxChildren=64、零集合 clear、绝不触碰系统框架与第三方模块静态根。
     */
    private fun severDeadActivityBusinessViewRefs(act: Activity, cl: ClassLoader) {
        if (!act.isDestroyed) return
        if (act === foregroundActivityRef?.get()) return
        if (!isStripEligibleOnDestroy(act) || isProtectedSafeActivity(act)) return

        val cache = getTrimTargetCache(cl)
        val visited = IdentityHashMap<Any, Boolean>(64)
        visited[act] = true
        val processedChildren = intArrayOf(0)
        val maxChildren = 64

        severBusinessOwnerRecursive(
            owner = act,
            deadAct = act,
            cache = cache,
            visited = visited,
            depth = 0,
            maxDepth = 2,
            processedChildren = processedChildren,
            maxChildren = maxChildren,
            isFragment = false
        )

        if (!act.isChangingConfigurations) {
            runCatching {
                val store = findCachedMethod(getViewModelStoreMethodCache, act.javaClass, "getViewModelStore", 0)
                    ?.invoke(act)
                if (store != null) {
                    findCachedMethod(vmStoreClearMethodCache, store.javaClass, "clear", 0)?.invoke(store)
                }
            }
        }
    }

    private fun severBusinessOwnerRecursive(
        owner: Any,
        deadAct: Activity,
        cache: TrimTargetCache,
        visited: IdentityHashMap<Any, Boolean>,
        depth: Int,
        maxDepth: Int,
        processedChildren: IntArray,
        maxChildren: Int,
        isFragment: Boolean
    ) {
        runCatching {
            if (isFragment) {
                clearDestroyedFragmentFrameworkViews(owner, deadAct, cache)
            }
            forEachBusinessField(owner) { field ->
                val raw = field.get(owner) ?: return@forEachBusinessField
                if (depth > 0 && raw === deadAct) {
                    runCatching { field.set(owner, null) }
                    return@forEachBusinessField
                }

                // 穿透已初始化的 kotlin.Lazy；严禁对未初始化 Lazy 触发 .value
                val isLazyField = raw is Lazy<*>
                val value = if (isLazyField) {
                    if (!raw.isInitialized()) return@forEachBusinessField
                    runCatching { raw.value }.getOrNull() ?: return@forEachBusinessField
                } else {
                    raw
                }

                if (depth > 0 && value === deadAct) {
                    runCatching { field.set(owner, null) }
                    return@forEachBusinessField
                }

                val valClsName = value.javaClass.name
                if (isForbiddenTargetClass(valClsName)) return@forEachBusinessField
                if (value is Collection<*> || value is Map<*, *>) return@forEachBusinessField

                if (isDirectViewOrUiAsset(value, valClsName)) {
                    if (value is View) {
                        val ownerAct = unwrapActivity(value.context)
                        if (value.isAttachedToWindow || (ownerAct != null && ownerAct !== deadAct)) return@forEachBusinessField
                        if (visited.put(value, true) == null) {
                            stripViewTreeRecursive(value, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                        }
                    }
                    runCatching { field.set(owner, null) }
                    return@forEachBusinessField
                }

                if (depth >= maxDepth) return@forEachBusinessField
                if (isSharedSingletonOrRuntimeObject(value)) return@forEachBusinessField

                val childIsFrag = isHostFragment(value, cache)
                val isOwnedChild = childIsFrag || isOwnedBusinessChild(field.name, valClsName)
                if (isOwnedChild && processedChildren[0] < maxChildren && visited.put(value, true) == null) {
                    processedChildren[0]++
                    severBusinessOwnerRecursive(
                        owner = value,
                        deadAct = deadAct,
                        cache = cache,
                        visited = visited,
                        depth = depth + 1,
                        maxDepth = maxDepth,
                        processedChildren = processedChildren,
                        maxChildren = maxChildren,
                        isFragment = childIsFrag
                    )
                    runCatching { field.set(owner, null) }
                } else if (isLazyField && isOwnedChild) {
                    runCatching { field.set(owner, null) }
                }
            }
        }
    }

    private fun clearDestroyedFragmentFrameworkViews(
        fragment: Any,
        deadAct: Activity,
        cache: TrimTargetCache
    ) {
        if (!deadAct.isDestroyed) return
        val fragCls = cache.hostFragmentCls ?: return
        if (!fragCls.isInstance(fragment)) return

        var viewClearedOrNull = false
        runCatching {
            val f = cache.fragmentMViewField ?: return@runCatching
            val v = f.get(fragment) as? View
            if (v == null) {
                viewClearedOrNull = true
            } else if (!v.isAttachedToWindow || unwrapActivity(v.context) === deadAct) {
                stripViewTreeRecursive(v, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                f.set(fragment, null)
                viewClearedOrNull = true
            }
        }
        runCatching {
            val f = cache.fragmentMContainerField ?: return@runCatching
            val v = f.get(fragment) as? View ?: return@runCatching
            if (!v.isAttachedToWindow || unwrapActivity(v.context) === deadAct) {
                f.set(fragment, null)
            }
        }
        if (viewClearedOrNull) {
            runCatching {
                val f = cache.fragmentMViewLifecycleOwnerField ?: return@runCatching
                if (f.get(fragment) != null) {
                    f.set(fragment, null)
                }
            }
        }
    }

    private inline fun forEachBusinessField(owner: Any, action: (Field) -> Unit) {
        var curCls: Class<*>? = owner.javaClass
        var depth = 0
        while (curCls != null && depth < 8) {
            val clsName = curCls.name
            if (isSystemOrFrameworkClass(clsName) || isForbiddenTargetClass(clsName)) {
                break
            }
            val fields = getCachedBusinessFields(curCls)
            for (i in fields.indices) {
                runCatching { action(fields[i]) }
            }
            curCls = curCls.superclass
            depth++
        }
    }

    private fun getCachedBusinessFields(cls: Class<*>): List<Field> {
        businessFieldsCache[cls]?.let { return it }
        val resolved = runCatching {
            cls.declaredFields.mapNotNull { field ->
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) return@mapNotNull null
                if (isForbiddenTargetClass(field.type.name)) return@mapNotNull null
                runCatching { field.isAccessible = true }
                field
            }
        }.getOrDefault(emptyList())
        businessFieldsCache.putIfAbsent(cls, resolved)
        return resolved
    }

    private fun isSystemOrFrameworkClass(clsName: String): Boolean {
        return clsName.startsWith("android.") ||
            clsName.startsWith("androidx.") ||
            clsName.startsWith("java.") ||
            clsName.startsWith("javax.") ||
            clsName.startsWith("kotlin.") ||
            clsName.startsWith("kotlinx.") ||
            clsName.startsWith("dalvik.") ||
            clsName.startsWith("sun.") ||
            clsName.startsWith("com.android.")
    }

    private fun isForbiddenTargetClass(clsName: String): Boolean {
        return clsName.startsWith("Yue.") || clsName.startsWith("com.dyclean.")
    }

    private fun isSharedSingletonOrRuntimeObject(value: Any): Boolean {
        return value is Application ||
            value is Context ||
            value is Handler ||
            value is Looper ||
            value is Thread ||
            value is ClassLoader ||
            value is Executor
    }

    private fun isDirectViewOrUiAsset(value: Any, clsName: String): Boolean {
        if (value is View || value is Drawable || value is Bitmap || value is WebView) return true
        return clsName.contains("Adapter") || clsName.contains("ViewBinding")
    }

    private fun isHostFragment(value: Any, cache: TrimTargetCache): Boolean {
        val fragCls = cache.hostFragmentCls ?: return false
        return fragCls.isInstance(value)
    }

    private fun isOwnedBusinessChild(fieldName: String, clsName: String): Boolean {
        if (isSystemOrFrameworkClass(clsName) || isForbiddenTargetClass(clsName)) return false
        if (clsName.contains("UltraDetailFeedContextImpl") ||
            clsName.contains("UltraDetailFeedPanel") ||
            clsName.contains("AbsUltraFeedPanel") ||
            clsName.contains("BaseListFragmentPanel") ||
            clsName.contains("DetailFragmentPanel") ||
            clsName.contains("PageStateContextComponent") ||
            clsName.contains("FragmentComponentDispatcher") ||
            clsName.contains("ActivityComponentDispatcher") ||
            clsName.contains("AbsUltraDetailFeedComponent") ||
            clsName.contains("FeedPanel") ||
            clsName.contains("ViewBinding")
        ) {
            return true
        }
        if (clsName.contains("Manager") ||
            clsName.contains("Service") ||
            clsName.contains("Engine") ||
            clsName.contains("Player") ||
            clsName.contains("Pool") ||
            clsName.contains("Client") ||
            clsName.contains("Singleton")
        ) {
            return false
        }
        return clsName.contains("Binding") ||
            clsName.contains("Presenter") ||
            clsName.contains("ViewHolder") ||
            clsName.contains("Controller") ||
            clsName.contains("Panel") ||
            clsName.contains("Adapter") ||
            clsName.contains("Delegate") ||
            fieldName.contains("Binding", ignoreCase = true) ||
            fieldName.contains("Presenter", ignoreCase = true) ||
            fieldName.contains("ViewHolder", ignoreCase = true) ||
            fieldName.contains("Controller", ignoreCase = true) ||
            fieldName.contains("Panel", ignoreCase = true) ||
            fieldName.contains("Adapter", ignoreCase = true) ||
            fieldName.contains("Delegate", ignoreCase = true)
    }

    private fun clearImmLeakedActivityRefs(destroyedActivity: Activity) {
        runCatching {
            val imm = destroyedActivity.getSystemService(Context.INPUT_METHOD_SERVICE) ?: return
            val immCls = imm.javaClass
            listOf("mCurRootView", "mServedView", "mNextServedView", "mLastServedView").forEach { fieldName ->
                runCatching {
                    val f = XposedHelpers.findFieldIfExists(immCls, fieldName) ?: return@runCatching
                    val v = f.get(imm) as? View ?: return@runCatching
                    if (unwrapActivity(v.context) === destroyedActivity) {
                        f.set(imm, null)
                    }
                }
            }
        }
    }

    private fun stripViewTreeRecursive(
        view: View,
        depth: Int,
        strippedCounter: IntArray,
        removeChildren: Boolean
    ) {
        if (depth > 36 || strippedCounter[0] > 12000) return
        strippedCounter[0]++

        runCatching {
            view.setOnClickListener(null)
            view.setOnLongClickListener(null)
            view.setOnTouchListener(null)
        }

        if (view is WebView) {
            destroyWebViewSafely(view)
            return
        }

        val clsName = view.javaClass.name

        if (view is ImageView) {
            runCatching { view.setImageDrawable(null) }
            // 关键：Fresco DraweeView / SmartImageView 必须断开 Controller 才能释放 libc_malloc 里的 Native Bitmap
            if (clsName.contains("Drawee", ignoreCase = true) ||
                clsName.contains("SmartImage", ignoreCase = true) ||
                clsName.contains("Fresco", ignoreCase = true)
            ) {
                runCatching {
                    findCachedMethod(setControllerMethodCache, view.javaClass, "setController", 1)
                        ?.invoke(view, null)
                }
            }
        }

        // 解绑 RecyclerView（含 AndroidX / Support 版本）的 Adapter 与 RecycledViewPool
        if (clsName.contains("RecyclerView")) {
            runCatching {
                findCachedMethod(setAdapterMethodCache, view.javaClass, "setAdapter", 1)
                    ?.invoke(view, null)
            }
            runCatching {
                val pool = findCachedMethod(getRecycledViewPoolMethodCache, view.javaClass, "getRecycledViewPool", 0)
                    ?.invoke(view)
                if (pool != null) {
                    findCachedMethod(poolClearMethodCache, pool.javaClass, "clear", 0)?.invoke(pool)
                }
            }
        }

        // 关键：解绑抖音 VerticalViewPager / ViewPager / ViewPager2，瞬间斩断整片视频流 Fragment 视图树
        if (clsName.contains("ViewPager")) {
            runCatching {
                findCachedMethod(setAdapterMethodCache, view.javaClass, "setAdapter", 1)
                    ?.invoke(view, null)
            }
            runCatching {
                findCachedMethod(clearOnPageChangeMethodCache, view.javaClass, "clearOnPageChangeListeners", 0)
                    ?.invoke(view)
            }
            if (removeChildren && !view.isAttachedToWindow) {
                clearViewPagerItemsSafely(view, depth, strippedCounter)
            }
        }

        // 解绑离屏 Lynx / Bullet / AnnieX 卡片容器，释放关联 QuickJS 堆与渲染纹理
        if (removeChildren && (
                clsName.contains("LynxView") ||
                    clsName.contains("BulletContainer") ||
                    (clsName.contains("AnnieX") && clsName.contains("View"))
                )
        ) {
            runCatching {
                findCachedMethod(destroyMethodCache, view.javaClass, "destroy", 0)?.invoke(view)
            }
        }

        if (view is ViewGroup) {
            val childCount = view.childCount
            for (i in childCount - 1 downTo 0) {
                val child = runCatching { view.getChildAt(i) }.getOrNull() ?: continue
                stripViewTreeRecursive(child, depth + 1, strippedCounter, removeChildren)
            }
            if (removeChildren) {
                runCatching { view.removeAllViews() }
            }
        }

        if (removeChildren) {
            runCatching { view.background = null }
        }
    }

    private fun isMainHostActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        val simple = activity.javaClass.simpleName
        return simple.equals("MainActivity", ignoreCase = true) ||
            name.endsWith(".main.MainActivity") ||
            name.contains(".splash.") ||
            simple.contains("Splash", ignoreCase = true)
    }

    private fun isStripEligibleOnDestroy(activity: Activity): Boolean {
        val name = activity.javaClass.name
        if (name.startsWith("com.dyclean.searchmid")) return false
        if (isMainHostActivity(activity)) return false
        if (name in STRIP_ELIGIBLE_DESTROY_CLASSES) return true
        return !isProtectedSafeActivity(activity)
    }

    /**
     * 治理 MainActivity 下积压的数千游离 detached View：
     * 1. 清空活跃宿主页面内各 RecyclerView 的离屏 RecycledViewPool（绝不碰可见子 View 或 Adapter）；
     * 2. 在 41.5.0（410501）下安全裁剪首页 VerticalViewPager 的 X.118s 离屏缓存池（LIZJ 与退后台时的 LJIIL），
     *    严格只移除 !isAttachedToWindow && parent == null 的离屏 View，绝不触碰 X.118s.LJIIJ。
     */
    private fun clearMainActivityRecycledViewPoolsSafely(isBackground: Boolean = false) {
        runOnMainThread {
            val act = mainActivityRef?.get() ?: return@runOnMainThread
            if (act.isFinishing || act.isDestroyed) return@runOnMainThread
            val root = act.window?.decorView ?: act.findViewById<View>(android.R.id.content) ?: return@runOnMainThread
            val visited = intArrayOf(0)
            val prunedFeedViews = intArrayOf(0)
            clearRecyclerViewPoolsRecursive(
                view = root,
                depth = 0,
                visitedCounter = visited,
                isBackground = isBackground,
                prunedFeedViews = prunedFeedViews
            )
            if (prunedFeedViews[0] > 0) {
                HostRuntime.log(
                    LogLevel.INFO,
                    "LEAK",
                    "首页 Feed 离屏缓存裁剪",
                    "模式=${if (isBackground) "退后台" else "前台"} | 裁剪=${prunedFeedViews[0]}"
                )
            }
            // 退后台时同步清空后台二级页（SearchResultActivity / DetailActivity 等）离屏 RecycledViewPool，绝不销毁页面
            if (isBackground) {
                val fg = foregroundActivityRef?.get()
                val bgTargets = synchronized(stackLock) {
                    pruneDeadReferencesLocked()
                    nestedStack.mapNotNull { it.get() }.filter {
                        it !== act && it !== fg && !it.isFinishing && !it.isDestroyed
                    }
                }
                bgTargets.forEach { bgAct ->
                    runCatching {
                        val bgRoot = bgAct.window?.decorView ?: bgAct.findViewById<View>(android.R.id.content)
                            ?: return@runCatching
                        clearRecyclerViewPoolsRecursive(
                            view = bgRoot,
                            depth = 0,
                            visitedCounter = intArrayOf(0),
                            isBackground = true,
                            prunedFeedViews = intArrayOf(0)
                        )
                    }
                }
            }
        }
    }

    private fun clearRecyclerViewPoolsRecursive(
        view: View,
        depth: Int,
        visitedCounter: IntArray,
        isBackground: Boolean,
        prunedFeedViews: IntArray
    ) {
        if (depth > 32 || visitedCounter[0] > 6000) return
        visitedCounter[0]++
        val viewClsName = view.javaClass.name
        if (viewClsName.contains("RecyclerView")) {
            runCatching {
                val pool = findCachedMethod(getRecycledViewPoolMethodCache, view.javaClass, "getRecycledViewPool", 0)
                    ?.invoke(view)
                if (pool != null) {
                    findCachedMethod(poolClearMethodCache, pool.javaClass, "clear", 0)?.invoke(pool)
                }
            }
        }
        if (isDouyin41501() && viewClsName.contains("VerticalViewPager")) {
            runCatching {
                val adapter = findCachedMethod(pagerGetAdapterMethodCache, view.javaClass, "getAdapter", 0)
                    ?.invoke(view) ?: return@runCatching
                val poolField = findCachedAdapterPoolField(adapter.javaClass) ?: return@runCatching
                val poolObj = poolField.get(adapter) ?: return@runCatching
                if (poolObj.javaClass.name != "X.118s") return@runCatching

                val lizjField = findCachedField(feedPoolLIZJFieldCache, poolObj.javaClass, "LIZJ")
                val lizjArr = lizjField?.get(poolObj) as? Array<*>
                if (lizjArr != null) {
                    val keepCount = if (isBackground) 0 else 1
                    for (bucket in lizjArr) {
                        val list = bucket as? LinkedList<*> ?: continue
                        if (list.size <= keepCount) continue
                        val it = list.iterator()
                        while (list.size > keepCount && it.hasNext()) {
                            val item = it.next()
                            if (item is View && !item.isAttachedToWindow && item.parent == null) {
                                it.remove()
                                prunedFeedViews[0]++
                            }
                        }
                    }
                }

                if (isBackground) {
                    val ljiilField = findCachedField(feedPoolLJIILFieldCache, poolObj.javaClass, "LJIIL")
                    val sparse = ljiilField?.get(poolObj) as? SparseArray<*>
                    if (sparse != null && sparse.size() > 0) {
                        for (idx in sparse.size() - 1 downTo 0) {
                            val item = sparse.valueAt(idx)
                            if (item is View && !item.isAttachedToWindow && item.parent == null) {
                                sparse.removeAt(idx)
                                prunedFeedViews[0]++
                            }
                        }
                    }
                }
            }
        }
        if (view is ViewGroup) {
            val childCount = view.childCount
            for (i in 0 until childCount) {
                val child = runCatching { view.getChildAt(i) }.getOrNull() ?: continue
                clearRecyclerViewPoolsRecursive(child, depth + 1, visitedCounter, isBackground, prunedFeedViews)
            }
        }
    }

    private fun isProtectedSafeActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        val simple = activity.javaClass.simpleName
        if (name.startsWith("com.dyclean.searchmid")) return true
        if (simple.equals("MainActivity", ignoreCase = true) ||
            name.endsWith(".main.MainActivity") ||
            name.contains(".splash.") ||
            simple.contains("Splash", ignoreCase = true) ||
            simple.contains("SettingNewVersion", ignoreCase = true) ||
            simple.contains("SettingActivity", ignoreCase = true) ||
            name.contains(".im.") ||
            simple.contains("ChatRoom", ignoreCase = true) ||
            simple.contains("Conversation", ignoreCase = true) ||
            name.contains(".login.") ||
            name.contains(".account.") ||
            simple.contains("Login", ignoreCase = true) ||
            simple.contains("Pay", ignoreCase = true) ||
            simple.contains("Cashier", ignoreCase = true) ||
            simple.contains("Wallet", ignoreCase = true) ||
            simple.contains("Record", ignoreCase = true) ||
            simple.contains("Publish", ignoreCase = true) ||
            simple.contains("Edit", ignoreCase = true) ||
            simple.contains("Camera", ignoreCase = true) ||
            simple.contains("Permission", ignoreCase = true)
        ) {
            return true
        }
        return false
    }

    /**
     * v2.9.0 全面扩大二级套娃栈追踪：除核心受保护页面（首页/私信/登录/支付/拍摄发布/设置）外，
     * 所有二级消费页（搜索/详情/图文/个人主页/音乐/话题/合集/直播等）全部纳入栈深裁剪，
     * 彻底杜绝 13 个历史 Activity + 47,415 个 Views 堆死 569MB Native 内存！
     */
    private fun isTrackableNestedActivity(activity: Activity): Boolean {
        if (isProtectedSafeActivity(activity)) return false
        val name = activity.javaClass.name
        if (name.startsWith(SEARCH_ACTIVITY_PREFIX) || name in EXACT_NESTED_CLASSES) return true
        return name.contains("UserProfile", ignoreCase = true) ||
            name.contains("Profile", ignoreCase = true) ||
            name.contains("DetailActivity", ignoreCase = true) ||
            name.contains("MusicDetail", ignoreCase = true) ||
            name.contains("ChallengeDetail", ignoreCase = true) ||
            name.contains("MixDetail", ignoreCase = true) ||
            name.contains("LivePlay", ignoreCase = true) ||
            name.contains("Comment", ignoreCase = true) ||
            name.contains("Photo", ignoreCase = true)
    }

    private fun pushOrMoveToTop(activity: Activity) {
        synchronized(stackLock) {
            pruneDeadReferencesLocked()
            val it = nestedStack.iterator()
            while (it.hasNext()) {
                if (it.next().get() === activity) {
                    it.remove()
                }
            }
            nestedStack.add(WeakReference(activity))
        }
    }

    private fun removeFromStack(activity: Activity) {
        synchronized(stackLock) {
            val it = nestedStack.iterator()
            while (it.hasNext()) {
                val item = it.next().get()
                if (item == null || item === activity || item.isFinishing || item.isDestroyed) {
                    it.remove()
                }
            }
        }
    }

    private fun pruneDeadReferences(): Int {
        synchronized(stackLock) {
            pruneDeadReferencesLocked()
            return nestedStack.size
        }
    }

    private fun pruneDeadReferencesLocked() {
        val it = nestedStack.iterator()
        while (it.hasNext()) {
            val act = it.next().get()
            if (act == null || act.isFinishing || act.isDestroyed) {
                it.remove()
            }
        }
    }

    private fun currentStackDepth(): Int = pruneDeadReferences()

    private fun trimNestedStackIfNeeded(maxKeepOverride: Int? = null) {
        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.trimStackEnabled) return
        val maxKeep = (maxKeepOverride ?: cfg.maxNestedStackDepth).coerceIn(2, 5)
        val fg = foregroundActivityRef?.get()

        val toFinish = mutableListOf<Activity>()
        var remaining: Int
        synchronized(stackLock) {
            pruneDeadReferencesLocked()
            while (nestedStack.size > maxKeep) {
                var candidateIdx = -1
                for (i in nestedStack.indices) {
                    val act = nestedStack[i].get()
                    if (act != null && act !== fg && !act.isFinishing && !act.isDestroyed && !isProtectedSafeActivity(act)) {
                        candidateIdx = i
                        break
                    }
                }
                if (candidateIdx < 0) break
                val target = nestedStack.removeAt(candidateIdx).get()
                if (target != null) {
                    toFinish.add(target)
                }
            }
            remaining = nestedStack.size
        }

        toFinish.forEach { oldAct ->
            runCatching {
                if (!oldAct.isFinishing && !oldAct.isDestroyed && oldAct !== foregroundActivityRef?.get()) {
                    oldAct.finish()
                    HostRuntime.recordActivityTrimmed(oldAct.javaClass.simpleName, remaining)
                }
            }.onFailure { err ->
                HostRuntime.recordError("LEAK", "裁剪旧套娃页失败: ${oldAct.javaClass.simpleName}", err)
            }
        }
    }

    /** 高压水位触发时，若后台套娃栈仍 > 2 层，则额外裁剪最老的 1 层旧套娃页 */
    private fun trimOldestOneIfBackgroundExceedsTwo() {
        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.trimStackEnabled) return
        val fg = foregroundActivityRef?.get()
        var target: Activity? = null
        var remaining = 0
        synchronized(stackLock) {
            pruneDeadReferencesLocked()
            val bgCandidates = nestedStack.mapNotNull { it.get() }.filter {
                it !== fg && !it.isFinishing && !it.isDestroyed && !isProtectedSafeActivity(it)
            }
            if (bgCandidates.size > 2) {
                val oldest = bgCandidates.first()
                val it = nestedStack.iterator()
                while (it.hasNext()) {
                    if (it.next().get() === oldest) {
                        it.remove()
                        target = oldest
                        break
                    }
                }
            }
            remaining = nestedStack.size
        }
        target?.let { oldAct ->
            runCatching {
                if (!oldAct.isFinishing && !oldAct.isDestroyed && oldAct !== foregroundActivityRef?.get()) {
                    oldAct.finish()
                    HostRuntime.recordActivityTrimmed(oldAct.javaClass.simpleName, remaining)
                }
            }.onFailure { err ->
                HostRuntime.recordError("LEAK", "高压线裁剪旧套娃页失败: ${oldAct.javaClass.simpleName}", err)
            }
        }
    }

    // ------------------------------------------------------------------
    // 3.5 二级页返回主页专项清场 + Yue.* 死对象精准止血 + 原生死 LiveData 观察者清理
    // ------------------------------------------------------------------

    /**
     * 一次性轻量 Hook View.setOnClickListener 捕获 com.yuexin.panel (Yue.*) 的 ClassLoader，
     * 命中后立即 unhook() 自动卸载，后续零开销。
     */
    private fun installYueClassLoaderFinder() {
        if (!yueFinderInstalled.compareAndSet(false, true)) return
        runCatching {
            val unhook = XposedHelpers.findAndHookMethod(
                View::class.java,
                "setOnClickListener",
                View.OnClickListener::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val listener = param.args?.firstOrNull() ?: return
                        val cls = listener.javaClass
                        if (cls.name.startsWith("Yue.")) {
                            cls.classLoader?.let { yueCl ->
                                yueClassLoaderRef = WeakReference(yueCl)
                            }
                            yueFinderUnhook?.let { runCatching { it.unhook() } }
                            yueFinderUnhook = null
                        }
                    }
                }
            )
            yueFinderUnhook = unhook
        }
    }

    private fun resolveYueClassLoader(): ClassLoader? {
        yueClassLoaderRef?.get()?.let { return it }
        val app = HostRuntime.appContext as? Application ?: return null
        return runCatching {
            val f = XposedHelpers.findFieldIfExists(Application::class.java, "mActivityLifecycleCallbacks")
                ?: return null
            val list = f.get(app) as? List<*> ?: return null
            for (item in list) {
                val cls = item?.javaClass ?: continue
                if (cls.name.startsWith("Yue.")) {
                    val loader = cls.classLoader
                    if (loader != null) {
                        yueClassLoaderRef = WeakReference(loader)
                        return loader
                    }
                }
            }
            null
        }.getOrNull()
    }

    /**
     * 从搜索/详情/个人页/图文流返回主页 650ms 后执行专项清场，避免返回主页仍长期挂着数百 MB 死资源。
     */
    private fun schedulePageReturnTrimIfBackHome(
        app: Application,
        cl: ClassLoader,
        destroyedName: String,
        noActiveSearch: Boolean
    ) {
        val appRef = WeakReference(app)
        mainHandler.postDelayed({
            runCatching {
                val cfg = HostRuntime.config
                if (!cfg.leakGuardEnabled || !cfg.heapAutoTrimEnabled) return@runCatching
                if (startedActivityCount.get() <= 0) return@runCatching
                val fg = foregroundActivityRef?.get() ?: return@runCatching
                if (!isMainHostActivity(fg)) return@runCatching
                val now = System.currentTimeMillis()
                val prev = lastPageReturnTrimAt.get()
                if (now - prev < PAGE_RETURN_TRIM_COOLDOWN_MS) return@runCatching
                if (!lastPageReturnTrimAt.compareAndSet(prev, now)) return@runCatching

                val hostApp = appRef.get() ?: return@runCatching
                cleanYuePluginDeadRefsSafely(aggressive = true)
                cleanHostDeadLiveDataObserversSafely(cl)
                clearFrescoCachesSafely(cl, clearAll = true)
                trimLynxMemorySafely(cl, aggressive = true)
                clearNitaCacheExplicitly(cl)
                cancelVideoPreloadsSafely(cl)
                clearMainActivityRecycledViewPoolsSafely(isBackground = false)
                if (noActiveSearch && isDouyin41501()) {
                    runCatching {
                        val cls = XposedHelpers.findClassIfExists(OBF_415_SEARCH_BULLET_POOL, cl) ?: return@runCatching
                        val m = XposedHelpers.findMethodExactIfExists(cls, "LJ") ?: return@runCatching
                        if (m.returnType == Void.TYPE) m.invoke(null)
                    }
                }
                val simpleFrom = destroyedName.substringAfterLast('.')
                backgroundWorker.execute {
                    runCatching {
                        ExtremeMemSlimmer.triggerExtremeShrink(
                            "退出二级页返回主页专项收缩($simpleFrom)",
                            deep = true,
                            includeHotRxp = false
                        )
                    }
                }
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "退出二级页返回主页专项清场",
                    "来源=$simpleFrom | noActiveSearch=$noActiveSearch"
                )
            }
        }, 650L)
    }

    private fun getFindLoadedClassMethod(): Method? {
        if (findLoadedClassResolved.compareAndSet(false, true)) {
            findLoadedClassMethod = runCatching {
                ClassLoader::class.java.getDeclaredMethod("findLoadedClass", String::class.java).apply {
                    isAccessible = true
                }
            }.getOrNull()
        }
        return findLoadedClassMethod
    }

    private fun isYueUiOrContainerType(t: Class<*>, allowYueSingleton: Boolean): Boolean {
        if (t.isPrimitive || t == String::class.java) return false
        val tn = t.name
        if (tn.contains("WeakHashMap") || tn.contains("EnumMap")) return false
        if (allowYueSingleton && tn.startsWith("Yue.")) return true
        return Activity::class.java.isAssignableFrom(t) ||
            Context::class.java.isAssignableFrom(t) ||
            View::class.java.isAssignableFrom(t) ||
            (t.isArray && !t.componentType!!.isPrimitive && (
                View::class.java.isAssignableFrom(t.componentType!!) ||
                    Activity::class.java.isAssignableFrom(t.componentType!!) ||
                    Context::class.java.isAssignableFrom(t.componentType!!)
                )) ||
            java.util.Map::class.java.isAssignableFrom(t) ||
            java.util.Collection::class.java.isAssignableFrom(t) ||
            SparseArray::class.java.isAssignableFrom(t)
    }

    private fun getYueCandidateStaticFields(cls: Class<*>): List<Field> {
        val cn = cls.name
        yueStaticFieldsCache[cn]?.let { return it }
        val resolved = runCatching {
            cls.declaredFields.mapNotNull { f ->
                if (!Modifier.isStatic(f.modifiers)) return@mapNotNull null
                if (!isYueUiOrContainerType(f.type, allowYueSingleton = true)) return@mapNotNull null
                runCatching { f.isAccessible = true }
                f
            }
        }.getOrDefault(emptyList())
        yueStaticFieldsCache.putIfAbsent(cn, resolved)
        return resolved
    }

    private fun getYueCandidateInstanceFields(cls: Class<*>): List<Field> {
        val cn = cls.name
        yueInstanceFieldsCache[cn]?.let { return it }
        val resolved = runCatching {
            val out = ArrayList<Field>(8)
            var cur: Class<*>? = cls
            var depth = 0
            while (cur != null && depth < 3) {
                if (!cur.name.startsWith("Yue.")) break
                cur.declaredFields.forEach { f ->
                    if (Modifier.isStatic(f.modifiers)) return@forEach
                    if (!isYueUiOrContainerType(f.type, allowYueSingleton = false)) return@forEach
                    runCatching { f.isAccessible = true }
                    out.add(f)
                }
                cur = cur.superclass
                depth++
            }
            out
        }.getOrDefault(emptyList())
        yueInstanceFieldsCache.putIfAbsent(cn, resolved)
        return resolved
    }

    private fun stripYueDeadUiAsset(obj: Any?, fgAct: Activity?) {
        if (obj == null) return
        if (obj is View) {
            if (!obj.isAttachedToWindow) {
                val ownerAct = unwrapActivity(obj.context)
                if (ownerAct == null || (ownerAct.isDestroyed && ownerAct !== fgAct)) {
                    stripViewTreeRecursive(obj, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                }
            }
            return
        }
        val cn = obj.javaClass.name
        if (isSystemOrFrameworkClass(cn) || obj is String || obj is Number || obj is Boolean) return
        val fields = getCachedBusinessFields(obj.javaClass)
        var checked = 0
        for (f in fields) {
            if (checked >= 8) break
            checked++
            val v = runCatching { f.get(obj) }.getOrNull() ?: continue
            if (v is View && !v.isAttachedToWindow) {
                val ownerAct = unwrapActivity(v.context)
                if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) {
                    stripViewTreeRecursive(v, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                }
            }
        }
    }

    /**
     * 针对全量 144 个 Yue.* (com.yuexin.panel) 静态容器类执行死对象外科止血：
     * - 通过 ClassLoader.findLoadedClass 仅访问已加载类，绝不触发 <clinit>；
     * - 绝不删除任何配置项、字符串、续火/语音/评论设置或活跃/附着中 View 与 Application Context；
     * - 必删关联已销毁 Activity (state==2) 的僵尸条目（顺手拆离屏 View DraweeController）；
     * - aggressive && size > 4 时清除超出 4 条的纯离屏旧条目 (state==1)。
     */
    private fun cleanYuePluginDeadRefsSafely(aggressive: Boolean) {
        val yueCl = resolveYueClassLoader() ?: return
        val findLoaded = getFindLoadedClassMethod() ?: return
        val fgAct = foregroundActivityRef?.get()
        var loadedCls = 0
        var deadCnt = 0
        var detCnt = 0

        fun isImmutableContainerName(clsName: String): Boolean {
            return clsName.contains("Unmodifiable") ||
                clsName.contains("Empty") ||
                clsName.contains("Singleton") ||
                clsName.contains("Immutable") ||
                clsName.contains("Arrays\$ArrayList")
        }

        fun cleanMutableMap(rawMap: MutableMap<*, *>) {
            val mName = rawMap.javaClass.name
            if (isImmutableContainerName(mName) || mName.contains("WeakHashMap") || mName.contains("EnumMap")) return
            val doClean: () -> Unit = {
                if (rawMap.isNotEmpty()) {
                    val it1 = rawMap.entries.iterator()
                    while (it1.hasNext()) {
                        val entry = it1.next()
                        val v = entry.value
                        val k = entry.key
                        val st = maxOf(
                            classifyYueEntryState(v, fgAct),
                            classifyYueEntryState(k, fgAct)
                        )
                        if (st == 2) {
                            stripYueDeadUiAsset(v, fgAct)
                            stripYueDeadUiAsset(k, fgAct)
                            runCatching { it1.remove() }
                            deadCnt++
                        }
                    }
                    if (aggressive && rawMap.size > YUE_KEEP_DETACHED_CAP) {
                        val it2 = rawMap.entries.iterator()
                        while (rawMap.size > YUE_KEEP_DETACHED_CAP && it2.hasNext()) {
                            val entry = it2.next()
                            val v = entry.value
                            val k = entry.key
                            val st = maxOf(
                                classifyYueEntryState(v, fgAct),
                                classifyYueEntryState(k, fgAct)
                            )
                            if (st == 1) {
                                stripYueDeadUiAsset(v, fgAct)
                                runCatching { it2.remove() }
                                detCnt++
                            }
                        }
                    }
                }
            }
            if (mName.contains("Synchronized")) {
                synchronized(rawMap) { doClean() }
            } else {
                doClean()
            }
        }

        fun cleanMutableCollection(col: MutableCollection<*>) {
            val cName = col.javaClass.name
            if (isImmutableContainerName(cName)) return
            val doClean: () -> Unit = {
                if (col.isNotEmpty()) {
                    val it1 = col.iterator()
                    while (it1.hasNext()) {
                        val item = it1.next()
                        if (classifyYueEntryState(item, fgAct) == 2) {
                            stripYueDeadUiAsset(item, fgAct)
                            runCatching { it1.remove() }
                            deadCnt++
                        }
                    }
                    if (aggressive && col.size > YUE_KEEP_DETACHED_CAP) {
                        val it2 = col.iterator()
                        while (col.size > YUE_KEEP_DETACHED_CAP && it2.hasNext()) {
                            val item = it2.next()
                            if (classifyYueEntryState(item, fgAct) == 1) {
                                stripYueDeadUiAsset(item, fgAct)
                                runCatching { it2.remove() }
                                detCnt++
                            }
                        }
                    }
                }
            }
            if (cName.contains("Synchronized")) {
                synchronized(col) { doClean() }
            } else {
                doClean()
            }
        }

        val visitedSingletons = IdentityHashMap<Any, Boolean>(32)

        fun cleanHolderField(owner: Any?, f: Field, allowSingletonDescend: Boolean) {
            runCatching {
                val raw = f.get(owner) ?: return@runCatching
                when {
                    raw is Activity -> {
                        if (raw.isDestroyed && raw !== fgAct) {
                            f.set(owner, null)
                            deadCnt++
                        }
                    }
                    raw is View -> {
                        if (!raw.isAttachedToWindow) {
                            val ownerAct = unwrapActivity(raw.context)
                            if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) {
                                stripViewTreeRecursive(raw, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                                f.set(owner, null)
                                deadCnt++
                            }
                        }
                    }
                    raw is Context -> {
                        if (raw !is Application) {
                            val ownerAct = unwrapActivity(raw)
                            if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) {
                                f.set(owner, null)
                                deadCnt++
                            }
                        }
                    }
                    raw is Array<*> -> {
                        for (idx in raw.indices) {
                            val elem = raw[idx] ?: continue
                            val st = classifyYueEntryState(elem, fgAct)
                            if (st == 2) {
                                stripYueDeadUiAsset(elem, fgAct)
                                @Suppress("UNCHECKED_CAST")
                                runCatching { (raw as Array<Any?>)[idx] = null }
                                deadCnt++
                            }
                        }
                    }
                    raw is MutableMap<*, *> -> cleanMutableMap(raw)
                    raw is MutableCollection<*> -> cleanMutableCollection(raw)
                    raw is SparseArray<*> -> {
                        if (raw.size() > 0) {
                            for (idx in raw.size() - 1 downTo 0) {
                                val elem = raw.valueAt(idx)
                                val st = classifyYueEntryState(elem, fgAct)
                                if (st == 2) {
                                    stripYueDeadUiAsset(elem, fgAct)
                                    raw.removeAt(idx)
                                    deadCnt++
                                } else if (aggressive && raw.size() > YUE_KEEP_DETACHED_CAP && st == 1) {
                                    stripYueDeadUiAsset(elem, fgAct)
                                    raw.removeAt(idx)
                                    detCnt++
                                }
                            }
                        }
                    }
                    allowSingletonDescend && raw.javaClass.name.startsWith("Yue.") -> {
                        if (visitedSingletons.put(raw, true) == null) {
                            val instFields = getYueCandidateInstanceFields(raw.javaClass)
                            for (inf in instFields) {
                                cleanHolderField(raw, inf, allowSingletonDescend = false)
                            }
                        }
                    }
                }
            }
        }

        for (clsName in YUE_ALL_STATIC_HOLDER_CLASSES) {
            val cls = runCatching { findLoaded.invoke(yueCl, clsName) as? Class<*> }.getOrNull() ?: continue
            loadedCls++
            val fields = getYueCandidateStaticFields(cls)
            for (f in fields) {
                cleanHolderField(null, f, allowSingletonDescend = true)
            }
        }

        val removed = deadCnt + detCnt
        if (removed > 0) {
            HostRuntime.log(
                LogLevel.HIT,
                "LEAK",
                "第三方缓存全量止血",
                "扫描已加载=${loadedCls}类 | 清理=$removed (deadAct=$deadCnt, detached=$detCnt)"
            )
        }
    }

    /**
     * 判定条目状态：
     * 2 = 关联 Activity 已销毁（必删）；
     * 1 = 关联 View 均已离屏（超出 4 条可删）；
     * 0 = 活跃或非 UI 配置对象（绝不碰）。
     */
    private fun classifyYueEntryState(obj: Any?, fgAct: Activity?): Int {
        if (obj == null) return 0
        if (obj is Activity) {
            return if (obj.isDestroyed && obj !== fgAct) 2 else 0
        }
        if (obj is Context) {
            if (obj is Application) return 0
            val ownerAct = unwrapActivity(obj)
            return if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) 2 else 0
        }
        if (obj is View) {
            val ownerAct = unwrapActivity(obj.context)
            if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) return 2
            return if (!obj.isAttachedToWindow) 1 else 0
        }
        if (obj is String || obj is Number || obj is Boolean || obj is Char ||
            obj is Map<*, *> || obj is Collection<*> || obj is Enum<*>
        ) {
            return 0
        }
        val clsName = obj.javaClass.name
        if (clsName.startsWith("java.") || clsName.startsWith("javax.") || clsName.startsWith("kotlin.")) {
            return 0
        }
        val fieldsChecked = intArrayOf(0)
        val viewStats = intArrayOf(0, 0) // [0]=totalViews, [1]=attachedViews
        val deadActFound = booleanArrayOf(false)
        scanYueObjectUiState(obj, fgAct, depth = 0, fieldsChecked = fieldsChecked, viewStats = viewStats, deadActFound = deadActFound)
        if (deadActFound[0]) return 2
        if (viewStats[0] > 0 && viewStats[1] == 0) return 1
        return 0
    }

    private fun scanYueObjectUiState(
        obj: Any,
        fgAct: Activity?,
        depth: Int,
        fieldsChecked: IntArray,
        viewStats: IntArray,
        deadActFound: BooleanArray
    ) {
        if (depth > 1 || fieldsChecked[0] >= 16 || deadActFound[0]) return
        var curCls: Class<*>? = obj.javaClass
        var hDepth = 0
        while (curCls != null && hDepth < 3 && fieldsChecked[0] < 16 && !deadActFound[0]) {
            val cn = curCls.name
            if (isSystemOrFrameworkClass(cn)) break
            val fields = getCachedBusinessFields(curCls)
            for (field in fields) {
                if (fieldsChecked[0] >= 16 || deadActFound[0]) break
                fieldsChecked[0]++
                val v = runCatching { field.get(obj) }.getOrNull() ?: continue
                when (v) {
                    is Activity -> if (v.isDestroyed && v !== fgAct) deadActFound[0] = true
                    is Context -> {
                        if (v !is Application) {
                            val ownerAct = unwrapActivity(v)
                            if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) {
                                deadActFound[0] = true
                            }
                        }
                    }
                    is View -> {
                        val ownerAct = unwrapActivity(v.context)
                        if (ownerAct != null && ownerAct.isDestroyed && ownerAct !== fgAct) {
                            deadActFound[0] = true
                        } else {
                            viewStats[0]++
                            if (v.isAttachedToWindow) viewStats[1]++
                        }
                    }
                    else -> {
                        if (depth == 0) {
                            val vcn = v.javaClass.name
                            if (vcn.contains("Presenter") || vcn.contains("ViewHolder") ||
                                vcn.contains("FeedItem") || vcn.contains("Fragment")
                            ) {
                                scanYueObjectUiState(v, fgAct, depth = 1, fieldsChecked = fieldsChecked, viewStats = viewStats, deadActFound = deadActFound)
                            }
                        }
                    }
                }
            }
            curCls = curCls.superclass
            hDepth++
        }
    }

    /**
     * 清理抖音原生 41.5.0 X.0aEN.LIZIZ (MutableLiveData) 中已进入 DESTROYED 状态的残留观察者。
     */
    private fun cleanHostDeadLiveDataObserversSafely(cl: ClassLoader) {
        if (!isDouyin41501()) return
        runOnMainThread {
            runCatching {
                val holderCls = XposedHelpers.findClassIfExists(OBF_415_LIVEDATA_HOLDER, cl) ?: return@runCatching
                val f = XposedHelpers.findFieldIfExists(holderCls, "LIZIZ") ?: return@runCatching
                if (!Modifier.isStatic(f.modifiers)) return@runCatching
                val liveData = f.get(null) ?: return@runCatching
                val obsMapField = findClassHierarchyField(liveData.javaClass, "mObservers") ?: return@runCatching
                val obsMap = obsMapField.get(liveData) ?: return@runCatching
                val startField = findClassHierarchyField(obsMap.javaClass, "mStart") ?: return@runCatching
                var entry = startField.get(obsMap)
                val deadKeys = ArrayList<Any>(8)
                var steps = 0
                while (entry != null && steps < 128) {
                    steps++
                    val eCls = entry.javaClass
                    val value = findClassHierarchyField(eCls, "mValue")?.get(entry)
                    val key = findClassHierarchyField(eCls, "mKey")?.get(entry)
                    if (value != null && key != null && value.javaClass.name.contains("LifecycleBoundObserver")) {
                        val owner = findClassHierarchyField(value.javaClass, "e")?.get(value)
                            ?: findClassHierarchyField(value.javaClass, "mOwner")?.get(value)
                        if (owner != null) {
                            val stateName = runCatching {
                                val lc = XposedHelpers.callMethod(owner, "getLifecycle") ?: return@runCatching null
                                val st = XposedHelpers.callMethod(lc, "getCurrentState") ?: return@runCatching null
                                st.toString()
                            }.getOrNull()
                            if (stateName == "DESTROYED") {
                                deadKeys.add(key)
                            }
                        }
                    }
                    entry = findClassHierarchyField(eCls, "mNext")?.get(entry)
                }
                if (deadKeys.isNotEmpty()) {
                    val removeM = liveData.javaClass.methods.firstOrNull {
                        it.name == "removeObserver" && it.parameterTypes.size == 1
                    } ?: return@runCatching
                    var removed = 0
                    deadKeys.forEach { k ->
                        runCatching {
                            removeM.invoke(liveData, k)
                            removed++
                        }
                    }
                    if (removed > 0) {
                        HostRuntime.log(LogLevel.INFO, "LEAK", "原生死 LiveData 观察者清理", "移除=$removed (X.0aEN.LIZIZ)")
                    }
                }
            }
        }
    }

    private fun findClassHierarchyField(cls: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = cls
        var depth = 0
        while (cur != null && depth < 6) {
            val f = runCatching { cur.getDeclaredField(fieldName) }.getOrNull()
            if (f != null) {
                runCatching { f.isAccessible = true }
                return f
            }
            cur = cur.superclass
            depth++
        }
        return null
    }

    // ------------------------------------------------------------------
    // 4. 7 大静态 GC Root 泄漏孤岛主动断链（页面销毁 & 高压放水双触发）
    // ------------------------------------------------------------------

    private fun cleanStaticLeakIslands(
        cl: ClassLoader,
        destroyedActivity: Activity?,
        aggressive: Boolean,
        noActiveSearch: Boolean,
        noActiveUltraDetail: Boolean
    ) {
        val destroyedClsName = destroyedActivity?.javaClass?.name

        // 4.1 清理 ECSearchEnterViewModel.d（跨版本安全，按 Activity hashCode 精准移除）
        if (destroyedActivity != null) {
            runCatching {
                val vmCls = XposedHelpers.findClassIfExists(EC_SEARCH_ENTER_VM, cl) ?: return@runCatching
                val field = XposedHelpers.findFieldIfExists(vmCls, "d") ?: return@runCatching
                if (!java.util.Map::class.java.isAssignableFrom(field.type)) return@runCatching
                val map = field.get(null) as? MutableMap<*, *> ?: return@runCatching
                map.remove(destroyedActivity.hashCode())
            }
        }

        // 4.2 详情页无活跃实例或高压放水时，清理 DetailPreloadV3 Nita 预加载池（跨版本安全）
        if (noActiveUltraDetail && (aggressive || destroyedClsName == ULTRA_DETAIL_ACTIVITY)) {
            runCatching {
                val nitaCls = XposedHelpers.findClassIfExists(NITA_CLASS, cl) ?: return@runCatching
                val m = XposedHelpers.findMethodExactIfExists(nitaCls, "LJIIZILJ", String::class.java)
                if (m != null) {
                    m.invoke(null, "DetailPreloadV3")
                }
            }
        }

        // 以下 5 条涉及 41.5.0 实锤混淆符号，严格执行版本 + 字段/方法类型双锁并在主线程执行
        if (!isDouyin41501()) return

        runOnMainThread {
            // 4.3 搜索 Sug 横幅 AnnieXLynxView（X.0cfB.LIZIZ）
            runCatching {
                val cls = XposedHelpers.findClassIfExists(OBF_415_SEARCH_SUG_BANNER, cl) ?: return@runCatching
                val field = XposedHelpers.findFieldIfExists(cls, "LIZIZ") ?: return@runCatching
                if (!View::class.java.isAssignableFrom(field.type)) return@runCatching
                val view = field.get(null) as? View ?: return@runCatching
                if (canSafelyReclaimView(view, destroyedActivity, force = aggressive && noActiveSearch)) {
                    (view.parent as? ViewGroup)?.removeView(view)
                    runCatching { XposedHelpers.callMethod(view, "destroy") }
                    field.set(null, null)
                }
            }

            // 4.4 双开放授权 WebView 静态字段兜底销毁（X.0xcL.LIZ / X.0xcJ.LIZ）
            if (aggressive || destroyedClsName == BD_WEB_AUTH_ACTIVITY_1 || destroyedClsName == BD_WEB_AUTH_ACTIVITY_2) {
                destroyStaticWebViewField(cl, OBF_415_BD_AUTH_WEBVIEW_1, onlyIfDetached = true)
                destroyStaticWebViewField(cl, OBF_415_BD_AUTH_WEBVIEW_2, onlyIfDetached = true)
            }

            // 4.5 电商 AnchorV4 静态 Fragment 断链（X.0uYy.LIZ，用宿主 ClassLoader 校验 Fragment 避免跨 ClassLoader 误判）
            runCatching {
                val fragBaseCls = XposedHelpers.findClassIfExists("androidx.fragment.app.Fragment", cl) ?: return@runCatching
                val cls = XposedHelpers.findClassIfExists(OBF_415_EC_ANCHOR_FRAG, cl) ?: return@runCatching
                val field = XposedHelpers.findFieldIfExists(cls, "LIZ") ?: return@runCatching
                if (!fragBaseCls.isAssignableFrom(field.type)) return@runCatching
                val frag = field.get(null) ?: return@runCatching
                val fragAct = runCatching { XposedHelpers.callMethod(frag, "getActivity") as? Activity }.getOrNull()
                val isAdded = runCatching { (XposedHelpers.callMethod(frag, "isAdded") as? Boolean) == true }.getOrDefault(false)
                val isResumed = runCatching { (XposedHelpers.callMethod(frag, "isResumed") as? Boolean) == true }.getOrDefault(false)
                val stale = (destroyedActivity != null && fragAct === destroyedActivity) ||
                    (!isAdded && !isResumed) ||
                    (fragAct == null || fragAct.isFinishing || fragAct.isDestroyed)
                if (stale) {
                    field.set(null, null)
                }
            }

            // 4.6 SearchBullet 15 容器预加载池兜底清理（X.0d7O.LJ()，内部自带 !LJIIJJI() 判空与生命周期延迟释放）
            if (aggressive || (noActiveSearch && destroyedClsName == SEARCH_RESULT_ACTIVITY)) {
                runCatching {
                    val cls = XposedHelpers.findClassIfExists(OBF_415_SEARCH_BULLET_POOL, cl) ?: return@runCatching
                    val m = XposedHelpers.findMethodExactIfExists(cls, "LJ") ?: return@runCatching
                    if (m.returnType == Void.TYPE) {
                        m.invoke(null)
                    }
                }
            }

            // 4.7 音乐转发 BulletCardView 先 release() 再置空（X.1c4Y.h）
            runCatching {
                val cls = XposedHelpers.findClassIfExists(OBF_415_MUSIC_BULLET_CARD, cl) ?: return@runCatching
                val field = XposedHelpers.findFieldIfExists(cls, "h") ?: return@runCatching
                if (!View::class.java.isAssignableFrom(field.type)) return@runCatching
                val card = field.get(null) as? View ?: return@runCatching
                if (canSafelyReclaimView(card, destroyedActivity, force = aggressive)) {
                    (card.parent as? ViewGroup)?.removeView(card)
                    runCatching { XposedHelpers.callMethod(card, "release") }
                    field.set(null, null)
                }
            }
        }
    }

    private fun unwrapActivity(ctx: Context?): Activity? {
        var cur = ctx
        var depth = 0
        while (cur is ContextWrapper && depth < 12) {
            if (cur is Activity) return cur
            cur = cur.baseContext
            depth++
        }
        return cur as? Activity
    }

    private fun canSafelyReclaimView(view: View, destroyedActivity: Activity?, force: Boolean): Boolean {
        val act = unwrapActivity(view.context)
        if (destroyedActivity != null && act === destroyedActivity) return true
        if (act != null && (act.isFinishing || act.isDestroyed)) return true
        if (!view.isAttachedToWindow && force) return true
        return false
    }

    private fun destroyStaticWebViewField(cl: ClassLoader, clsName: String, onlyIfDetached: Boolean) {
        runCatching {
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return
            val field = XposedHelpers.findFieldIfExists(cls, "LIZ") ?: return
            if (!WebView::class.java.isAssignableFrom(field.type)) return
            val wv = field.get(null) as? WebView ?: return
            if (onlyIfDetached && wv.isAttachedToWindow) return
            destroyWebViewSafely(wv)
            field.set(null, null)
        }
    }

    private fun destroyWebViewSafely(wv: WebView) {
        runCatching {
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.destroy()
        }
    }

    // ------------------------------------------------------------------
    // 5. Java 堆水位检测 + 官方 DPF 全通道放水大闸 + 手动放水
    // ------------------------------------------------------------------

    private fun readNativeAllocMb(): Long {
        return runCatching {
            (Debug.getNativeHeapAllocatedSize() / 1048576L).coerceAtLeast(0L)
        }.getOrDefault(0L)
    }

    private fun readSelfVmRssMb(): Long {
        return runCatching {
            val line = File("/proc/self/statm").useLines { it.firstOrNull() } ?: return@runCatching 0L
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 2) return@runCatching 0L
            val residentPages = parts[1].toLongOrNull() ?: return@runCatching 0L
            (residentPages * 4096L) / 1048576L
        }.getOrDefault(0L)
    }

    private fun isSafeForPseudoBackgroundTrim(): Boolean {
        if (startedActivityCount.get() <= 0) return false
        val fgSimple = foregroundActivityRef?.get()?.javaClass?.simpleName ?: return true
        return !(fgSimple.contains("Record", ignoreCase = true) ||
            fgSimple.contains("Publish", ignoreCase = true) ||
            fgSimple.contains("Camera", ignoreCase = true) ||
            fgSimple.contains("Edit", ignoreCase = true) ||
            fgSimple.contains("Pay", ignoreCase = true) ||
            fgSimple.contains("Cashier", ignoreCase = true) ||
            fgSimple.contains("Wallet", ignoreCase = true))
    }

    /**
     * 借鉴 Android 18「基于时间与空闲窗口触发回收」思想的 Native + 假退后台封顶护栏双哨兵：
     * 每 20 秒零开销抽样一次 Native Heap Alloc 与 VmRSS（/proc/self/statm），
     * 超水位时投递到主线程 MessageQueue IdleHandler，严格等到当前帧空闲瞬间再执行
     * 「前台假退后台瘦身」（冷文件页回收 + app.onTrimMemory(UI_HIDDEN) + 活缓存清理，绝不伪造 onStop、绝不调 System.gc()），
     * 守住前台 1.0~1.5 GB 护栏且零黑屏、零 GC 卡顿。
     */
    private fun startNativeAndIdleSentinel(app: Application, cl: ClassLoader) {
        val sentinel = object : Runnable {
            override fun run() {
                runCatching {
                    val cfg = HostRuntime.config
                    if (cfg.leakGuardEnabled && cfg.heapAutoTrimEnabled && startedActivityCount.get() > 0) {
                        val nativeMb = readNativeAllocMb()
                        val rssMb = readSelfVmRssMb()
                        val now = System.currentTimeMillis()
                        when {
                            (rssMb >= FG_PSEUDO_BG_RSS_THRESHOLD_MB || nativeMb >= NATIVE_HIGH_THRESHOLD_MB) &&
                                (now - lastPseudoBgTrimAt.get() >= FG_PSEUDO_BG_COOLDOWN_MS) &&
                                isSafeForPseudoBackgroundTrim() -> {
                                scheduleIdleActiveCacheTrim(
                                    app = app,
                                    cl = cl,
                                    aggressive = true,
                                    nativeMb = nativeMb,
                                    reason = "前台假退后台瘦身[RSS=${rssMb}MB,Native=${nativeMb}MB]",
                                    pseudoBackground = true
                                )
                            }
                            nativeMb >= NATIVE_HIGH_THRESHOLD_MB &&
                                (now - lastNativeHighTrimAt.get() >= NATIVE_HIGH_COOLDOWN_MS) -> {
                                scheduleIdleActiveCacheTrim(
                                    app = app,
                                    cl = cl,
                                    aggressive = true,
                                    nativeMb = nativeMb,
                                    reason = "空闲窗口深度活缓存放水[Native=${nativeMb}MB]"
                                )
                            }
                            nativeMb >= NATIVE_SOFT_THRESHOLD_MB &&
                                (now - lastNativeSoftTrimAt.get() >= NATIVE_SOFT_COOLDOWN_MS) -> {
                                scheduleIdleActiveCacheTrim(
                                    app = app,
                                    cl = cl,
                                    aggressive = false,
                                    nativeMb = nativeMb,
                                    reason = "空闲窗口温和活缓存放水[Native=${nativeMb}MB]"
                                )
                            }
                        }
                    }
                }
                mainHandler.postDelayed(this, NATIVE_SENTINEL_INTERVAL_MS)
            }
        }
        mainHandler.postDelayed(sentinel, 35_000L)
        mainHandler.postDelayed({
            runCatching {
                val cfg = HostRuntime.config
                val now = System.currentTimeMillis()
                if (cfg.leakGuardEnabled && cfg.heapAutoTrimEnabled &&
                    isSafeForPseudoBackgroundTrim() &&
                    (now - lastPseudoBgTrimAt.get() >= FG_PSEUDO_BG_COOLDOWN_MS)
                ) {
                    val nativeMb = readNativeAllocMb()
                    val rssMb = readSelfVmRssMb()
                    scheduleIdleActiveCacheTrim(
                        app = app,
                        cl = cl,
                        aggressive = true,
                        nativeMb = nativeMb,
                        reason = "冷启稳定后首轮前台假退后台[RSS=${rssMb}MB,Native=${nativeMb}MB]",
                        pseudoBackground = true
                    )
                }
            }
        }, FG_PSEUDO_BG_FIRST_DELAY_MS)
    }

    @Suppress("DEPRECATION")
    private fun scheduleIdleActiveCacheTrim(
        app: Application,
        cl: ClassLoader,
        aggressive: Boolean,
        nativeMb: Long,
        reason: String,
        pseudoBackground: Boolean = false
    ) {
        if (!idleTrimQueued.compareAndSet(false, true)) return
        if (pseudoBackground) {
            lastPseudoBgTrimAt.set(System.currentTimeMillis())
            // 纯后台线程直发冷页回收，彻底绕过连续播视频时的主线程 IdleHandler 饥饿
            backgroundWorker.execute {
                runCatching {
                    ExtremeMemSlimmer.triggerExtremeShrink("前台假退后台冷页回收", deep = true, includeHotRxp = false)
                }.onFailure { err ->
                    HostRuntime.log(LogLevel.WARN, "LEAK", "前台假退后台冷页回收跳过", err.message ?: "")
                }
            }
        }
        val handler = MessageQueue.IdleHandler {
            idleTrimQueued.set(false)
            val now = System.currentTimeMillis()
            if (!isTrimming.compareAndSet(false, true)) return@IdleHandler false
            try {
                if (pseudoBackground) {
                    lastPseudoBgTrimAt.set(now)
                    lastNativeHighTrimAt.set(now)
                    lastNativeSoftTrimAt.set(now)
                } else if (aggressive) {
                    lastNativeHighTrimAt.set(now)
                    lastNativeSoftTrimAt.set(now)
                } else {
                    lastNativeSoftTrimAt.set(now)
                }
                val (usedMb, maxMb) = readHeapMb()
                executeTrimInternal(
                    app = app,
                    cl = cl,
                    beforeMb = usedMb,
                    maxMb = maxMb,
                    trimLevel = when {
                        pseudoBackground -> ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
                        aggressive -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                        else -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
                    },
                    clearAllFresco = aggressive || pseudoBackground,
                    extraTrimStackToTwo = (aggressive || pseudoBackground) && HostRuntime.config.trimStackEnabled,
                    callGcHint = false,
                    reason = reason,
                    allowVdexMadvise = false,
                    isAutoForegroundTrim = true,
                    isRealBackground = false
                )
                if (!aggressive && !pseudoBackground) {
                    // 温和放水后仅做异步 Native Allocator Purge，绝不盲踢热 base.vdex 避免缺页卡顿
                    backgroundWorker.execute {
                        runCatching {
                            val handled = runCatching {
                                ExtremeMemSlimmer.triggerPurgeAllocatorOnly("温和放水后归还Native页")
                            }.getOrDefault(false)
                            if (!handled) {
                                ExtremeMemSlimmer.triggerLightNativePurgeOnly("温和放水后归还Native页")
                            }
                        }
                    }
                }
            } finally {
                isTrimming.set(false)
            }
            false
        }
        runOnMainThread {
            runCatching {
                Looper.getMainLooper().queue.addIdleHandler(handler)
            }.onFailure {
                idleTrimQueued.set(false)
            }
        }
        // 兜底：若用户持续不停滑动超过 12 秒无 Idle，自动重置排队标志等下一轮
        mainHandler.postDelayed({
            if (idleTrimQueued.compareAndSet(true, false)) {
                runCatching { Looper.getMainLooper().queue.removeIdleHandler(handler) }
            }
        }, 12_000L)
    }

    private fun readHeapMb(): Pair<Int, Int> {
        val rt = Runtime.getRuntime()
        val usedMb = ((rt.totalMemory() - rt.freeMemory()) / 1048576L).toInt().coerceAtLeast(0)
        val maxMb = (rt.maxMemory() / 1048576L).toInt().coerceAtLeast(0)
        return usedMb to maxMb
    }

    private fun refreshTelemetryOnly() {
        val (usedMb, maxMb) = readHeapMb()
        HostRuntime.updateMemoryTelemetry(usedMb, maxMb, currentStackDepth(), forcePush = false)
    }

    @Suppress("DEPRECATION")
    private fun checkHeapAndAutoTrim(app: Application, cl: ClassLoader) {
        val (usedMb, maxMb) = readHeapMb()
        val depth = currentStackDepth()
        HostRuntime.updateMemoryTelemetry(usedMb, maxMb, depth, forcePush = false)

        val cfg = HostRuntime.config
        if (!cfg.leakGuardEnabled || !cfg.heapAutoTrimEnabled) return

        val warnThreshold = cfg.heapWarnThresholdMb.coerceIn(240, 560)
        val criticalThreshold = cfg.heapCriticalThresholdMb.coerceAtLeast(warnThreshold + 40)
        val now = System.currentTimeMillis()
        val backoffMultiplier = 1L shl consecutiveZeroFreedCount.get().coerceIn(0, 3)

        when {
            usedMb >= criticalThreshold -> {
                if (now - lastCriticalTrimAt.get() < CRITICAL_COOLDOWN_MS * backoffMultiplier) return
                if (!isTrimming.compareAndSet(false, true)) return
                try {
                    lastCriticalTrimAt.set(now)
                    lastWarnTrimAt.set(now)
                    executeTrimInternal(
                        app = app,
                        cl = cl,
                        beforeMb = usedMb,
                        maxMb = maxMb,
                        trimLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
                        clearAllFresco = true,
                        extraTrimStackToTwo = cfg.trimStackEnabled,
                        callGcHint = false,
                        reason = "自动放水[高压线 ${criticalThreshold}MB]",
                        allowVdexMadvise = false,
                        isAutoForegroundTrim = true
                    )
                } finally {
                    isTrimming.set(false)
                }
            }

            usedMb >= warnThreshold -> {
                if (now - lastWarnTrimAt.get() < WARN_COOLDOWN_MS * backoffMultiplier) return
                if (!isTrimming.compareAndSet(false, true)) return
                try {
                    lastWarnTrimAt.set(now)
                    executeTrimInternal(
                        app = app,
                        cl = cl,
                        beforeMb = usedMb,
                        maxMb = maxMb,
                        trimLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                        clearAllFresco = false,
                        extraTrimStackToTwo = false,
                        callGcHint = false,
                        reason = "自动放水[警戒线 ${warnThreshold}MB]",
                        allowVdexMadvise = false,
                        isAutoForegroundTrim = true
                    )
                } finally {
                    isTrimming.set(false)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    fun triggerManualTrim(app: Application, cl: ClassLoader): Pair<Int, Int> {
        val (beforeMb, maxMb) = readHeapMb()
        val now = System.currentTimeMillis()
        if (now - lastManualTrimAt.get() < MANUAL_TRIM_COOLDOWN_MS) {
            return beforeMb to beforeMb
        }
        if (!isTrimming.compareAndSet(false, true)) {
            return beforeMb to beforeMb
        }
        lastManualTrimAt.set(now)
        return try {
            executeTrimInternal(
                app = app,
                cl = cl,
                beforeMb = beforeMb,
                maxMb = maxMb,
                trimLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
                clearAllFresco = true,
                extraTrimStackToTwo = false,
                callGcHint = true,
                reason = "用户手动触发立即放水",
                allowVdexMadvise = false,
                isAutoForegroundTrim = false
            )
        } finally {
            isTrimming.set(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun executeTrimInternal(
        app: Application,
        cl: ClassLoader,
        beforeMb: Int,
        maxMb: Int,
        trimLevel: Int,
        clearAllFresco: Boolean,
        extraTrimStackToTwo: Boolean,
        callGcHint: Boolean,
        reason: String,
        allowVdexMadvise: Boolean = false,
        isAutoForegroundTrim: Boolean = false,
        isRealBackground: Boolean = false
    ): Pair<Int, Int> {
        val aggressive = clearAllFresco
        var noActiveSearch = false
        var noActiveUltraDetail = false
        synchronized(stackLock) {
            noActiveSearch = activeSearchActivities.isEmpty()
            noActiveUltraDetail = activeUltraDetailActivities.isEmpty()
        }

        val actions = ArrayList<String>(4)
        // 1. Fresco 缓存清理（先校验 Fresco.hasBeenInitialized()）
        clearFrescoCachesSafely(cl, clearAll = aggressive)

        // 2. Nita 异步预加载 View 缓存池官方清理（规避 Nita.onTrimMemory 空实现漏洞）
        val nitaExplicitRequested = isDouyin41501() && (allowVdexMadvise || clearAllFresco)
        if (nitaExplicitRequested) {
            if (clearNitaCacheExplicitly(cl)) {
                actions.add("NitaCacheClear")
            }
        } else {
            clearNitaCacheSafely(cl)
        }

        // 3. AnnieX / Lynx 释放（41.5.0 实锤：仅传 2 才调用 onLowMemory -> TextRendererCache.evictAll）
        trimLynxMemorySafely(cl, aggressive = aggressive)

        // 4. TrimMemoryUtils / Lighten + 独立 Bitmap 帧池(X.1LCI) + Emoji 30MB 池(X.1LCM) + Forest 离线缓存
        trimHostSubsystemsSafely(cl, trimLevel = trimLevel, aggressive = aggressive)

        // 5. SQLite 闲置页缓存（纯线程安全，移至后台 Worker 避免主线程掉帧）+ Keva 大值内存缓存清理
        backgroundWorker.execute {
            runCatching { SQLiteDatabase.releaseMemory() }
        }
        clearKevaMemorySafely(cl, clearMode = if (aggressive) 0 else 1)

        // 6. 高压放水 / 退后台 / 手动放水：取消视频后台预加载 + 清理首页离屏 RecyclerViewPool + 安全摘除首页隐藏评论容器 + 原生内存页 Purge + 清理游离静态孤岛
        if (aggressive) {
            cancelVideoPreloadsSafely(cl)
            clearMainActivityRecycledViewPoolsSafely(isBackground = isRealBackground)
            removeHiddenCommentPageSafely(cl)
            purgeNativeAllocatorSafely(allowVdexMadvise = allowVdexMadvise, isRealBackground = isRealBackground)
            if (isRealBackground && clearLifeServiceImCacheSafely(cl)) {
                actions.add("LsImClear")
            }
            cleanYuePluginDeadRefsSafely(aggressive = true)
            cleanHostDeadLiveDataObserversSafely(cl)
            cleanStaticLeakIslands(
                cl = cl,
                destroyedActivity = null,
                aggressive = true,
                noActiveSearch = noActiveSearch,
                noActiveUltraDetail = noActiveUltraDetail
            )
        }

        // 7. 派发宿主 onTrimMemory（主线程 + 受 isTrimming 保护防重入）
        dispatchAppTrimMemorySafely(app, trimLevel)

        // 8. 高压线时若后台套娃栈仍 > 2 层，额外裁剪最老 1 层
        if (extraTrimStackToTwo) {
            runCatching {
                trimOldestOneIfBackgroundExceedsTwo()
            }
        }

        if (callGcHint) {
            runCatching { System.gc() }
        }

        val (afterMb, latestMaxMb) = readHeapMb()
        if (isAutoForegroundTrim) {
            if (beforeMb - afterMb < 10) {
                consecutiveZeroFreedCount.updateAndGet { (it + 1).coerceAtMost(4) }
            } else {
                consecutiveZeroFreedCount.set(0)
            }
        }
        val finalReason = if (actions.isNotEmpty()) {
            "$reason [${actions.joinToString("+")}]"
        } else {
            reason
        }
        HostRuntime.updateMemoryTelemetry(afterMb, latestMaxMb.coerceAtLeast(maxMb), currentStackDepth(), forcePush = true)
        HostRuntime.recordHeapTrim(beforeMb, afterMb, finalReason)
        return beforeMb to afterMb
    }

    private fun clearFrescoCachesSafely(cl: ClassLoader, clearAll: Boolean) {
        runCatching {
            val cache = getTrimTargetCache(cl)
            val initialized = (cache.frescoHasBeenInitialized?.invoke(null) as? Boolean) == true
            if (!initialized) return
            val pipeline = cache.frescoGetImagePipeline?.invoke(null) ?: return
            runCatching {
                findCachedMethod(pipelineClearBitmapCache, pipeline.javaClass, "clearBitmapMemoryCaches", 0)
                    ?.invoke(pipeline)
            }
            if (clearAll) {
                runCatching {
                    findCachedMethod(pipelineClearAllCache, pipeline.javaClass, "clearMemoryCaches", 0)
                        ?.invoke(pipeline)
                }
            }
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "Fresco 内存清理跳过", err.message ?: "")
        }
    }

    private fun clearNitaCacheSafely(cl: ClassLoader) {
        runCatching {
            val cache = getTrimTargetCache(cl)
            val mField = cache.nitaMmFieldM
            val fField = cache.nitaMmFieldF
            if (mField != null && mField.get(null) == null) return
            if (fField != null && fField.get(null) == null) return
            cache.nitaClearMethod?.invoke(null)
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "Nita View 池清理跳过", err.message ?: "")
        }
    }

    /**
     * 退后台 / 手动高压深度放水显式调用 com.bytedance.nita.Nita.LJ()：
     * 仅执行 MemoryManager.f.clear()，绝不破坏 INitaView 注册表。
     */
    private fun clearLifeServiceImCacheSafely(cl: ClassLoader): Boolean {
        if (!isDouyin41501()) return false
        val fgName = foregroundActivityRef?.get()?.javaClass?.name
        if (fgName != null && fgName.contains("LsChatRoomActivity")) return false
        val hasLsChatInStack = synchronized(stackLock) {
            pruneDeadReferencesLocked()
            nestedStack.any { ref ->
                val act = ref.get()
                act != null && !act.isFinishing && !act.isDestroyed &&
                    act.javaClass.name.contains("LsChatRoomActivity")
            }
        }
        if (hasLsChatInStack) return false
        return runCatching {
            val cache = getTrimTargetCache(cl)
            val instance = cache.lifeServiceImInstanceField?.get(null) ?: return@runCatching false
            val getLoaded = cache.lifeServiceImGetLoadedMethod ?: return@runCatching false
            val clearMethod = cache.lifeServiceImClearMethod ?: return@runCatching false
            getLoaded.invoke(instance) ?: return@runCatching false
            clearMethod.invoke(instance)
            true
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "LsImClear 执行跳过", err.message ?: "")
        }.getOrDefault(false)
    }

    private fun clearNitaCacheExplicitly(cl: ClassLoader): Boolean {
        return runCatching {
            val cache = getTrimTargetCache(cl)
            val mField = cache.nitaMmFieldM
            val fField = cache.nitaMmFieldF
            if (mField != null && mField.get(null) == null) return@runCatching false
            if (fField != null && fField.get(null) == null) return@runCatching false
            val method = cache.nitaClearMethod ?: return@runCatching false
            method.invoke(null)
            true
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "NitaCacheClear 执行跳过", err.message ?: "")
        }.getOrDefault(false)
    }

    private fun trimLynxMemorySafely(cl: ClassLoader, aggressive: Boolean) {
        runCatching {
            val cache = getTrimTargetCache(cl)
            cache.lynxCls ?: return
            // 若存在 sInstance 字段则仅在已初始化时释放，避免冷启动提前实例化 LynxEnv
            val instField = cache.lynxInstanceField
            val instance = if (instField != null) {
                instField.get(null) ?: return
            } else {
                cache.lynxInstMethod?.invoke(null) ?: return
            }
            // LynxEnv.trimMemory(int) 仅当参数 == 2 时才会触发 TextRendererCache.evictAll()
            findCachedIntMethod(trimMemoryIntMethodCache, instance.javaClass, "trimMemory")
                ?.invoke(instance, 2)

            if (aggressive) {
                val nativeLoaded = runCatching {
                    (findCachedMethod(isNativeLoadedMethodCache, instance.javaClass, "isNativeLibraryLoaded", 0)
                        ?.invoke(instance) as? Boolean) == true
                }.getOrDefault(false)
                if (nativeLoaded) {
                    cache.lynxClearBytecodeMethod?.invoke(null, "", true)
                }
            }
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "Lynx 内存释放跳过", err.message ?: "")
        }
    }

    @Suppress("DEPRECATION")
    private fun trimHostSubsystemsSafely(cl: ClassLoader, trimLevel: Int, aggressive: Boolean) {
        val cache = getTrimTargetCache(cl)
        // 4A. TrimMemoryUtils(15) 或 Lighten
        var utilsCalled = false
        if (aggressive) {
            utilsCalled = runCatching {
                val m = cache.trimUtilsMethod ?: return@runCatching false
                m.invoke(null, ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
                true
            }.getOrDefault(false)
        }
        if (!utilsCalled) {
            runCatching {
                val inited = (cache.lightenInitedField?.get(null) as? Boolean) == true
                if (!inited) return@runCatching
                val loader = cache.lightenLoaderField?.get(null) ?: return@runCatching
                findCachedIntMethod(trimMemoryIntMethodCache, loader.javaClass, "trimMemory")
                    ?.invoke(loader, trimLevel)
            }
        }

        // 4B. Forest 离线资源池清理（通用，内部仅遍历已存在的弱引用实例）
        runCatching {
            cache.forestClearMethod?.invoke(null)
        }

        // 4C. 41.5.0 漏水的两座独立 Bitmap 池：Lighten bitmap-cache (X.1LCI -> X.1LCH.LIZIZ) & Emoji 30MB 池 (X.1LCM.LIZIZ.LJ)
        if (!isDouyin41501()) return

        runCatching {
            val pool = cache.lightenPoolHolderField?.get(null) ?: return@runCatching
            findCachedMethod(noArgLIZIZMethodCache, pool.javaClass, "LIZIZ", 0)?.invoke(pool)
        }

        runCatching {
            val emojiSvc = cache.emojiSvcGetMethod?.invoke(null) ?: return@runCatching
            findCachedMethod(noArgEmojiInitMethodCache, emojiSvc.javaClass, "LJJIJIIJIL", 0)
                ?.invoke(emojiSvc) ?: return@runCatching
            val emojiCache = cache.emojiPoolCacheField?.get(null) ?: return@runCatching
            findCachedMethod(noArgLJMethodCache, emojiCache.javaClass, "LJ", 0)?.invoke(emojiCache)
        }
    }

    private fun clearKevaMemorySafely(cl: ClassLoader, clearMode: Int) {
        runCatching {
            getTrimTargetCache(cl).kevaClearMethod?.invoke(null, clearMode)
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "Keva 内存释放跳过", err.message ?: "")
        }
    }

    private fun cancelVideoPreloadsSafely(cl: ClassLoader) {
        runCatching {
            getTrimTargetCache(cl).ttCancelPreloadsMethod?.invoke(null)
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "视频预加载取消跳过", err.message ?: "")
        }
    }

    private fun removeHiddenCommentPageSafely(cl: ClassLoader) {
        if (!isDouyin41501()) return
        val fgAct = foregroundActivityRef?.get() ?: return
        if (fgAct.isFinishing || fgAct.isDestroyed) return
        val cache = getTrimTargetCache(cl)
        val hostFragActCls = cache.hostFragActCls ?: return
        if (!hostFragActCls.isInstance(fgAct)) return

        runOnMainThread {
            if (fgAct.isFinishing || fgAct.isDestroyed) return@runOnMainThread
            // 第 3 参 checkShowing = true，宿主内部检查当前若正在展示评论则自动跳过，零误伤
            cache.commentHelperRemoveMethod?.invoke(null, fgAct, true, true)
        }
    }

    private fun purgeNativeAllocatorSafely(allowVdexMadvise: Boolean, isRealBackground: Boolean = false) {
        backgroundWorker.execute {
            runCatching {
                if (allowVdexMadvise) {
                    val tag = if (isRealBackground) "退后台联动深度收缩" else "前台假退后台冷页回收"
                    ExtremeMemSlimmer.triggerExtremeShrink(tag, deep = true, includeHotRxp = isRealBackground)
                } else {
                    val handled = runCatching {
                        ExtremeMemSlimmer.triggerPurgeAllocatorOnly("前台放水异步归还Native页")
                    }.getOrDefault(false)
                    if (!handled) {
                        ExtremeMemSlimmer.triggerLightNativePurgeOnly("前台放水异步归还Native页")
                    }
                }
            }.onFailure { err ->
                HostRuntime.log(LogLevel.WARN, "LEAK", "Native 物理页 Purge 跳过", err.message ?: "")
            }
        }
    }

    private fun dispatchAppTrimMemorySafely(app: Application, trimLevel: Int) {
        runOnMainThread {
            app.onTrimMemory(trimLevel)
        }
    }

    private inline fun runOnMainThread(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { block() }
        } else {
            mainHandler.post { runCatching { block() } }
        }
    }
}
