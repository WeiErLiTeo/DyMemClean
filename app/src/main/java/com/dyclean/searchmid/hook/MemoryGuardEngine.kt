package com.dyclean.searchmid.hook

import android.animation.Animator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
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
import java.util.Collections
import java.util.IdentityHashMap
import java.util.LinkedList
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 抖音内存与生命周期护卫引擎（LeakGuard v2.1.0）：
 * 1. 预热拦截：外层 Lego Task + 中层 Preload/JSC/Bullet/BootTrigger 服务 + 内层 initMiniApp 启动源白名单过滤
 * 2. 搜索/详情套娃页栈自动裁剪（严格白名单保护核心与前台 Activity）
 * 3. 静态 GC Root 泄漏孤岛主动断链（页面销毁 + 高压回收双触发）
 * 4. 内存回收调度与 Scudo/jemalloc 物理页归还（防重入 + 冷却锁 + 主线程安全）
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
    private const val OBF_415_FRAME_METRICS_TRACKER = "X.1j22"
    private const val DBG_PLAY_SERVICE_CLASS = "com.ss.android.ugc.aweme.o.oplayer.client.bg.service.DBgPlayService"
    private const val YUE_KEEP_DETACHED_CAP = 4

    private const val SEARCH_ACTIVITY_PREFIX = "com.ss.android.ugc.aweme.search.activity.Search"

    private const val WARN_COOLDOWN_MS = 45_000L
    private const val CRITICAL_COOLDOWN_MS = 45_000L
    private const val MANUAL_TRIM_COOLDOWN_MS = 3_000L
    private const val BG_TRIM_COOLDOWN_MS = 20_000L
    private const val PAGE_RETURN_TRIM_COOLDOWN_MS = 6_000L


    private val installed = AtomicBoolean(false)
    private val isTrimming = AtomicBoolean(false)
    private val idleTrimTicket = AtomicReference<Any?>(null)
    private val hprofDumping = AtomicBoolean(false)
    private val hprofWatcherRunning = AtomicBoolean(false)
    private val lastWarnTrimAt = AtomicLong(0L)
    private val lastCriticalTrimAt = AtomicLong(0L)
    private val lastManualTrimAt = AtomicLong(0L)
    private val lastBgTrimAt = AtomicLong(0L)
    private val lastPageReturnTrimAt = AtomicLong(0L)
    private val lastFgFallbackTrimAt = AtomicLong(0L)
    private val lastFgPreemptiveTrimAt = AtomicLong(0L)
    private var foregroundEpoch = 0L
    private val lastGetterLogAt = AtomicLong(0L)
    private val startedActivityCount = AtomicInteger(0)
    private val consecutiveZeroFreedCount = AtomicInteger(0)
    private val dbgPlayServiceActiveCount = AtomicInteger(0)
    @Volatile
    private var dbgPlayServiceRef: WeakReference<Any>? = null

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
        val nitaMmFieldG: Field? by lazy(LazyThreadSafetyMode.PUBLICATION) {
            nitaMmCls?.let { XposedHelpers.findFieldIfExists(it, "g") }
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

        hookBackgroundAudioService(cl)

        hookMiniAppPreloads(cl)
        hookPageDestroyLeaks(cl)
        GenericLifecycleTeardown.install(app, cl)
        installYueClassLoaderFinder()
        registerLifecycleTracker(app, cl)
        startNativeAndIdleSentinel(app, cl)

        syncHprofDumpWatcherState(app)
        HostRuntime.addListener { syncHprofDumpWatcherState(app) }
        refreshTelemetryOnly()

        HostRuntime.log(
            LogLevel.INFO,
            "LEAK",
            "内存治理模块（LeakGuard v7.0.2）已就绪",
            "已启用全页面帧预算分片清理、前台PSS预算监控、ART 0.72堆利用率调优与退后台深度回收"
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

        // 提前在 UltraDetailFeedFragment & DetailFragment.onDestroyView 解绑并断开销毁态强引用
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

        // 通用二级页 Fragment.onDestroyView 视图解绑与断链（覆盖搜索、个人主页、图文流、合集、评论等非 Detail 专属 Fragment）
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
                    val isInnerMainLeakFrag = isMainHostActivity(act) && isInnerLeakProneFragment(fcn)
                    if (!isInnerMainLeakFrag) {
                        if (!act.isFinishing && !act.isDestroyed) return
                        if (!isStripEligibleOnDestroy(act)) return
                    }
                    param.setObjectExtra("dyclean_gfrag_act", WeakReference(act))
                    param.setObjectExtra("dyclean_gfrag_inner", java.lang.Boolean.valueOf(isInnerMainLeakFrag))
                    val rootView = runCatching {
                        findCachedMethod(getViewMethodCache, frag.javaClass, "getView", 0)?.invoke(frag) as? View
                    }.getOrNull() ?: return
                    param.setObjectExtra("dyclean_gfrag_root", WeakReference(rootView))
                    if (!isInnerMainLeakFrag) {
                        stripViewTreeRecursive(rootView, depth = 0, strippedCounter = intArrayOf(0), removeChildren = false)
                    }
                }

                @Suppress("UNCHECKED_CAST")
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = HostRuntime.config
                    if (!cfg.leakGuardEnabled || !cfg.stripDestroyedViews) return
                    val frag = param.thisObject ?: return
                    val actRef = param.getObjectExtra("dyclean_gfrag_act") as? WeakReference<Activity> ?: return
                    val isInnerMainLeakFrag = (param.getObjectExtra("dyclean_gfrag_inner") as? Boolean) == true
                    val rootRef = param.getObjectExtra("dyclean_gfrag_root") as? WeakReference<View>
                    val fragRef = WeakReference(frag)
                    val fragSimple = frag.javaClass.simpleName
                    mainHandler.postDelayed({
                        runCatching {
                            val a = actRef.get() ?: return@runCatching
                            if (isInnerMainLeakFrag) {
                                val rv = rootRef?.get() ?: return@runCatching
                                if (rv.isAttachedToWindow || rv.parent != null) return@runCatching
                                val cnt = intArrayOf(0)
                                stripViewTreeRecursive(rv, depth = 0, strippedCounter = cnt, removeChildren = true)
                                if (cnt[0] > 0) {
                                    HostRuntime.recordViewsStripped("inner:$fragSimple", cnt[0])
                                }
                                return@runCatching
                            }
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

        // 41.5.0 评论主容器 CommentListPageDialogFragment：DEX 实锤其仅覆写 onDestroyView() 未覆写 onDismiss()，
        // 故双路挂载 CommentListPageDialogFragment.onDestroyView + DialogFragment.onDismiss（按类名过滤 + 1s 去重）
        val lastCommentDlgCleanAt = AtomicLong(0L)
        fun scheduleCommentDialogPoolCleanup(dlgFrag: Any, trigger: String) {
            val cfg = HostRuntime.config
            if (!cfg.leakGuardEnabled) return
            val now = System.currentTimeMillis()
            val prev = lastCommentDlgCleanAt.get()
            if (now - prev < 1_000L || !lastCommentDlgCleanAt.compareAndSet(prev, now)) return
            val dlgRef = WeakReference(dlgFrag)
            mainHandler.postDelayed({
                runCatching {
                    val df = dlgRef.get() ?: return@runCatching
                    val dlg = runCatching { XposedHelpers.callMethod(df, "getDialog") as? android.app.Dialog }.getOrNull()
                    val isShowing = dlg?.isShowing == true
                    val isVisible = (runCatching { XposedHelpers.callMethod(df, "isVisible") as? Boolean }.getOrNull()) == true
                    if (isShowing || isVisible) return@runCatching

                    val visited = intArrayOf(0)
                    val pruned = intArrayOf(0)
                    dlg?.window?.decorView?.let { decor ->
                        clearRecyclerViewPoolsRecursive(decor, 0, visited, isBackground = true, prunedFeedViews = pruned)
                    }
                    val fragView = runCatching { XposedHelpers.callMethod(df, "getView") as? View }.getOrNull()
                    if (fragView != null) {
                        clearRecyclerViewPoolsRecursive(fragView, 0, visited, isBackground = true, prunedFeedViews = pruned)
                    }
                    // 穿透字段 d (CommentListPageFragment) 的视图树清池
                    val innerFrag = runCatching { XposedHelpers.getObjectField(df, "d") }.getOrNull()
                    val innerView = innerFrag?.let {
                        runCatching { XposedHelpers.callMethod(it, "getView") as? View }.getOrNull()
                    }
                    if (innerView != null) {
                        clearRecyclerViewPoolsRecursive(innerView, 0, visited, isBackground = true, prunedFeedViews = pruned)
                    }
                    // v6.7.0：前台关闭评论弹窗不再触发 NativePurgeAll 全堆锁扫描，避免前台空转与卡顿
                    HostRuntime.log(
                        LogLevel.HIT,
                        "LEAK",
                        "评论弹窗关闭即时清池",
                        "CommentListPageDialogFragment($trigger) | poolVisited=${visited[0]}"
                    )
                }
            }, 450L)
        }
        runCatching {
            val commentDlgCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.comment.ui.CommentListPageDialogFragment",
                cl
            ) ?: return@runCatching
            XposedHelpers.findAndHookMethod(
                commentDlgCls,
                "onDestroyView",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val dlgFrag = param.thisObject ?: return
                        scheduleCommentDialogPoolCleanup(dlgFrag, "onDestroyView")
                    }
                }
            )
        }
        runCatching {
            val baseDlgFragCls = XposedHelpers.findClassIfExists(
                "androidx.fragment.app.DialogFragment",
                cl
            ) ?: return@runCatching
            XposedHelpers.findAndHookMethod(
                baseDlgFragCls,
                "onDismiss",
                android.content.DialogInterface::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val dlgFrag = param.thisObject ?: return
                        if (!dlgFrag.javaClass.name.endsWith(".CommentListPageDialogFragment")) return
                        scheduleCommentDialogPoolCleanup(dlgFrag, "onDismiss")
                    }
                }
            )
        }

        // 41.5.0 HPROF 实测高频残留：CommentListFragment + CommentListPageFragment + CommentFeedFragment
        // 面板关闭/隐藏/销毁时即时清空 CommentRecyclerView(字段 t) 缓存池 + 穿透 childFragmentManager 清理子碎片 + 联动清理 Fresco
        val lastCommentFragCleanAt = AtomicLong(0L)
        val lastCommentFrescoClearAt = AtomicLong(0L)
        fun isViewActuallyVisibleOnScreen(v: View?): Boolean {
            if (v == null || !v.isAttachedToWindow || !v.isShown) return false
            if (v.windowVisibility != View.VISIBLE || v.visibility != View.VISIBLE) return false
            if (v.width <= 0 || v.height <= 0) return false
            val dm = v.resources?.displayMetrics
            val sw = dm?.widthPixels ?: 1080
            val sh = dm?.heightPixels ?: 2400
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            if (loc[0] + v.width <= 0 || loc[1] + v.height <= 0 || loc[0] >= sw || loc[1] >= sh) return false
            val rect = android.graphics.Rect()
            return v.getGlobalVisibleRect(rect) && !rect.isEmpty
        }
        fun scheduleCommentFragmentCleanup(frag: Any, trigger: String, isDestroy: Boolean) {
            val cfg = HostRuntime.config
            if (!cfg.leakGuardEnabled) return
            val fragRef = WeakReference(frag)
            val fragSimple = frag.javaClass.simpleName
            mainHandler.postDelayed({
                runCatching {
                    val f = fragRef.get() ?: return@runCatching
                    val isResumed = (runCatching { XposedHelpers.callMethod(f, "isResumed") as? Boolean }.getOrNull()) == true
                    val isHidden = (runCatching { XposedHelpers.callMethod(f, "isHidden") as? Boolean }.getOrNull()) == true
                    val fragView = runCatching { XposedHelpers.callMethod(f, "getView") as? View }.getOrNull()
                    if (!isDestroy && isResumed && !isHidden && isViewActuallyVisibleOnScreen(fragView)) return@runCatching

                    val visited = intArrayOf(0)
                    val pruned = intArrayOf(0)
                    val stripped = intArrayOf(0)
                    var childFragsCleaned = 0

                    // 1. 直击字段 t (CommentRecyclerView)：先挤出 mCachedViews 再清池，销毁且离屏态同步解绑 Adapter 断开 ViewHolder 强链
                    val rv = runCatching { XposedHelpers.getObjectField(f, "t") as? View }.getOrNull()
                    if (rv != null) {
                        if (GenericLifecycleTeardown.clearRecyclerViewCacheAndPoolSafely(rv)) {
                            stripped[0]++
                        }
                        clearRecyclerViewPoolsRecursive(rv, 0, visited, isBackground = true, prunedFeedViews = pruned)
                        if (isDestroy || !rv.isAttachedToWindow) {
                            stripViewTreeRecursive(rv, depth = 0, strippedCounter = stripped, removeChildren = true)
                        } else {
                            GenericLifecycleTeardown.enqueueOffscreenSubtree(rv, "CommentRV:" + fragSimple, "评论区")
                        }
                    }

                    // 2. 清理字段 s (ViewGroup) 与 Fragment 根视图树
                    val container = runCatching { XposedHelpers.getObjectField(f, "s") as? View }.getOrNull()
                    if (container != null && container !== rv) {
                        clearRecyclerViewPoolsRecursive(container, 0, visited, isBackground = true, prunedFeedViews = pruned)
                        if (isDestroy || !container.isAttachedToWindow) {
                            stripViewTreeRecursive(container, depth = 0, strippedCounter = stripped, removeChildren = true)
                        } else {
                            GenericLifecycleTeardown.enqueueOffscreenSubtree(container, "CommentBox:" + fragSimple, "评论区")
                        }
                    }
                    if (fragView != null && fragView !== rv && fragView !== container) {
                        clearRecyclerViewPoolsRecursive(fragView, 0, visited, isBackground = true, prunedFeedViews = pruned)
                        if (isDestroy || !fragView.isAttachedToWindow) {
                            stripViewTreeRecursive(fragView, depth = 0, strippedCounter = stripped, removeChildren = true)
                        } else {
                            GenericLifecycleTeardown.enqueueOffscreenSubtree(fragView, "CommentRoot:" + fragSimple, "评论区")
                        }
                    }

                    // 2.5 穿透 childFragmentManager，提前清理嵌套的 CommentListPageFragment / KeyboardFragment / AIAnalysisWrapperFragmentV2
                    runCatching {
                        val childFm = XposedHelpers.callMethod(f, "getChildFragmentManager") ?: return@runCatching
                        val childList = XposedHelpers.callMethod(childFm, "getFragments") as? List<*> ?: return@runCatching
                        for (cf in childList) {
                            if (cf == null) continue
                            val cfn = cf.javaClass.name
                            if (!isInnerLeakProneFragment(cfn)) continue
                            val cfView = runCatching { XposedHelpers.callMethod(cf, "getView") as? View }.getOrNull() ?: continue
                            if (cfView === fragView || cfView === rv || cfView === container) continue
                            if (!isDestroy && isViewActuallyVisibleOnScreen(cfView)) continue
                            childFragsCleaned++
                            clearRecyclerViewPoolsRecursive(cfView, 0, visited, isBackground = true, prunedFeedViews = pruned)
                            if (isDestroy || !cfView.isAttachedToWindow) {
                                stripViewTreeRecursive(cfView, depth = 0, strippedCounter = stripped, removeChildren = true)
                            } else {
                                GenericLifecycleTeardown.enqueueOffscreenSubtree(cfView, "CommentChild:${cf.javaClass.simpleName}", "评论区")
                            }
                        }
                    }

                    // 2.6 字节码实证 comment_page 挂在宿主 Activity.supportFragmentManager 下而非 childFragmentManager；
                    // 仅在 onDismiss 非销毁态且未在展示时顺带清理 CommentListPageFragment 及其子碎片 KeyboardFragment 的池（不强删碎片避免闪烁）
                    if (!isDestroy && trigger == "onDismiss") {
                        runCatching {
                            val hostAct = XposedHelpers.callMethod(f, "getActivity") as? Activity ?: return@runCatching
                            if (hostAct.isFinishing || hostAct.isDestroyed) return@runCatching
                            val helperCls = XposedHelpers.findClassIfExists(OBF_415_COMMENT_PAGE_HELPER, cl)
                            val pageShowing = if (helperCls != null && isDouyin41501()) {
                                (runCatching {
                                    XposedHelpers.callStaticMethod(helperCls, "LJFF", hostAct) as? Boolean
                                }.getOrNull()) == true
                            } else false
                            if (pageShowing) return@runCatching
                            val rootFm = XposedHelpers.callMethod(hostAct, "getSupportFragmentManager") ?: return@runCatching
                            val pageFrag = XposedHelpers.callMethod(rootFm, "findFragmentByTag", "comment_page") ?: return@runCatching
                            val pageView = runCatching { XposedHelpers.callMethod(pageFrag, "getView") as? View }.getOrNull()
                            if (pageView != null && !isViewActuallyVisibleOnScreen(pageView)) {
                                childFragsCleaned++
                                clearRecyclerViewPoolsRecursive(pageView, 0, visited, isBackground = true, prunedFeedViews = pruned)
                                GenericLifecycleTeardown.enqueueOffscreenSubtree(pageView, "CommentPage:comment_page", "评论区")
                                val pageChildFm = runCatching { XposedHelpers.callMethod(pageFrag, "getChildFragmentManager") }.getOrNull()
                                val subList = pageChildFm?.let {
                                    runCatching { XposedHelpers.callMethod(it, "getFragments") as? List<*> }.getOrNull()
                                }
                                if (subList != null) {
                                    for (sf in subList) {
                                        if (sf == null || !isInnerLeakProneFragment(sf.javaClass.name)) continue
                                        val sfView = runCatching { XposedHelpers.callMethod(sf, "getView") as? View }.getOrNull() ?: continue
                                        if (sfView === pageView || isViewActuallyVisibleOnScreen(sfView)) continue
                                        childFragsCleaned++
                                        clearRecyclerViewPoolsRecursive(sfView, 0, visited, isBackground = true, prunedFeedViews = pruned)
                                        GenericLifecycleTeardown.enqueueOffscreenSubtree(sfView, "CommentSub:${sf.javaClass.simpleName}", "评论区")
                                    }
                                }
                            }
                        }
                    }

                    GenericLifecycleTeardown.enqueueOffscreenMainActivityScan(reason = "评论关闭顺带清理")

                    if (stripped[0] > 0) {
                        HostRuntime.recordViewsStripped("comment:$fragSimple", stripped[0])
                    }

                    // 3. 节流联动清理 Fresco 内存缓存与图片/动图/Emoji 池
                    val now = System.currentTimeMillis()
                    var frescoCleared = false
                    val prevFresco = lastCommentFrescoClearAt.get()
                    if ((visited[0] > 0 || stripped[0] > 0 || childFragsCleaned > 0) &&
                        now - prevFresco >= 5_000L &&
                        lastCommentFrescoClearAt.compareAndSet(prevFresco, now)
                    ) {
                        frescoCleared = runCatching {
                            val cache = getTrimTargetCache(cl)
                            val inited = (cache.frescoHasBeenInitialized?.invoke(null) as? Boolean) == true
                            if (inited) {
                                val pipeline = cache.frescoGetImagePipeline?.invoke(null)
                                if (pipeline != null) {
                                    findCachedMethod(pipelineClearBitmapCache, pipeline.javaClass, "clearMemoryCaches", 0)?.invoke(pipeline)
                                    true
                                } else false
                            } else false
                        }.getOrDefault(false)
                        GenericLifecycleTeardown.trimFrescoAndImagePoolsForeground(cl, critical = false)
                    }

                    val prevLog = lastCommentFragCleanAt.get()
                    if ((visited[0] > 0 || stripped[0] > 0 || childFragsCleaned > 0) &&
                        now - prevLog >= 1_200L &&
                        lastCommentFragCleanAt.compareAndSet(prevLog, now)
                    ) {
                        HostRuntime.log(
                            LogLevel.HIT,
                            "LEAK",
                            "评论区关闭即时清理",
                            "$fragSimple($trigger) | poolVisited=${visited[0]} | stripped=${stripped[0]} | childFrags=$childFragsCleaned | fresco=$frescoCleared"
                        )
                    }
                }
            }, 450L)
        }

        // Hook CommentListFragment: onDismiss / onHiddenChanged / onResume / onDestroyView
        runCatching {
            val commentListCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.comment.ui.CommentListFragment",
                cl
            ) ?: return@runCatching
            XposedBridge.hookAllMethods(commentListCls, "onDismiss", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val f = param.thisObject ?: return
                    scheduleCommentFragmentCleanup(f, "onDismiss", isDestroy = false)
                }
            })
            XposedBridge.hookAllMethods(commentListCls, "onHiddenChanged", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val hidden = param.args?.firstOrNull() as? Boolean ?: return
                    val f = param.thisObject ?: return
                    if (!hidden) {
                        val v = runCatching { XposedHelpers.callMethod(f, "getView") as? View }.getOrNull()
                        if (v != null) GenericLifecycleTeardown.restoreSoftDetachedSubtree(v)
                        return
                    }
                    scheduleCommentFragmentCleanup(f, "onHidden", isDestroy = false)
                }
            })
            XposedBridge.hookAllMethods(commentListCls, "onShow", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val f = param.thisObject ?: return
                    val v = runCatching { XposedHelpers.callMethod(f, "getView") as? View }.getOrNull() ?: return
                    GenericLifecycleTeardown.restoreSoftDetachedSubtree(v)
                }
            })
            XposedBridge.hookAllMethods(commentListCls, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val f = param.thisObject ?: return
                    val v = runCatching { XposedHelpers.callMethod(f, "getView") as? View }.getOrNull() ?: return
                    GenericLifecycleTeardown.restoreSoftDetachedSubtree(v)
                }
            })
            XposedBridge.hookAllMethods(commentListCls, "onDestroyView", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val f = param.thisObject ?: return
                    scheduleCommentFragmentCleanup(f, "onDestroyView", isDestroy = true)
                }
            })
        }

        // Hook CommentListPageFragment & CommentFeedFragment: onResume(恢复可逆挂起) / onDestroyView
        listOf(
            "com.ss.android.ugc.aweme.comment.ui.CommentListPageFragment",
            "com.ss.android.ugc.aweme.commentfeed.CommentFeedFragment"
        ).forEach { clsName ->
            runCatching {
                val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(cls, "onResume", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val f = param.thisObject ?: return
                        val v = runCatching { XposedHelpers.callMethod(f, "getView") as? View }.getOrNull() ?: return
                        GenericLifecycleTeardown.restoreSoftDetachedSubtree(v)
                    }
                })
                XposedBridge.hookAllMethods(cls, "onDestroyView", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val f = param.thisObject ?: return
                        scheduleCommentFragmentCleanup(f, "onDestroyView", isDestroy = true)
                    }
                })
            }
        }

        // Round 3 字节码实证：KeyboardFragment.onDestroyView() 未取消 g/h/i 动画器；
        // CommentKeyboardFragmentPanel.onDestroy() 未取消 bgSDAnim 且未断开离屏 containerView / mOutWrapper。
        runCatching {
            val kbFragCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.keyboard.KeyboardFragment",
                cl
            ) ?: return@runCatching
            XposedBridge.hookAllMethods(kbFragCls, "onDestroyView", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val inst = param.thisObject ?: return
                    cancelAndClearAnimatorFieldSafely(inst, "g")
                    cancelAndClearAnimatorFieldSafely(inst, "h")
                    cancelAndClearAnimatorFieldSafely(inst, "i")
                }
            })
        }

        runCatching {
            val kbPanelCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.comment.keyboard.ref.CommentKeyboardFragmentPanel",
                cl
            ) ?: return@runCatching
            XposedBridge.hookAllMethods(kbPanelCls, "onDestroy", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val inst = param.thisObject ?: return
                    cancelAndClearAnimatorFieldSafely(inst, "bgSDAnim")
                    clearDetachedViewFieldSafely(inst, "containerView")
                    clearDetachedViewFieldSafely(inst, "mOutWrapper")
                }
            })
        }

        // Round 3 复核新增：RipsSessionListAdapter.LJLJLLL(int) 批量预创建持 LifecycleOwner 的 ViewHolder 进 k0: ArrayDeque，
        // LLD() 在 k0 空时自动按需 inflate（100% 可逆、零网络请求）。温和封顶预建数至 <= 4 并记录弱引用供后台清理。
        runCatching {
            val rsaCls = XposedHelpers.findClassIfExists(
                "com.ss.android.ugc.aweme.im.sdk.module.session.rips.list.RipsSessionListAdapter",
                cl
            ) ?: return@runCatching
            XposedHelpers.findMethodExactIfExists(
                rsaCls,
                "LJLJLLL",
                java.lang.Integer.TYPE
            )?.let { m ->
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val inst = param.thisObject ?: return
                        ripsSessionAdapters.add(inst)
                        val count = param.args?.firstOrNull() as? Int ?: return
                        if (count > MAX_RIPS_PREBUILT_HOLDERS) {
                            param.args[0] = MAX_RIPS_PREBUILT_HOLDERS
                        }
                    }
                })
            }
        }
    }

    private val ripsSessionAdapters: MutableSet<Any> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Any, Boolean>()))
    private const val MAX_RIPS_PREBUILT_HOLDERS = 4

    private fun clearRipsPrebuiltHoldersSafely() {
        val snapshot = synchronized(ripsSessionAdapters) {
            ArrayList(ripsSessionAdapters)
        }
        if (snapshot.isEmpty()) return
        runOnMainThread {
            snapshot.forEach { inst ->
                runCatching {
                    val field = XposedHelpers.findFieldIfExists(inst.javaClass, "k0") ?: return@runCatching
                    field.isAccessible = true
                    val deque = field.get(inst) ?: return@runCatching
                    XposedHelpers.callMethod(deque, "clear")
                }
                // Round 4 字节码实证：X (TransmitHandler) 在 LJZI 中用于投递 LX/1TEN（首帧打点 first_frame_track，不受 Z 门控）
                // 与 LX/1TEb（触发 onFirstFrameComplete() 并将 Z 置为 false，受 Z 门控）。
                // 仅在 Z == false（首帧完成回调已执行）且字段可读取时清理残留队列，避免中断 onFirstFrameComplete；
                // 若 Z 字段缺失则保守按 pendingFirstFrame=true 跳过。
                runCatching {
                    val pendingFirstFrame = XposedHelpers.findFieldIfExists(inst.javaClass, "Z")?.let { zf ->
                        zf.isAccessible = true
                        (zf.get(inst) as? Boolean) == true
                    } ?: true
                    if (!pendingFirstFrame) {
                        val handlerField = XposedHelpers.findFieldIfExists(inst.javaClass, "X") ?: return@runCatching
                        handlerField.isAccessible = true
                        val handler = handlerField.get(inst) as? Handler ?: return@runCatching
                        handler.removeCallbacksAndMessages(null)
                    }
                }
            }
        }
    }

    /**
     * Round 4 字节码实证（StandardServiceManager.LIZ + LX/0Ulh + SearchResultActivity.onDestroy + X.1Raq.LIZ + X.1Rav/X.1Rai）：
     * StandardServiceManager.LIZ 结构为 ConcurrentHashMap<String(bid), ConcurrentHashMap<Class<?>, Object>>，
     * 外层 key 是 bid（如 "default_bid"），内层 key 才是 X.1SPr Class。
     * BDX XPool 的 LruCache(3) 在 entryRemoved(true) 时调用 BulletCardView.release()，
     * 必须在主线程且仅在退后台非听声态触发释放；使用 getFindLoadedClassMethod() 零 <clinit> 副作用。
     */
    private fun clearBdxXPoolCachesSafely(cl: ClassLoader) {
        val hostApp = HostRuntime.appContext as? Application ?: return
        if (isBackgroundAudioActive(hostApp)) return
        val flc = getFindLoadedClassMethod() ?: return
        val ssmCls = runCatching {
            flc.invoke(cl, "com.bytedance.ies.bullet.service.base.standard.StandardServiceManager") as? Class<*>
        }.getOrNull() ?: return
        val sprCls = runCatching { flc.invoke(cl, "X.1SPr") as? Class<*> }.getOrNull() ?: return
        runOnMainThread {
            if (isBackgroundAudioActive(hostApp)) return@runOnMainThread
            runCatching {
                val mapField = XposedHelpers.findFieldIfExists(ssmCls, "LIZ") ?: return@runCatching
                mapField.isAccessible = true
                val outerMap = mapField.get(null) as? Map<*, *> ?: return@runCatching
                val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                outerMap.values.forEach { bidEntry ->
                    val innerMap = bidEntry as? Map<*, *> ?: return@forEach
                    val svc = innerMap[sprCls] ?: return@forEach
                    if (svc.javaClass.name != "X.1Raq") return@forEach
                    if (!visited.add(svc)) return@forEach
                    runCatching { XposedHelpers.callMethod(svc, "LIZ") }
                }
            }
        }
    }

    private fun cancelAndClearAnimatorFieldSafely(target: Any, fieldName: String) {
        val action = Runnable {
            runCatching {
                val field = XposedHelpers.findFieldIfExists(target.javaClass, fieldName) ?: return@runCatching
                if (Modifier.isStatic(field.modifiers)) return@runCatching
                field.isAccessible = true
                val anim = field.get(target) as? Animator ?: return@runCatching
                anim.removeAllListeners()
                if (anim is ValueAnimator) {
                    anim.removeAllUpdateListeners()
                }
                anim.cancel()
                field.set(target, null)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            runOnMainThread { action.run() }
        }
    }

    private fun clearDetachedViewFieldSafely(target: Any, fieldName: String) {
        runCatching {
            val field = XposedHelpers.findFieldIfExists(target.javaClass, fieldName) ?: return@runCatching
            if (Modifier.isStatic(field.modifiers) || !View::class.java.isAssignableFrom(field.type)) return@runCatching
            field.isAccessible = true
            val v = field.get(target) as? View ?: return@runCatching
            if (!v.isAttachedToWindow) {
                field.set(target, null)
            }
        }
    }

    private fun isInnerLeakProneFragment(fcn: String): Boolean {
        return fcn.endsWith(".CommentListPageFragment") ||
            fcn.endsWith(".CommentListFragment") ||
            fcn.endsWith(".CommentListPageDialogFragment") ||
            fcn.endsWith(".CommentFeedFragment") ||
            fcn.endsWith(".CommentFeedDialogFragment") ||
            fcn.endsWith(".AIAnalysisWrapperFragmentV2") ||
            fcn.endsWith(".KeyboardFragment") ||
            fcn.endsWith(".CommentInputFragment") ||
            fcn.endsWith(".FeedItemFragment") ||
            fcn.endsWith(".PostProfileCommonTabFragment") ||
            fcn.contains(".HorizonFragment")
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
    private fun checkAndTriggerHprofDumpOnce(app: Application) {
        val triggerFile = File(app.cacheDir, ".dyclean_dump_hprof")
        if (!triggerFile.exists()) return
        runCatching { triggerFile.delete() }
        if (!hprofDumping.compareAndSet(false, true)) return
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

    private fun syncHprofDumpWatcherState(app: Application) {
        if (!HostRuntime.config.verboseLogEnabled) return
        if (!hprofWatcherRunning.compareAndSet(false, true)) return
        Thread({
            try {
                while (HostRuntime.config.verboseLogEnabled) {
                    runCatching {
                        Thread.sleep(3_000L)
                        if (!HostRuntime.config.verboseLogEnabled) return@runCatching
                        checkAndTriggerHprofDumpOnce(app)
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
                    ExtremeMemSlimmer.onForegroundChanged(inBackground = false)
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
                        foregroundEpoch++
                        ExtremeMemSlimmer.onForegroundChanged(inBackground = true)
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
                            // v6.7.0：用帧预算 <= 2.5ms 分片清道夫替代同步全树拆解，彻底消除退场 150ms 卡顿，
                            // 同时全覆盖商城/直播/详情页/IM代理页等所有非保护 Activity
                            GenericLifecycleTeardown.enqueueDestroyedActivity(activity)
                            clearImmLeakedActivityRefs(activity)
                            if (activity.javaClass.name == ULTRA_DETAIL_ACTIVITY) {
                                scheduleStripDestroyedViewTree(activity, cl)
                            }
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
     * 退后台 1.0s 后自动触发内存回收与 Native 分配器物理页归还，
     * 避免退后台后长期占用过高内存；若检测到 DBgPlayService 退后台听声则降级保护音频不断流。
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
                    val bgAudioActive = isBackgroundAudioActive(app)
                    GenericLifecycleTeardown.notifyFrescoTrimmablesBackground(cl)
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
                        reason = if (bgAudioActive) "退后台音频保护回收" else "退后台自动深度回收",
                        allowVdexMadvise = true,
                        isAutoForegroundTrim = false,
                        isRealBackground = true,
                        bgAudioActive = bgAudioActive
                    )
                    if (cfg.rootAssistEnabled && !bgAudioActive) {
                        HostRuntime.notifyRootBackgroundTrim("抖音退后台协同")
                    }
                    if (!bgAudioActive) {
                        ExtremeMemSlimmer.triggerCppMemTrimAsync("退后台C++17标冷与归还", deepColdPageout = true)
                    } else {
                        HostRuntime.log(LogLevel.INFO, "LEAK", "检测到退后台音频播放", "已跳过预加载取消、热库裁剪与 Root 强清")
                    }
                } finally {
                    isTrimming.set(false)
                }
            }
        }
        pendingBgTrimRunnable = task
        mainHandler.postDelayed(task, 1000L)
    }

    /**
     * 销毁阶段多波次视图与引用清理：
     * 1. onDestroy 瞬间先拆核心 Adapter / DraweeController / UltraDetailFeedPanel；
     * 2. 延迟 400ms 再次深度递归解绑视图；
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
                // 已销毁页面立即移除 Yue.* 静态容器中的过期 Activity 引用
                cleanYuePluginDeadRefsSafely(aggressive = false)
                // 400ms 清理后 600ms 补查截断已销毁 Activity 业务视图强引用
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
     * 销毁后约 1000ms 精准断开已销毁非保护 Activity 业务子对象持有的 View/Drawable/Adapter 强引用；
     * 使用 IdentityHashMap 防环、绝不触碰系统框架与第三方模块静态根。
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

        // 关键：解绑抖音 VerticalViewPager / ViewPager / ViewPager2，释放离屏视频流 Fragment 视图树引用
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

    private val feedPoolLIZLLLFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val feedPoolLJFieldCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val x118yViewLJFFCache = ConcurrentHashMap<Class<*>, FieldSlot>()
    private val x118yViewLJCache = ConcurrentHashMap<Class<*>, FieldSlot>()

    @Volatile private var rvAndroidXCls: Class<*>? = null
    @Volatile private var rvSupportCls: Class<*>? = null
    @Volatile private var baseVvpCls: Class<*>? = null
    @Volatile private var poolClassTypesInited: Boolean = false

    private fun ensurePoolClassTypes(cl: ClassLoader?) {
        if (poolClassTypesInited || cl == null) return
        poolClassTypesInited = true
        rvAndroidXCls = runCatching { XposedHelpers.findClassIfExists("androidx.recyclerview.widget.RecyclerView", cl) }.getOrNull()
        rvSupportCls = runCatching { XposedHelpers.findClassIfExists("android.support.v7.widget.RecyclerView", cl) }.getOrNull()
        baseVvpCls = runCatching { XposedHelpers.findClassIfExists("com.ss.android.ugc.aweme.common.widget.BaseVerticalViewPager", cl) }.getOrNull()
    }

    private fun unwrapDetachedViewFromPoolItem(item: Any?): View? {
        if (item == null) return null
        if (item is View) {
            return if (!item.isAttachedToWindow && item.parent == null) item else null
        }
        val cls = item.javaClass
        if (cls.name == "X.118y") {
            val v1 = findCachedField(x118yViewLJFFCache, cls, "LJFF")?.get(item) as? View
            val v2 = v1 ?: (findCachedField(x118yViewLJCache, cls, "LJ")?.get(item) as? View)
            if (v2 != null && !v2.isAttachedToWindow && v2.parent == null) return v2
        }
        return null
    }

    private fun removeHashFromX118sLJ(poolObj: Any, removedItem: Any) {
        runCatching {
            val ljSparse = findCachedField(feedPoolLJFieldCache, poolObj.javaClass, "LJ")?.get(poolObj) as? SparseArray<*> ?: return
            val hc = removedItem.hashCode()
            val ihc = System.identityHashCode(removedItem)
            for (i in 0 until ljSparse.size()) {
                val set = ljSparse.valueAt(i) as? MutableSet<*> ?: continue
                set.remove(hc)
                if (ihc != hc) set.remove(ihc)
            }
        }
    }

    /**
     * v7.0.0 字节码实锤精准裁剪 X.118s：
     * 1. LIZJ (LinkedList[])：同时识别 View 与 X.118y 包装体；
     * 2. LIZLLL (SparseArray<LinkedList>)：此前漏清的二级回收桶；
     * 3. LJIIL (SparseArray<List<View>>)：修复此前误把 List 当 View 导致一次未清的致命 bug；
     * 4. 同步从 LJ (SparseArray<HashSet<Int>>) 移除对应 hash 保证内部状态一致。
     */
    private fun pruneX118sPoolSafely(poolObj: Any, isBackground: Boolean, prunedFeedViews: IntArray) {
        if (poolObj.javaClass.name != "X.118s") return
        val keepCount = if (isBackground) 0 else 1

        // 1. LIZJ: LinkedList[]
        runCatching {
            val lizjArr = findCachedField(feedPoolLIZJFieldCache, poolObj.javaClass, "LIZJ")?.get(poolObj) as? Array<*>
            if (lizjArr != null) {
                for (bucket in lizjArr) {
                    val list = bucket as? LinkedList<*> ?: continue
                    if (list.size <= keepCount) continue
                    val it = list.iterator()
                    while (list.size > keepCount && it.hasNext()) {
                        val item = it.next()
                        if (unwrapDetachedViewFromPoolItem(item) != null) {
                            it.remove()
                            if (item != null) removeHashFromX118sLJ(poolObj, item)
                            prunedFeedViews[0]++
                        }
                    }
                }
            }
        }

        // 2. LIZLLL: SparseArray<LinkedList>
        runCatching {
            val lizlll = findCachedField(feedPoolLIZLLLFieldCache, poolObj.javaClass, "LIZLLL")?.get(poolObj) as? SparseArray<*>
            if (lizlll != null) {
                for (i in 0 until lizlll.size()) {
                    val list = lizlll.valueAt(i) as? LinkedList<*> ?: continue
                    if (list.size <= keepCount) continue
                    val it = list.iterator()
                    while (list.size > keepCount && it.hasNext()) {
                        val item = it.next()
                        if (unwrapDetachedViewFromPoolItem(item) != null) {
                            it.remove()
                            if (item != null) removeHashFromX118sLJ(poolObj, item)
                            prunedFeedViews[0]++
                        }
                    }
                }
            }
        }

        // 3. LJIIL: SparseArray<List<View>>（之前误把 List 当 View 导致全漏）
        runCatching {
            val ljiil = findCachedField(feedPoolLJIILFieldCache, poolObj.javaClass, "LJIIL")?.get(poolObj) as? SparseArray<*>
            if (ljiil != null) {
                for (i in 0 until ljiil.size()) {
                    val entry = ljiil.valueAt(i)
                    if (entry is MutableList<*>) {
                        if (entry.size <= keepCount) continue
                        val it = entry.iterator()
                        while (entry.size > keepCount && it.hasNext()) {
                            val v = it.next()
                            if (unwrapDetachedViewFromPoolItem(v) != null) {
                                it.remove()
                                prunedFeedViews[0]++
                            }
                        }
                    } else if (unwrapDetachedViewFromPoolItem(entry) != null && i >= keepCount) {
                        ljiil.removeAt(i)
                        prunedFeedViews[0]++
                    }
                }
            }
        }
    }

    /**
     * 遍历 X.118s 全局静态注册表 LJIILL（覆盖首页推荐/关注/搜索/个人主页所有视频流实例）
     * 以及已加载时的直播布局全局 ViewPools.b。
     */
    private fun sweepGlobalX118sAndLiveViewPoolsSafely(cl: ClassLoader, isBackground: Boolean): Int {
        val pruned = intArrayOf(0)
        if (isDouyin41501()) {
            runCatching {
                val flc = getFindLoadedClassMethod()
                val x118sCls = (flc?.invoke(cl, "X.118s") as? Class<*>)
                    ?: XposedHelpers.findClassIfExists("X.118s", cl)
                val listField = x118sCls?.let { XposedHelpers.findFieldIfExists(it, "LJIILL") }
                listField?.isAccessible = true
                val globalList = listField?.get(null) as? List<*>
                if (globalList != null) {
                    val seen = IdentityHashMap<Any, Boolean>()
                    for (poolObj in globalList) {
                        if (poolObj != null && seen.put(poolObj, true) == null) {
                            pruneX118sPoolSafely(poolObj, isBackground, pruned)
                        }
                    }
                }
            }
        }
        // 已加载时顺带清理直播全局布局 ViewPools.b（绝不触发未加载类初始化）
        runCatching {
            val flc = getFindLoadedClassMethod() ?: return@runCatching
            val livePoolsCls = flc.invoke(cl, "com.bytedance.android.live.core.tetris.layout.ViewPools") as? Class<*>
                ?: return@runCatching
            val bField = XposedHelpers.findFieldIfExists(livePoolsCls, "b") ?: return@runCatching
            bField.isAccessible = true
            val map = bField.get(null) as? MutableMap<*, *> ?: return@runCatching
            val iter = map.entries.iterator()
            while (iter.hasNext()) {
                val v = iter.next().value
                if (v is View && !v.isAttachedToWindow && v.parent == null) {
                    runCatching { iter.remove(); pruned[0]++ }
                } else if (v is MutableCollection<*>) {
                    val ci = v.iterator()
                    while (ci.hasNext()) {
                        val item = ci.next()
                        if (item is View && !item.isAttachedToWindow && item.parent == null) {
                            runCatching { ci.remove(); pruned[0]++ }
                        }
                    }
                }
            }
        }
        return pruned[0]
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
        ensurePoolClassTypes(view.javaClass.classLoader)
        val isRv = (rvAndroidXCls?.isInstance(view) == true) ||
            (rvSupportCls?.isInstance(view) == true) ||
            view.javaClass.name.contains("RecyclerView")
        if (isRv) {
            runCatching {
                if (isBackground || !view.isShown) {
                    GenericLifecycleTeardown.clearRecyclerViewCacheAndPoolSafely(view)
                } else {
                    val pool = findCachedMethod(getRecycledViewPoolMethodCache, view.javaClass, "getRecycledViewPool", 0)
                        ?.invoke(view)
                    if (pool != null) {
                        findCachedMethod(poolClearMethodCache, pool.javaClass, "clear", 0)?.invoke(pool)
                    }
                }
            }
        }
        val isVvp = (baseVvpCls?.isInstance(view) == true) || view.javaClass.name.contains("VerticalViewPager")
        if (isDouyin41501() && isVvp) {
            runCatching {
                val adapter = findCachedMethod(pagerGetAdapterMethodCache, view.javaClass, "getAdapter", 0)
                    ?.invoke(view) ?: return@runCatching
                val poolField = findCachedAdapterPoolField(adapter.javaClass) ?: return@runCatching
                val poolObj = poolField.get(adapter) ?: return@runCatching
                pruneX118sPoolSafely(poolObj, isBackground, prunedFeedViews)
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
        val isImZoomProxy = simple.equals("IMViewZoomProxyActivityWrapper", ignoreCase = true) ||
            name.endsWith(".IMViewZoomProxyActivityWrapper")
        if (simple.equals("MainActivity", ignoreCase = true) ||
            name.endsWith(".main.MainActivity") ||
            name.contains(".splash.") ||
            simple.contains("Splash", ignoreCase = true) ||
            simple.contains("SettingNewVersion", ignoreCase = true) ||
            simple.contains("SettingActivity", ignoreCase = true) ||
            (!isImZoomProxy && name.contains(".im.")) ||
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
    // 3.5 二级页返回主页清理 + Yue.* 已销毁宿主引用清理 + 原生死 LiveData 观察者清理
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
                // Returning home is still foreground. Leave heavy work to onStop.
                // 同一后台线程严格串行：先释放 SQLite 缓存页，再立即归还 WCDB2/HarfBuzz 与分配器空闲页，避免双线程竞态
                backgroundWorker.execute {
                    runCatching { SQLiteDatabase.releaseMemory() }
                    runCatching {
                        ExtremeMemSlimmer.triggerPurgeAllocatorOnly("退出二级页返回主页归还($simpleFrom)")
                    }
                }
                HostRuntime.log(
                    LogLevel.HIT,
                    "LEAK",
                    "退出二级页返回主页清理",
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
     * 对 Yue.* (com.yuexin.panel) 静态容器执行安全隔离清理：
     * - 通过 ClassLoader.findLoadedClass 仅访问已加载类，绝不触发 <clinit>；
     * - 绝不删除任何配置项、字符串、续火/语音/评论设置或活跃/附着中 View 与 Application Context；
     * - 仅删除关联已销毁宿主 Activity (state == 2) 的过期条目（同步解绑其离屏 View DraweeController），
     *   严禁清理 state == 1 detached View（防菜单白板），且绝不触碰 com.example.dyhelper。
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
                "第三方插件过期引用清理",
                "扫描已加载=${loadedCls}类 | 清理=$removed (deadAct=$deadCnt)"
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
    // 4. 静态 GC Root 泄漏孤岛主动断链（页面销毁 & 高压回收双触发）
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

        // 4.2 详情页无活跃实例或高压回收时，清理 DetailPreloadV3 Nita 预加载池（跨版本安全）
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

            // 4.8 切断 X.1j22.LJII -> ProxyPhoneWindowV2.mContext -> 已销毁 Activity 静态强链
            runCatching {
                val cls = XposedHelpers.findClassIfExists(OBF_415_FRAME_METRICS_TRACKER, cl) ?: return@runCatching
                val field = XposedHelpers.findFieldIfExists(cls, "LJII") ?: return@runCatching
                val win = field.get(null) as? android.view.Window ?: return@runCatching
                val act = unwrapActivity(win.context)
                val stale = (destroyedActivity != null && act === destroyedActivity) ||
                    act == null ||
                    act.isFinishing ||
                    act.isDestroyed
                if (stale) {
                    val clearMethod = XposedHelpers.findMethodExactIfExists(cls, "LIZ")
                    if (clearMethod != null) {
                        clearMethod.invoke(null)
                    } else {
                        field.set(null, null)
                    }
                }
            }

            // 4.9 兜底清理 MessagesFragment3.E 静态 Activity 强引用（仅在类已加载且指向已销毁/正在结束的 Activity 时置空）
            runCatching {
                val flc = getFindLoadedClassMethod() ?: return@runCatching
                val msgCls = flc.invoke(cl, "com.ss.android.ugc.aweme.im.sdk.module.session.rips.MessagesFragment3") as? Class<*>
                    ?: return@runCatching
                val field = XposedHelpers.findFieldIfExists(msgCls, "E") ?: return@runCatching
                if (!Modifier.isStatic(field.modifiers) || !Activity::class.java.isAssignableFrom(field.type)) return@runCatching
                field.isAccessible = true
                val act = field.get(null) as? Activity ?: return@runCatching
                val stale = (destroyedActivity != null && act === destroyedActivity) || act.isFinishing || act.isDestroyed
                if (stale) {
                    field.set(null, null)
                }
            }

            // 4.10 兜底清理 SessionListPreUI2.E 静态单例（仅在明确持有已销毁/正在结束的 Activity l 时调 LIZIZ() 并断开 E，不触碰预初始化中 l==null 或活跃页）
            runCatching {
                val flc = getFindLoadedClassMethod() ?: return@runCatching
                val preCls = flc.invoke(cl, "com.ss.android.ugc.aweme.im.sdk.module.session.rips.list.preui.SessionListPreUI2") as? Class<*>
                    ?: return@runCatching
                val eField = XposedHelpers.findFieldIfExists(preCls, "E") ?: return@runCatching
                if (!Modifier.isStatic(eField.modifiers) || eField.type != preCls) return@runCatching
                eField.isAccessible = true
                val inst = eField.get(null) ?: return@runCatching
                val actField = XposedHelpers.findFieldIfExists(preCls, "l")?.apply { isAccessible = true }
                val act = actField?.get(inst) as? Activity
                val stale = act != null && (
                    (destroyedActivity != null && act === destroyedActivity) ||
                        act.isFinishing ||
                        act.isDestroyed
                    )
                if (stale) {
                    var destroyOk = false
                    runCatching {
                        XposedHelpers.findMethodExactIfExists(preCls, "LIZIZ")?.invoke(inst)
                        destroyOk = true
                    }
                    // Round 3 复核修复：LIZIZ() 在半初始化态 (h==false && x==null) 抛 NPE 时，
                    // 不仅跳过 removeObserver 与 E=null，还跳过 LJI(false)（解绑 RecyclerView adapter/layoutManager/decoration 与清 v/u/l/n.d）和 e=DESTROYED。
                    runCatching {
                        val gField = XposedHelpers.findFieldIfExists(preCls, "g")?.apply { isAccessible = true }
                        val gDone = (gField?.get(inst) as? Boolean) == true
                        if (!destroyOk || !gDone) {
                            val ljiOk = runCatching {
                                val ljiMethod = XposedHelpers.findMethodExactIfExists(
                                    preCls,
                                    "LJI",
                                    java.lang.Boolean.TYPE
                                ) ?: return@runCatching false
                                ljiMethod.invoke(inst, false)
                                (gField?.get(inst) as? Boolean) == true
                            }.getOrDefault(false)
                            if (!ljiOk) {
                                listOf("v", "u", "l").forEach { fn ->
                                    runCatching {
                                        XposedHelpers.findFieldIfExists(preCls, fn)
                                            ?.apply { isAccessible = true }
                                            ?.set(inst, null)
                                    }
                                }
                                runCatching {
                                    val nObj = XposedHelpers.findFieldIfExists(preCls, "n")
                                        ?.apply { isAccessible = true }
                                        ?.get(inst)
                                    if (nObj != null) {
                                        XposedHelpers.findFieldIfExists(nObj.javaClass, "d")
                                            ?.apply { isAccessible = true }
                                            ?.set(nObj, null)
                                    }
                                }
                                runCatching { gField?.set(inst, true) }
                            }
                        }
                    }
                    runCatching {
                        val stateField = XposedHelpers.findFieldIfExists(preCls, "e")?.apply { isAccessible = true }
                        val stateCls = stateField?.type
                        if (stateField != null && stateCls != null && stateCls.isEnum) {
                            val destroyedEnum = stateCls.enumConstants?.firstOrNull {
                                (it as? Enum<*>)?.name == "DESTROYED"
                            }
                            if (destroyedEnum != null && stateField.get(inst) !== destroyedEnum) {
                                stateField.set(inst, destroyedEnum)
                            }
                        }
                    }
                    runCatching {
                        val owner = XposedHelpers.findFieldIfExists(preCls, "a")
                            ?.apply { isAccessible = true }
                            ?.get(inst)
                        if (owner != null) {
                            val lc = XposedHelpers.callMethod(owner, "getLifecycle")
                            if (lc != null) {
                                XposedHelpers.callMethod(lc, "removeObserver", inst)
                            }
                        }
                    }
                    if (eField.get(null) === inst) {
                        eField.set(null, null)
                    }
                }
            }

            // 4.11 Round 5 兜底清理 FollowRedPointHelper.LJIILJJIL (Fragment) / LJIILL (FragmentActivity)
            // 正常由 BottomFollowTabRedPointComponent.run(104) 清理，异常销毁未走 104 时按严格已销毁守卫置空
            runCatching {
                val flc = getFindLoadedClassMethod() ?: return@runCatching
                val helperCls = flc.invoke(
                    cl,
                    "com.ss.android.ugc.aweme.follow.tetris.component.notice.bottom.FollowRedPointHelper"
                ) as? Class<*> ?: return@runCatching
                val fragBaseCls = XposedHelpers.findClassIfExists("androidx.fragment.app.Fragment", cl)
                XposedHelpers.findFieldIfExists(helperCls, "LJIILL")?.takeIf {
                    Modifier.isStatic(it.modifiers) && Activity::class.java.isAssignableFrom(it.type)
                }?.apply { isAccessible = true }?.let { actField ->
                    val act = actField.get(null) as? Activity
                    val stale = act != null && (
                        (destroyedActivity != null && act === destroyedActivity) ||
                            act.isFinishing ||
                            act.isDestroyed
                        )
                    if (stale) {
                        actField.set(null, null)
                    }
                }
                if (fragBaseCls != null) {
                    XposedHelpers.findFieldIfExists(helperCls, "LJIILJJIL")?.takeIf {
                        Modifier.isStatic(it.modifiers) && fragBaseCls.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true }?.let { fragField ->
                        val frag = fragField.get(null) ?: return@let
                        val fragAct = runCatching {
                            XposedHelpers.callMethod(frag, "getActivity") as? Activity
                        }.getOrNull()
                        val isAdded = runCatching {
                            (XposedHelpers.callMethod(frag, "isAdded") as? Boolean) == true
                        }.getOrDefault(false)
                        val isResumed = runCatching {
                            (XposedHelpers.callMethod(frag, "isResumed") as? Boolean) == true
                        }.getOrDefault(false)
                        val isDetached = runCatching {
                            (XposedHelpers.callMethod(frag, "isDetached") as? Boolean) == true
                        }.getOrDefault(false)
                        val stale = (destroyedActivity != null && fragAct === destroyedActivity) ||
                            (fragAct != null && (fragAct.isFinishing || fragAct.isDestroyed)) ||
                            (isDetached && !isAdded && !isResumed)
                        if (stale) {
                            fragField.set(null, null)
                        }
                    }
                }
            }

            // 4.12 Round 5 兜底清理 ProfileChangeDialogFragment.l（正常由 onDismiss 置空，直接 finish 宿主时防止残留；
            // 不清 fragAct == null 以免误杀 LX/0xOY.LIZ 刚 new 出来尚未 show() 的实例）
            runCatching {
                val flc = getFindLoadedClassMethod() ?: return@runCatching
                val dlgCls = flc.invoke(
                    cl,
                    "com.ss.android.ugc.aweme.im.profileswitch.ProfileChangeDialogFragment"
                ) as? Class<*> ?: return@runCatching
                val lField = XposedHelpers.findFieldIfExists(dlgCls, "l")?.takeIf {
                    Modifier.isStatic(it.modifiers) && dlgCls.isAssignableFrom(it.type)
                }?.apply { isAccessible = true } ?: return@runCatching
                val dlgFrag = lField.get(null) ?: return@runCatching
                val fragAct = runCatching {
                    XposedHelpers.callMethod(dlgFrag, "getActivity") as? Activity
                }.getOrNull() ?: return@runCatching
                val isAdded = runCatching {
                    (XposedHelpers.callMethod(dlgFrag, "isAdded") as? Boolean) == true
                }.getOrDefault(false)
                val isResumed = runCatching {
                    (XposedHelpers.callMethod(dlgFrag, "isResumed") as? Boolean) == true
                }.getOrDefault(false)
                val stale = !isResumed && (
                    (destroyedActivity != null && fragAct === destroyedActivity) ||
                        fragAct.isDestroyed ||
                        (!isAdded && fragAct.isFinishing)
                    )
                if (stale) {
                    lField.set(null, null)
                }
            }

            // 4.13 Round 6 审查新增：LynxViewContainerManager (X.1i3p.LIZLLL / X.1i3m.LIZJ)
            // classes48.dex 实证 ALCallbacksS704S0000000_51.onActivityDestroyed 为空实现，
            // 创建时使用 MutableContextWrapper(Activity)，仅当当前 baseContext 指向已销毁 Activity
            // 且容器不可见、未挂载窗口时，才在主线程复刻宿主释放链（VIEW_DESTROY -> LJIJJLI -> release -> null）。
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching {
                    val flc = getFindLoadedClassMethod() ?: return@runCatching
                    val mgrCls = flc.invoke(cl, "X.1i3p") as? Class<*> ?: return@runCatching
                    val l4Field = XposedHelpers.findFieldIfExists(mgrCls, "LIZLLL")?.takeIf {
                        Modifier.isStatic(it.modifiers) && View::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true } ?: return@runCatching
                    val bcv = l4Field.get(null) as? View ?: return@runCatching
                    val act = unwrapActivity(bcv.context) ?: return@runCatching
                    val isDeadAct = (destroyedActivity != null && act === destroyedActivity) || act.isDestroyed
                    if (!isDeadAct || bcv.visibility == View.VISIBLE || bcv.isAttachedToWindow) return@runCatching

                    runCatching {
                        val eventCls = flc.invoke(cl, "X.1i3r") as? Class<*> ?: return@runCatching
                        val destroyEnum = XposedHelpers.findFieldIfExists(eventCls, "VIEW_DESTROY")?.takeIf {
                            Modifier.isStatic(it.modifiers)
                        }?.get(null) ?: return@runCatching
                        val notifyMethod = XposedHelpers.findMethodExactIfExists(mgrCls, "LIZ", eventCls)?.takeIf {
                            Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE
                        } ?: return@runCatching
                        notifyMethod.invoke(null, destroyEnum)
                    }
                    runCatching { XposedHelpers.callMethod(bcv, "LJIJJLI") }
                    runCatching { XposedHelpers.callMethod(bcv, "release") }
                    l4Field.set(null, null)
                    runCatching {
                        val subCls = flc.invoke(cl, "X.1i3m") as? Class<*> ?: return@runCatching
                        val subField = XposedHelpers.findFieldIfExists(subCls, "LIZJ")?.takeIf {
                            Modifier.isStatic(it.modifiers)
                        }?.apply { isAccessible = true } ?: return@runCatching
                        if (subField.get(null) === bcv) {
                            subField.set(null, null)
                        }
                    }
                }

                // 4.14 Round 7 实证：SecLink (X.1Wj7.LIZIZ / X.1Wiy.LIZIZ) WebView 映射残留兜底
                // classes42.dex 实证正常 detach 会移除双 ConcurrentHashMap；若宿主销毁时未触发 detach，
                // 仅在 WebView 未挂载且其宿主 Activity 已 DESTROYED 时 CAS 移除（零 <clinit> 副作用）。
                runCatching {
                    val flc = getFindLoadedClassMethod() ?: return@runCatching
                    val secCls = flc.invoke(cl, "X.1Wj7") as? Class<*> ?: return@runCatching
                    val l2Field = XposedHelpers.findFieldIfExists(secCls, "LIZIZ")?.takeIf {
                        Modifier.isStatic(it.modifiers) &&
                            java.util.concurrent.ConcurrentHashMap::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true } ?: return@runCatching
                    val secMap = l2Field.get(null) as? java.util.concurrent.ConcurrentHashMap<*, *>
                        ?: return@runCatching
                    if (secMap.isEmpty()) return@runCatching
                    val auxMap = runCatching {
                        val auxCls = flc.invoke(cl, "X.1Wiy") as? Class<*> ?: return@runCatching null
                        val auxField = XposedHelpers.findFieldIfExists(auxCls, "LIZIZ")?.takeIf {
                            Modifier.isStatic(it.modifiers) &&
                                java.util.concurrent.ConcurrentHashMap::class.java.isAssignableFrom(it.type)
                        }?.apply { isAccessible = true } ?: return@runCatching null
                        auxField.get(null) as? java.util.concurrent.ConcurrentHashMap<*, *>
                    }.getOrNull()
                    for (entry in secMap.entries) {
                        val wv = entry.key as? WebView ?: continue
                        val entryVal = entry.value ?: continue
                        if (wv.isAttachedToWindow) continue
                        val act = unwrapActivity(wv.context) ?: continue
                        val isDead = (destroyedActivity != null && act === destroyedActivity) || act.isDestroyed
                        if (isDead && isLifecycleDestroyed(act)) {
                            if (secMap.remove(wv, entryVal)) {
                                auxMap?.get(wv)?.let { auxVal ->
                                    auxMap.remove(wv, auxVal)
                                }
                            }
                        }
                    }
                }

                // 4.15 Round 7 实证：AbilityCache (X.0VGP.LIZ) 内层 LinkedHashMap<FragmentActivity, IAbility> 兜底
                // classes10.dex 实证正常 ON_DESTROY 回调 remove(activity)，但非线程安全 LinkedHashMap 若漏回调会强留 Activity。
                // 严格主线程 + iterator.remove() + Lifecycle DESTROYED 校验，避免抢跑宿主观察者或 CME。
                runCatching {
                    val flc = getFindLoadedClassMethod() ?: return@runCatching
                    val cacheCls = flc.invoke(cl, "X.0VGP") as? Class<*> ?: return@runCatching
                    val l1Field = XposedHelpers.findFieldIfExists(cacheCls, "LIZ")?.takeIf {
                        Modifier.isStatic(it.modifiers) && java.util.Map::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true } ?: return@runCatching
                    val outerMap = l1Field.get(null) as? Map<*, *> ?: return@runCatching
                    for (vgo in outerMap.values) {
                        if (vgo == null) continue
                        val innerField = XposedHelpers.findFieldIfExists(vgo.javaClass, "LIZIZ")?.takeIf {
                            !Modifier.isStatic(it.modifiers) && java.util.Map::class.java.isAssignableFrom(it.type)
                        }?.apply { isAccessible = true } ?: continue
                        val innerMap = innerField.get(vgo) as? MutableMap<*, *> ?: continue
                        val it = innerMap.entries.iterator()
                        while (it.hasNext()) {
                            val key = it.next().key
                            val act = key as? Activity ?: continue
                            val isDead = (destroyedActivity != null && act === destroyedActivity) || act.isDestroyed
                            if (isDead && isLifecycleDestroyed(act)) {
                                it.remove()
                            }
                        }
                    }
                }

                // 4.16 Round 7 实证：PoiContainerLifecycleObserver (X.1EC9.LIZIZ / LIZJ) 兜底
                // classes32.dex 实证 observer.b 强持有 Activity，仅在 Activity DESTROYED 后仍残留时双参 CAS 移除并同步 LIZJ。
                runCatching {
                    val flc = getFindLoadedClassMethod() ?: return@runCatching
                    val poiCls = flc.invoke(cl, "X.1EC9") as? Class<*> ?: return@runCatching
                    val l2Field = XposedHelpers.findFieldIfExists(poiCls, "LIZIZ")?.takeIf {
                        Modifier.isStatic(it.modifiers) &&
                            java.util.concurrent.ConcurrentHashMap::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true } ?: return@runCatching
                    val l2Map = l2Field.get(null) as? java.util.concurrent.ConcurrentHashMap<*, *>
                        ?: return@runCatching
                    if (l2Map.isEmpty()) return@runCatching
                    val l3Map = XposedHelpers.findFieldIfExists(poiCls, "LIZJ")?.takeIf {
                        Modifier.isStatic(it.modifiers) &&
                            java.util.concurrent.ConcurrentHashMap::class.java.isAssignableFrom(it.type)
                    }?.apply { isAccessible = true }?.get(null) as? java.util.concurrent.ConcurrentHashMap<*, *>
                    for (entry in l2Map.entries) {
                        val key = entry.key as? String ?: continue
                        val obs = entry.value ?: continue
                        val actField = XposedHelpers.findFieldIfExists(obs.javaClass, "b")?.takeIf {
                            !Modifier.isStatic(it.modifiers) && Activity::class.java.isAssignableFrom(it.type)
                        }?.apply { isAccessible = true } ?: continue
                        val act = runCatching { actField.get(obs) as? Activity }.getOrNull() ?: continue
                        val isDead = (destroyedActivity != null && act === destroyedActivity) || act.isDestroyed
                        if (isDead && isLifecycleDestroyed(act)) {
                            if (l2Map.remove(key, obs)) {
                                l3Map?.remove(key)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * 校验 Activity 的 Lifecycle 是否已进入 DESTROYED（非 LifecycleOwner 或反射异常保守返回 false，绝不抢跑宿主 ON_DESTROY）。
     */
    private fun isLifecycleDestroyed(act: Activity): Boolean {
        return runCatching {
            val lifecycle = XposedHelpers.callMethod(act, "getLifecycle") ?: return false
            val state = XposedHelpers.callMethod(lifecycle, "getCurrentState") ?: return false
            (state as? Enum<*>)?.name == "DESTROYED"
        }.getOrDefault(false)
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
    // 5. Java 堆水位检测 + 前台/后台内存回收与手动回收
    // ------------------------------------------------------------------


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

    private fun budgetEligible(): Boolean {
        val cfg = HostRuntime.config
        val fg = foregroundActivityRef?.get() ?: return false
        return cfg.leakGuardEnabled && cfg.heapAutoTrimEnabled && startedActivityCount.get() > 0 &&
            !fg.isDestroyed && !fg.isFinishing && fg.hasWindowFocus() && isSafeForPseudoBackgroundTrim()
    }

    // Read /proc off main. Only the main thread owns lifecycle and budget state.
    private fun startNativeAndIdleSentinel(app: Application, cl: ClassLoader) {
        val budget = ForegroundBudget()
        val reading = AtomicBoolean(false)
        val sentinel = object : Runnable {
            override fun run() {
                mainHandler.postDelayed(this, 15_000L)
                if (!budgetEligible() || !reading.compareAndSet(false, true)) return
                val epoch = foregroundEpoch
                val requested = android.os.SystemClock.elapsedRealtime()
                try {
                    backgroundWorker.execute {
                        val sample = runCatching {
                            File("/proc/self/smaps_rollup").useLines { ForegroundBudget.parse(it) }
                        }.getOrNull()
                        reading.set(false)
                        mainHandler.post {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (epoch != foregroundEpoch || !budgetEligible() || now - requested > 5_000L) return@post
                            val (pss, swap) = sample ?: return@post
                            val due = budget.request(now, pss)
                            HostRuntime.log(LogLevel.HIT, "MEM_BUDGET", "fg-v1",
                                "epoch=$epoch elapsedMs=$now pssKb=$pss swapPssKb=$swap request=$due")
                            if (due) {
                                scheduleIdleActiveCacheTrim(app, cl, epoch, pss)
                            } else if (pss > ForegroundBudget.LIMIT_KB) {
                                val minGap = if (pss >= 1_250L * 1024L) 15_000L else 20_000L
                                val lastFallback = lastFgFallbackTrimAt.get()
                                if (now - lastFallback >= minGap && lastFgFallbackTrimAt.compareAndSet(lastFallback, now)) {
                                    triggerForegroundOverLimitGentleTrim(cl, pss, reasonTag = "前台超线定时兜底")
                                }
                            } else if (pss >= 1_080L * 1024L) {
                                val lastPre = lastFgPreemptiveTrimAt.get()
                                if (now - lastPre >= 40_000L && lastFgPreemptiveTrimAt.compareAndSet(lastPre, now)) {
                                    GenericLifecycleTeardown.trimFrescoAndImagePoolsForeground(cl, critical = false)
                                    GenericLifecycleTeardown.trimMainActivityOffscreenCaches(aggressive = false)
                                    ExtremeMemSlimmer.triggerForegroundColdPageTrimAsync("前台警戒预防冷页回收", pss)
                                }
                            }
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    reading.set(false)
                }
            }
        }
        mainHandler.postDelayed(sentinel, 15_000L)
    }

    private fun triggerForegroundOverLimitGentleTrim(cl: ClassLoader, pssKb: Long, reasonTag: String) {
        if (!budgetEligible()) return
        GenericLifecycleTeardown.trimFrescoAndImagePoolsForeground(cl, critical = true)
        GenericLifecycleTeardown.trimMainActivityOffscreenCaches(aggressive = true)
        clearMainActivityRecycledViewPoolsSafely(isBackground = false)
        removeHiddenCommentPageSafely(cl)
        cleanYuePluginDeadRefsSafely(aggressive = false)
        backgroundWorker.execute {
            runCatching {
                SQLiteDatabase.releaseMemory()
                if (!ExtremeMemSlimmer.triggerForegroundColdPageTrimAsync("$reasonTag[pssKb=$pssKb]", pssKb)) {
                    ExtremeMemSlimmer.triggerPurgeAllocatorOnly("$reasonTag[pssKb=$pssKb]")
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun scheduleIdleActiveCacheTrim(app: Application, cl: ClassLoader, epoch: Long, pssKb: Long) {
        val ticket = Any()
        if (!idleTrimTicket.compareAndSet(null, ticket)) return
        val handler = MessageQueue.IdleHandler {
            if (!idleTrimTicket.compareAndSet(ticket, null)) return@IdleHandler false
            if (epoch != foregroundEpoch || !budgetEligible()) return@IdleHandler false
            if (!isTrimming.compareAndSet(false, true)) return@IdleHandler false
            try {
                val (usedMb, maxMb) = readHeapMb()
                val overHardLimit = pssKb > ForegroundBudget.LIMIT_KB
                val cfg = HostRuntime.config
                GenericLifecycleTeardown.trimFrescoAndImagePoolsForeground(cl, critical = overHardLimit)
                GenericLifecycleTeardown.trimMainActivityOffscreenCaches(aggressive = overHardLimit)
                if (overHardLimit) {
                    executeTrimInternal(
                        app = app, cl = cl, beforeMb = usedMb, maxMb = maxMb,
                        trimLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                        clearAllFresco = true, extraTrimStackToTwo = cfg.trimStackEnabled, callGcHint = false,
                        reason = "前台预算超线回收[pssKb=$pssKb]", allowVdexMadvise = false,
                        isAutoForegroundTrim = false, isRealBackground = false,
                        skipNativePurge = true
                    )
                    GenericLifecycleTeardown.enqueueOffscreenMainActivityScan(reason = "前台预算超线离屏巡检")
                    backgroundWorker.execute {
                        runCatching {
                            SQLiteDatabase.releaseMemory()
                            if (!ExtremeMemSlimmer.triggerForegroundColdPageTrimAsync("前台预算超线冷页回收", pssKb)) {
                                ExtremeMemSlimmer.triggerPurgeAllocatorOnly("前台预算超线归还空闲页")
                            }
                        }
                    }
                } else {
                    executeTrimInternal(
                        app = app, cl = cl, beforeMb = usedMb, maxMb = maxMb,
                        trimLevel = ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
                        clearAllFresco = false, extraTrimStackToTwo = false, callGcHint = false,
                        reason = "前台预算温和回收[pssKb=$pssKb]", allowVdexMadvise = false,
                        isAutoForegroundTrim = false, isRealBackground = false,
                        skipNativePurge = true
                    )
                    clearMainActivityRecycledViewPoolsSafely(isBackground = false)
                    removeHiddenCommentPageSafely(cl)
                    cleanYuePluginDeadRefsSafely(aggressive = false)
                    backgroundWorker.execute {
                        runCatching {
                            SQLiteDatabase.releaseMemory()
                            if (!ExtremeMemSlimmer.triggerForegroundColdPageTrimAsync("前台预算预警冷页回收", pssKb)) {
                                ExtremeMemSlimmer.triggerPurgeAllocatorOnly("前台预算预警归还空闲页")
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
                idleTrimTicket.compareAndSet(ticket, null)
            }
        }
        // 超线场景下连刷 2.5s 无 Idle 时执行温和兜底，避免长期饿死
        mainHandler.postDelayed({
            if (pssKb > ForegroundBudget.LIMIT_KB && epoch == foregroundEpoch && idleTrimTicket.compareAndSet(ticket, null)) {
                runCatching { Looper.getMainLooper().queue.removeIdleHandler(handler) }
                triggerForegroundOverLimitGentleTrim(cl, pssKb, reasonTag = "前台超线Idle超时兜底")
            }
        }, 2_500L)
        // 兜底：若用户持续不停滑动超过 12 秒无 Idle，自动重置排队标志等下一轮
        mainHandler.postDelayed({
            if (idleTrimTicket.compareAndSet(ticket, null)) {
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
                        reason = "自动回收[高压线 ${criticalThreshold}MB]",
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
                        reason = "自动回收[警戒线 ${warnThreshold}MB]",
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
                reason = "用户手动触发立即回收",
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
        isRealBackground: Boolean = false,
        skipNativePurge: Boolean = false,
        bgAudioActive: Boolean = false
    ): Pair<Int, Int> {
        val effectiveBgAudioActive = bgAudioActive || (isRealBackground && isBackgroundAudioActive(app))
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
            if (clearNitaCacheExplicitly(cl, aggressive = aggressive || isRealBackground)) {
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

        // 6. 高压回收 / 退后台 / 手动回收：按音频门控决定是否取消视频预加载、清理离屏 View 池与原生内存页归还
        if (aggressive || isRealBackground) {
            runCatching { checkAndTriggerHprofDumpOnce(app) }
        }
        if (aggressive) {
            if (!effectiveBgAudioActive) {
                cancelVideoPreloadsSafely(cl, isRealBackground = isRealBackground)
            }
            sweepGlobalX118sAndLiveViewPoolsSafely(cl, isBackground = isRealBackground)
            clearMainActivityRecycledViewPoolsSafely(isBackground = isRealBackground)
            removeHiddenCommentPageSafely(cl)
            if (!skipNativePurge) {
                purgeNativeAllocatorSafely(
                    allowVdexMadvise = allowVdexMadvise,
                    isRealBackground = isRealBackground,
                    bgAudioActive = effectiveBgAudioActive
                )
            }
            if (isRealBackground && clearLifeServiceImCacheSafely(cl)) {
                actions.add("LsImClear")
            }
            cleanYuePluginDeadRefsSafely(aggressive = true)
            cleanHostDeadLiveDataObserversSafely(cl)
            PerfTurboEngine.allowHighThreadPoolCoreTimeoutIfInitialized(cl)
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
        clearNitaCacheExplicitly(cl, aggressive = false)
    }

    /**
     * 退后台 / 手动高压回收显式调用 com.bytedance.nita.Nita.LJ()：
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

    private fun clearNitaCacheExplicitly(cl: ClassLoader, aggressive: Boolean = false): Boolean {
        return runCatching {
            val cache = getTrimTargetCache(cl)
            val mField = cache.nitaMmFieldM
            val fField = cache.nitaMmFieldF
            if (mField != null && mField.get(null) == null) return@runCatching false
            if (fField != null && fField.get(null) == null) return@runCatching false
            val method = cache.nitaClearMethod ?: return@runCatching false
            val receiver = if (Modifier.isStatic(method.modifiers)) {
                null
            } else {
                cache.nitaCls?.let { XposedHelpers.findFieldIfExists(it, "INSTANCE")?.get(null) }
            }
            method.invoke(receiver)

            // 同步清理 Nita MemoryManager.g（ConcurrentHashMap<Int, ArrayList<String>>）中已销毁 Activity 的残留键值
            runCatching {
                val gMap = cache.nitaMmFieldG?.get(null) as? MutableMap<*, *>
                if (gMap != null && gMap.isNotEmpty()) {
                    val liveHashes = HashSet<Int>(8)
                    mainActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let {
                        liveHashes.add(System.identityHashCode(it))
                        liveHashes.add(it.hashCode())
                    }
                    foregroundActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let {
                        liveHashes.add(System.identityHashCode(it))
                        liveHashes.add(it.hashCode())
                    }
                    synchronized(stackLock) {
                        for (ref in nestedStack) {
                            val a = ref.get() ?: continue
                            if (!a.isFinishing && !a.isDestroyed) {
                                liveHashes.add(System.identityHashCode(a))
                                liveHashes.add(a.hashCode())
                            }
                        }
                    }
                    val iter = gMap.entries.iterator()
                    while (iter.hasNext()) {
                        val k = iter.next().key as? Int ?: continue
                        if (k !in liveHashes) {
                            runCatching { iter.remove() }
                        }
                    }
                }
            }

            // 高压/退后台时清理评论预加载缓存（仅在类已加载时反射，绝不触发类加载）
            if (aggressive) {
                runCatching {
                    val flc = getFindLoadedClassMethod() ?: return@runCatching
                    val preloadCls = flc.invoke(cl, "com.ss.android.ugc.aweme.ml.impl.comment.SmartCommentPreloadServiceImpl") as? Class<*>
                        ?: return@runCatching
                    val cacheField = XposedHelpers.findFieldIfExists(preloadCls, "preloadRealResultCache") ?: return@runCatching
                    cacheField.isAccessible = true
                    if (Modifier.isStatic(cacheField.modifiers)) {
                        (cacheField.get(null) as? MutableMap<*, *>)?.clear()
                    }
                }
            }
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
                    // 41.5.0 字节码 + liblynx.so 反汇编实证：
                    // 1) trimMemory(2) 已通过 X.1Rvm -> X.1Rvq.LIZ(2) 触发 onLowMemory() 与 nativeOnMemoryPressure(2)，切勿重复调用；
                    // 2) nativeCleanExternalCache() (0x31ddd0) 仅清空 GetExternalEnv/IsJSBTimingURLMatched 两个配置 KV map，并非图片/JS/模板缓存，故不调用。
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

    private fun hookBackgroundAudioService(cl: ClassLoader) {
        runCatching {
            val svcCls = XposedHelpers.findClassIfExists(DBG_PLAY_SERVICE_CLASS, cl) ?: return@runCatching
            XposedBridge.hookAllMethods(svcCls, "onStartCommand", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val svc = param.thisObject ?: return
                    dbgPlayServiceRef = WeakReference(svc)
                    dbgPlayServiceActiveCount.compareAndSet(0, 1)
                }
            })
            XposedBridge.hookAllMethods(svcCls, "onCreate", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val svc = param.thisObject ?: return
                    dbgPlayServiceRef = WeakReference(svc)
                }
            })
            XposedBridge.hookAllMethods(svcCls, "onDestroy", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val svc = param.thisObject
                    if (dbgPlayServiceRef?.get() === svc) {
                        dbgPlayServiceRef = null
                    }
                    dbgPlayServiceActiveCount.set(0)
                }
            })
        }
    }

    /**
     * 退后台听声音（DBgPlayService）活跃检测：
     * 综合检测宿主 DBgPlayService 存活及媒体会话状态，以及系统 AudioManager 媒体播放活跃状态。
     */
    fun isBackgroundAudioActive(app: Application): Boolean {
        val svc = dbgPlayServiceRef?.get()
        if (svc != null) {
            val hasSession = runCatching {
                val ms = XposedHelpers.getObjectField(svc, "j")
                if (ms != null) {
                    val isActive = runCatching { XposedHelpers.callMethod(ms, "isActive") as? Boolean }.getOrNull()
                    isActive == true
                } else {
                    false
                }
            }.getOrDefault(false)
            val hasStateFlag = runCatching {
                XposedHelpers.getBooleanField(svc, "i")
            }.getOrDefault(false)
            if (hasSession || hasStateFlag || dbgPlayServiceActiveCount.get() > 0) {
                return true
            }
        }
        val am = runCatching { app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
        if (am != null) {
            val musicActive = runCatching { am.isMusicActive }.getOrDefault(false)
            if (musicActive) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val hasMediaUsage = runCatching {
                        am.activePlaybackConfigurations.any { cfg ->
                            val usage = cfg.audioAttributes?.usage
                            usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_UNKNOWN
                        }
                    }.getOrDefault(true)
                    if (hasMediaUsage) return true
                } else {
                    return true
                }
            }
        }
        return false
    }

    private fun cancelVideoPreloadsSafely(cl: ClassLoader, isRealBackground: Boolean = false) {
        val hostApp = HostRuntime.appContext as? Application
        if (hostApp != null && isBackgroundAudioActive(hostApp)) {
            return
        }
        runCatching {
            getTrimTargetCache(cl).ttCancelPreloadsMethod?.invoke(null)
        }.onFailure { err ->
            HostRuntime.log(LogLevel.WARN, "LEAK", "视频预加载取消跳过", err.message ?: "")
        }
        // v6.5.0 / Round 3 实证修正：
        // 1) AVMDLDataLoader.clearNetinfoCache() 安全保留；
        // 2) tryToClearCachesByUsedTime(long) 在 libavmdlv2.so 0x6b33c (vtable+0x148) 并非按时间清理：
        //    MDLFileManager(0x265078) 为空 ret(0xfb114)，MDLFileManagerNg(0x2693b8) 为 0x15fca8(忽视时间戳并 new(0x188) 追加 mdlUpload 目录)，
        //    必须停止调用；合法过期文件清理 JNI 为 cleanCacheDirForExpiredFiles(dir, expiredSec)（相对秒数），弱网禁流量下暂不删磁盘视频缓存。
        // 3) 后台非听声态顺带温和修剪 EnginePreloader 两个零淘汰 ConcurrentHashMap（LJJIIJ / LJJIIJZLJL）。
        backgroundWorker.execute {
            runCatching {
                val mdlCls = XposedHelpers.findClassIfExists(
                    "com.ss.mediakit.medialoader.AVMDLDataLoader",
                    cl
                ) ?: return@runCatching
                val inst = XposedHelpers.callStaticMethod(mdlCls, "getInstance") ?: return@runCatching
                runCatching { XposedHelpers.callMethod(inst, "clearNetinfoCache") }
            }
            if (isRealBackground) {
                runCatching { PerfTurboEngine.trimEnginePreloaderMapsSafely(maxKeep = 16) }
                runCatching { clearRipsPrebuiltHoldersSafely() }
                runCatching { clearBdxXPoolCachesSafely(cl) }
                // hostApp != null && !isBackgroundAudioActive 已确保仅在后台非听声态释放空闲 AudioTrack
                if (hostApp != null) {
                    runCatching { PerfTurboEngine.trimAudioTrackPoolsSafely(cl, keepMax = 0) }
                }
            }
        }
    }

    private fun removeHiddenCommentPageSafely(cl: ClassLoader) {
        if (!isDouyin41501()) return
        val cache = getTrimTargetCache(cl)
        val hostFragActCls = cache.hostFragActCls ?: return
        val candidateAct = foregroundActivityRef?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed && hostFragActCls.isInstance(it)
        } ?: mainActivityRef?.get()?.takeIf {
            !it.isFinishing && !it.isDestroyed && hostFragActCls.isInstance(it)
        } ?: return

        runOnMainThread {
            if (candidateAct.isFinishing || candidateAct.isDestroyed) return@runOnMainThread
            // 1. 原有 comment_page 宿主安全摘除（第 3 参 checkShowing = true，展示中自动跳过）
            runCatching {
                cache.commentHelperRemoveMethod?.invoke(null, candidateAct, true, true)
            }
            // 2. 41.5.0 巡检 supportFragmentManager 及 1 层 childFragmentManager 中堆积的隐藏评论 Fragment
            runCatching {
                val rootFm = XposedHelpers.callMethod(candidateAct, "getSupportFragmentManager") ?: return@runCatching
                val totalVisited = intArrayOf(0)
                val totalRemoved = intArrayOf(0)
                val totalPruned = intArrayOf(0)

                fun sweepFm(fm: Any, depth: Int) {
                    val frags = runCatching { XposedHelpers.callMethod(fm, "getFragments") as? List<*> }.getOrNull() ?: return
                    val hiddenComments = ArrayList<Any>()
                    for (item in frags) {
                        val f = item ?: continue
                        val fn = f.javaClass.name
                        val isCommentFrag = fn.endsWith(".CommentListPageFragment") ||
                            fn.endsWith(".CommentListFragment") ||
                            fn.endsWith(".CommentListPageDialogFragment") ||
                            fn.endsWith(".CommentFeedFragment")
                        if (isCommentFrag) {
                            val isResumed = (runCatching { XposedHelpers.callMethod(f, "isResumed") as? Boolean }.getOrNull()) == true
                            val isHidden = (runCatching { XposedHelpers.callMethod(f, "isHidden") as? Boolean }.getOrNull()) == true
                            val isAdded = (runCatching { XposedHelpers.callMethod(f, "isAdded") as? Boolean }.getOrNull()) == true
                            val fv = runCatching { XposedHelpers.callMethod(f, "getView") as? View }.getOrNull()
                            val shown = fv?.isShown == true
                            if (!shown && (isHidden || !isResumed)) {
                                // 清空 CommentRecyclerView(字段 t) 与整棵子视图池
                                val rv = runCatching { XposedHelpers.getObjectField(f, "t") as? View }.getOrNull()
                                if (rv != null) {
                                    clearRecyclerViewPoolsRecursive(rv, 0, totalVisited, isBackground = true, prunedFeedViews = totalPruned)
                                }
                                if (fv != null && fv !== rv) {
                                    clearRecyclerViewPoolsRecursive(fv, 0, totalVisited, isBackground = true, prunedFeedViews = totalPruned)
                                }
                                if (isAdded) {
                                    hiddenComments.add(f)
                                }
                            }
                        } else if (depth < 1) {
                            val childFm = runCatching { XposedHelpers.callMethod(f, "getChildFragmentManager") }.getOrNull()
                            if (childFm != null && childFm !== fm) {
                                sweepFm(childFm, depth + 1)
                            }
                        }
                    }
                    // 同一 FragmentManager 若堆积超过 1 个隐藏评论 Fragment，安全摘除较老的（保留最新 1 个热复用）
                    val stateSaved = (runCatching { XposedHelpers.callMethod(fm, "isStateSaved") as? Boolean }.getOrNull()) == true
                    if (!stateSaved && hiddenComments.size > 1) {
                        val tx = runCatching { XposedHelpers.callMethod(fm, "beginTransaction") }.getOrNull()
                        if (tx != null) {
                            for (idx in 0 until hiddenComments.size - 1) {
                                runCatching {
                                    XposedHelpers.callMethod(tx, "remove", hiddenComments[idx])
                                    totalRemoved[0]++
                                }
                            }
                            runCatching { XposedHelpers.callMethod(tx, "commitAllowingStateLoss") }
                        }
                    }
                }

                sweepFm(rootFm, 0)
                if (totalVisited[0] > 0 || totalRemoved[0] > 0) {
                    HostRuntime.log(
                        LogLevel.HIT,
                        "LEAK",
                        "隐藏评论 Fragment 巡检清理",
                        "removed=${totalRemoved[0]} | poolVisited=${totalVisited[0]}"
                    )
                }
            }
        }
    }

    private fun purgeNativeAllocatorSafely(
        allowVdexMadvise: Boolean,
        isRealBackground: Boolean = false,
        bgAudioActive: Boolean = false
    ) {
        backgroundWorker.execute {
            runCatching {
                if (allowVdexMadvise) {
                    val tag = if (isRealBackground) {
                        if (bgAudioActive) "退后台音频保护收缩" else "退后台联动深度收缩"
                    } else {
                        "前台冷页回收"
                    }
                    ExtremeMemSlimmer.triggerExtremeShrink(
                        tag,
                        deep = true,
                        includeHotRxp = isRealBackground && !bgAudioActive
                    )
                } else {
                    ExtremeMemSlimmer.triggerPurgeAllocatorOnly("前台回收异步归还Native页")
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
