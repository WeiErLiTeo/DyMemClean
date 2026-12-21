package com.dyclean.searchmid.hook

import android.app.Application
import android.content.Context
import com.douplus.lite.Config
import com.douplus.lite.hook.CommentLongPressHook
import com.dyclean.searchmid.hostui.HostSettingsInjector
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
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
    }

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        HostRuntime.modulePath = startupParam.modulePath ?: ""
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName !in SUPPORTED_PACKAGES) return
        // Only hook Douyin's main UI process to avoid unnecessary work in push/daemon processes
        if (lpparam.processName != lpparam.packageName) return

        // v4.1.0：最早时机在抖音进程内伪装为 OPPO A5（PBAM00），不改系统全局属性或 ABI/FINGERPRINT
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
                            HostRuntime.recordError("LEAK", "防套娃内存护卫初始化失败", err)
                        }
                        runCatching {
                            PerfTurboEngine.install(cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("PERF", "极致性能瘦身引擎初始化失败", err)
                        }
                        runCatching {
                            AiKillerEngine.install(cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("PERF", "全域 AI 清零引擎初始化失败", err)
                        }
                        runCatching {
                            ExtremeMemSlimmer.install(app, cl)
                        }.onFailure { err ->
                            HostRuntime.recordError("LEAK", "极限内存腰斩引擎初始化失败", err)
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
