package com.dyclean.searchmid.hook

import android.app.Application
import android.app.Service
import android.content.Context
import android.content.Intent
import com.douplus.lite.Config
import com.douplus.lite.hook.CommentLongPressHook
import com.dyclean.searchmid.hostui.HostSettingsInjector
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicBoolean

class XposedEntry : IXposedHookZygoteInit, IXposedHookLoadPackage {
    companion object {
        private val SUPPORTED_PACKAGES = setOf(
            "com.ss.android.ugc.aweme",
            "com.ss.android.ugc.aweme.lite"
        )
        private val attachedOnce = AtomicBoolean(false)
        private val MANAGED_DAEMON_SUFFIXES = setOf("push", "pushservice", "smp", "diskclean", "bm")
    }

    /**
     * 子进程轻量治理分支：
     * 严守四不原则：不调用 HostRuntime.init()、不发 BridgeContract IPC、不读写宿主 SP/缓存、不加载 libdymemtrim.so。
     * 仅阻断子进程周期保活服务粘性重启与互保拉起。
     */
    private fun handleManagedSubProcessLightly(cl: ClassLoader, suffix: String) {
        val targetServiceClasses: List<String> = when (suffix) {
            "diskclean" -> listOf(
                "com.ss.android.ugc.aweme.storage.service.ExtendSystemCleanService",
                "com.oplus.phonemanager.appselfclean.service.AppSelfCleanService",
                "com.aweme.storage.JobService",
                "com.aweme.storage.EnlargeJobService"
            )
            "bm" -> listOf(
                "com.benchmark.BenchmarkService",
                "com.benchmark.collection.service.ByteBenchService"
            )
            else -> listOf( // :push / :pushservice / :smp
                "com.ss.android.message.PushJobService",
                "com.ss.android.message.NotifyService",
                "com.ss.android.message.log.LogService",
                "com.ss.android.ugc.aweme.process.KeepPushLaunchService",
                "com.ss.android.newmedia.redbadge.RedBadgePushProcessService",
                "com.xiaomi.push.service.XMPushService",
                "com.xiaomi.push.service.XMJobService",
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
                "com.bytedance.push.alliance.DsProcessService"
            )
        }
        val targetJobServiceClasses: List<String> = when (suffix) {
            "diskclean" -> listOf(
                "com.aweme.storage.CompatJobService",
                "com.aweme.storage.EnlargeCompatJobService"
            )
            "bm" -> emptyList()
            else -> listOf(
                "com.taobao.accs.internal.AccsJobService"
            )
        }

        // 普通 Service 子类（含实际继承 android.app.Service 的 JobService/EnlargeJobService/PushJobService/XMJobService）：
        // 拦截 onCreate/onStartCommand/onBind（严保 DBgPlayService 与 ttplayer）。
        for (svcName in targetServiceClasses) {
            runCatching {
                val cls = XposedHelpers.findClassIfExists(svcName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(cls, "onCreate", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val svc = param.thisObject as? Service
                        runCatching { svc?.stopSelf() }
                        param.result = null
                    }
                })
                XposedBridge.hookAllMethods(cls, "onStartCommand", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val svc = param.thisObject as? Service
                        runCatching { svc?.stopSelf() }
                        param.result = Service.START_NOT_STICKY
                    }
                })
                XposedBridge.hookAllMethods(cls, "onBind", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val intent = param.args?.firstOrNull() as? Intent
                        val comp = intent?.component?.className ?: svcName
                        if (comp.contains("DBgPlayService") || comp.contains("ttplayer", ignoreCase = true)) {
                            return
                        }
                        val svc = param.thisObject as? Service
                        runCatching { svc?.stopSelf() }
                        param.result = null
                    }
                })
            }
        }

        // 真正的 android.app.job.JobService 子类：
        // 保留 final onBind() Binder 握手，在 onStartJob() 直接返回 false（同步结束且不重调度，不冗余调 jobFinished）。
        for (jobSvcName in targetJobServiceClasses) {
            runCatching {
                val cls = XposedHelpers.findClassIfExists(jobSvcName, cl) ?: return@runCatching
                XposedBridge.hookAllMethods(cls, "onStartCommand", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val svc = param.thisObject as? Service
                        runCatching { svc?.stopSelf() }
                        param.result = Service.START_NOT_STICKY
                    }
                })
                XposedBridge.hookAllMethods(cls, "onStartJob", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = false
                    }
                })
                XposedBridge.hookAllMethods(cls, "onStopJob", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = false
                    }
                })
            }
        }

        if (suffix == "push" || suffix == "pushservice" || suffix == "smp") {
            listOf(
                "com.bytedance.alliance.core.AllianceServiceImpl" to "onMainProcessStart",
                "X.0D8P" to "LJJIJL",
                "X.0D6R" to "LJJIJL",
                "X.0C9i" to "run"
            ).forEach { (clsName, mName) ->
                runCatching {
                    val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return@runCatching
                    XposedBridge.hookAllMethods(cls, mName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            param.result = null
                        }
                    })
                }
            }
        }
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        HostRuntime.modulePath = startupParam.modulePath ?: ""
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in SUPPORTED_PACKAGES) return
        val procName = lpparam.processName ?: ""
        // 多进程硬隔离：
        // 1. isolatedProcess (:sandboxed_process*) 直接跳过
        if (procName.contains(":sandboxed_process")) return
        // 2. 非主进程必须在最前端分流：严守四不原则（不初始化 HostRuntime、不发 IPC、不读写 SP/磁盘、不加载 Native .so）
        if (procName != lpparam.packageName) {
            val suffix = procName.substringAfter(':', "")
            if (suffix in MANAGED_DAEMON_SUFFIXES) {
                handleManagedSubProcessLightly(lpparam.classLoader, suffix)
            }
            return
        }

        // v4.1.0：最早时机在抖音主进程内伪装为 OPPO A5（PBAM00），不改系统全局属性或 ABI/FINGERPRINT
        runCatching { ExtremeMemSlimmer.applyOppoA5BuildSpoofEarly() }

        val hostApkPath = lpparam.appInfo?.sourceDir ?: ""

        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "attach",
            Context::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!attachedOnce.compareAndSet(false, true)) return
                    val app = param.thisObject as? Application ?: return
                    val baseContext = param.args.firstOrNull() as? Context ?: app
                    val cl = app.classLoader ?: baseContext.classLoader ?: lpparam.classLoader

                    runCatching {
                        if (HostRuntime.modulePath.isBlank()) {
                            HostRuntime.modulePath = runCatching {
                                app.packageManager
                                    .getApplicationInfo("com.dyclean.searchmid", 0)
                                    .sourceDir ?: ""
                            }.getOrDefault("")
                        }

                        // 1. 核心运行时初始化（双环境配置同步 + 日志桥接；attach 阶段 applicationContext 尚未绑定，传 app 本身）
                        HostRuntime.init(app, lpparam.packageName)

                        // 2. 防套娃内存护卫（LeakGuard）+ 极致性能瘦身引擎（PerfTurbo）
                        runCatching {
                            MemoryGuardEngine.install(app, cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("LEAK", "内存治理模块初始化失败", err)
                        }
                        runCatching {
                            PerfTurboEngine.install(cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("PERF", "性能优化模块初始化失败", err)
                        }
                        runCatching {
                            AiKillerEngine.install(cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("PERF", "端侧AI精简模块初始化失败", err)
                        }
                        runCatching {
                            ExtremeMemSlimmer.install(app, cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("LEAK", "底层内存优化模块初始化失败", err)
                        }

                        // 3. 评论实况保存配置桥接与长按菜单 Hook
                        runCatching {
                            Config.init(app)
                            CommentLongPressHook.hook(cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("COMMENT", "评论实况模块初始化失败", err)
                        }

                        // 4. 抖音原生设置页寄生入口注入
                        runCatching {
                            HostSettingsInjector.registerLifecycle(app)
                        }.onFailure { err ->
                            HostRuntime.recordError("HOSTUI", "寄生设置入口生命周期注册失败", err)
                        }

                        // 5. 应用内零权限调试悬浮球
                        InAppDebugOverlay.install(app)

                        // 6. 搜索中间页净化引擎（预置精确符号或 DexKit 扫描）
                        if (TargetResolver.hasFastTarget(app, cl)) {
                            val targets = TargetResolver.resolve(app, cl, hostApkPath)
                            SearchMidHookEngine.installAll(cl, targets)
                        } else {
                            HostRuntime.log(LogLevel.INFO, "RESOLVE", "正在后台扫描当前版本特征，请稍候…")
                            Thread({
                                runCatching {
                                    val targets = TargetResolver.resolve(app, cl, hostApkPath)
                                    SearchMidHookEngine.installAll(cl, targets)
                                }.onFailure { err ->
                                    HostRuntime.recordError("BOOT", "后台特征扫描与挂载失败", err)
                                }
                            }, "DyClean-DexKitScan").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }.onFailure { err ->
                        HostRuntime.log(
                            LogLevel.ERROR,
                            "BOOT",
                            "插件初始化异常",
                            "${err.javaClass.simpleName}: ${err.message}"
                        )
                    }
                }
            }
        )
    }
}
