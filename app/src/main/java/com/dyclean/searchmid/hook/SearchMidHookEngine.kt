package com.dyclean.searchmid.hook

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.dyclean.searchmid.model.HookNodeId
import com.dyclean.searchmid.model.HookNodeState
import com.dyclean.searchmid.model.LogLevel
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.atomic.AtomicLong

object SearchMidHookEngine {
    private const val TAB_PAGER_ADAPTER =
        "com.ss.android.ugc.aweme.discover.ui.intermediate.tab.SearchMiddleTabPagerAdapter"
    private const val GUESS_SEARCH_CARD =
        "com.ss.android.ugc.aweme.discover.ui.intermediate.SearchMidGuessSearchCard"
    private const val NA_TAB_CARD =
        "com.ss.android.ugc.aweme.discover.ui.intermediate.SearchMiddleNaTabCard"
    private const val REFRESH_LOAD_LAYOUT =
        "com.ss.android.ugc.aweme.discover.ui.intermediate.tab.SearchMiddleRefreshLoadLayout"

    private data class VisitSession(
        val containerName: String,
        var originalCards: String = "",
        var replaced: Boolean = false,
        var alreadyClean: Boolean = false
    )

    private val gateDepth = ThreadLocal.withInitial { 0 }
    private val visitSession = ThreadLocal<VisitSession?>()
    private val lastPrefetchLogAt = AtomicLong(0L)

    fun installAll(cl: ClassLoader, targets: ResolvedTargets) {
        HostRuntime.setResolveSource(targets.source)
        installAllNativeSwitch(cl, targets)
        installRenderGate(cl, targets)
        installConfigLoaders(cl, targets)
        installGuessPrefetchBlocker(cl, targets)
        installGlobalDowngrade(cl, targets)
        installFallbackCards(cl)
        installPullRefreshGuard(cl)

        val snap = HostRuntime.currentSnapshot()
        val hookedCount = snap.nodeStatuses.values.count { it.state == HookNodeState.HOOKED }
        val totalCount = HookNodeId.entries.size
        HostRuntime.log(
            LogLevel.INFO,
            "INIT",
            "Hook 挂载完成 ($hookedCount/$totalCount 就绪)",
            "定位方式: ${targets.source} | 抖音 ${snap.hostVersionName} (${snap.hostVersionCode})"
        )
        if (HostRuntime.config.debugToastEnabled) {
            SafeToast.show("DySearchClean 已就绪 ($hookedCount/$totalCount)")
        }
    }

    private fun installAllNativeSwitch(cl: ClassLoader, targets: ResolvedTargets) {
        val clsName = targets.allNativeSwitchClass
        val methodName = targets.allNativeSwitchMethod
        if (clsName.isNullOrBlank() || methodName.isNullOrBlank()) {
            HostRuntime.updateNodeStatus(HookNodeId.ALL_NATIVE_SWITCH, HookNodeState.NOT_FOUND, "", "未定位到全原生开关方法")
            return
        }
        val cls = XposedHelpers.findClassIfExists(clsName, cl)
        if (cls == null) {
            HostRuntime.updateNodeStatus(HookNodeId.ALL_NATIVE_SWITCH, HookNodeState.NOT_FOUND, "$clsName.$methodName", "类不存在")
            return
        }
        runCatching {
            val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = HostRuntime.config
                    if (cfg.masterEnabled && cfg.hookAllNativeSwitch) {
                        param.result = true
                    }
                }
            })
            if (hooks.isEmpty()) {
                HostRuntime.updateNodeStatus(HookNodeId.ALL_NATIVE_SWITCH, HookNodeState.NOT_FOUND, "$clsName.$methodName", "方法签名未匹配")
            } else {
                val state = if (HostRuntime.config.hookAllNativeSwitch) HookNodeState.HOOKED else HookNodeState.DISABLED
                HostRuntime.updateNodeStatus(HookNodeId.ALL_NATIVE_SWITCH, state, "$clsName.$methodName", "统一走官方全原生中间页")
            }
        }.onFailure {
            HostRuntime.updateNodeStatus(HookNodeId.ALL_NATIVE_SWITCH, HookNodeState.ERROR, "$clsName.$methodName", it.message ?: "挂载失败")
            HostRuntime.recordError("HOOK", "全原生开关挂载失败", it)
        }
    }

    private fun installRenderGate(cl: ClassLoader, targets: ResolvedTargets) {
        val engineClsName = targets.cachalotEngineClass
        val renderMethodName = targets.cachalotRenderMethod
        if (engineClsName.isNullOrBlank() || renderMethodName.isNullOrBlank()) {
            HostRuntime.updateNodeStatus(HookNodeId.RENDER_GATE, HookNodeState.NOT_FOUND, "", "未定位到渲染总口")
            return
        }
        val engineCls = XposedHelpers.findClassIfExists(engineClsName, cl)
        val feedModelCls = XposedHelpers.findClassIfExists(FeedModelHelper.FEED_MODEL_CLASS, cl)
        if (engineCls == null || feedModelCls == null) {
            HostRuntime.updateNodeStatus(HookNodeId.RENDER_GATE, HookNodeState.NOT_FOUND, "$engineClsName.$renderMethodName", "引擎类或 FeedModel 缺失")
            return
        }

        var fragmentHookCount = 0
        val fragments = listOf(
            TargetResolver.SEARCH_MIDDLE_CONTENT_FRAGMENT to "全原生页(SearchMiddleContentFragment)",
            TargetResolver.CONTAINER_INTERMEDIATE_FRAGMENT to "混合/前端页(ContainerIntermediateFragment)"
        )

        fragments.forEach { (fragName, fragLabel) ->
            val fragCls = XposedHelpers.findClassIfExists(fragName, cl) ?: return@forEach
            runCatching {
                val viewCreatedHooks = XposedBridge.hookAllMethods(fragCls, "onViewCreated", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        HostRuntime.syncConfigFromProvider(force = false)
                        notifyFragmentActivity(param.thisObject)
                        val nextDepth = (gateDepth.get() ?: 0) + 1
                        gateDepth.set(nextDepth)
                        if (nextDepth == 1) {
                            visitSession.set(VisitSession(containerName = fragLabel))
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        val remaining = ((gateDepth.get() ?: 1) - 1).coerceAtLeast(0)
                        gateDepth.set(remaining)
                        if (remaining == 0) {
                            val session = visitSession.get()
                            visitSession.set(null)
                            if (session != null) {
                                reportVisitSession(session)
                            }
                        }
                    }
                })
                if (viewCreatedHooks.isNotEmpty()) fragmentHookCount++

                XposedBridge.hookAllMethods(fragCls, "onResume", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        HostRuntime.syncConfigFromProvider(force = false)
                        notifyFragmentActivity(param.thisObject)
                    }
                })
            }.onFailure {
                HostRuntime.recordError("HOOK", "挂载 $fragLabel 生命周期失败", it)
            }
        }

        runCatching {
            val renderHooks = XposedBridge.hookAllMethods(engineCls, renderMethodName, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if ((gateDepth.get() ?: 0) <= 0) return
                    val cfg = HostRuntime.config
                    if (!cfg.masterEnabled || !cfg.hookRenderGate) return
                    val args = param.args ?: return
                    if (args.isEmpty()) return
                    val rawModel = args[0]
                    if (rawModel != null && !feedModelCls.isInstance(rawModel)) return

                    val summary = FeedModelHelper.inspectCards(rawModel, cl)
                    val session = visitSession.get()
                    if (summary.alreadyClean) {
                        session?.alreadyClean = true
                        session?.originalCards = summary.label
                        HostRuntime.recordPurifyHit(session?.containerName ?: "搜索中间页", summary.label)
                        return
                    }

                    val cleanModel = FeedModelHelper.createSingleHistoryFeedModel(cl)
                    if (cleanModel != null) {
                        args[0] = cleanModel
                        session?.replaced = true
                        session?.originalCards = summary.label
                        HostRuntime.recordPurifyHit(session?.containerName ?: "搜索中间页", summary.label)
                    }
                }
            })

            if (renderHooks.isEmpty() || fragmentHookCount == 0) {
                HostRuntime.updateNodeStatus(
                    HookNodeId.RENDER_GATE,
                    HookNodeState.NOT_FOUND,
                    "$engineClsName.$renderMethodName",
                    "入口 $fragmentHookCount/2, 渲染口 ${renderHooks.size}"
                )
            } else {
                val state = if (HostRuntime.config.hookRenderGate) HookNodeState.HOOKED else HookNodeState.DISABLED
                HostRuntime.updateNodeStatus(
                    HookNodeId.RENDER_GATE,
                    state,
                    "$engineClsName.$renderMethodName",
                    "双容器门控 ($fragmentHookCount/2) 已激活"
                )
            }
        }.onFailure {
            HostRuntime.updateNodeStatus(HookNodeId.RENDER_GATE, HookNodeState.ERROR, "$engineClsName.$renderMethodName", it.message ?: "挂载失败")
            HostRuntime.recordError("HOOK", "渲染总口挂载失败", it)
        }
    }

    private fun reportVisitSession(session: VisitSession) {
        val cfg = HostRuntime.config
        if (!cfg.masterEnabled) {
            HostRuntime.log(LogLevel.INFO, "VISIT", "总开关已关闭，搜索中间页按原样展示", "容器: ${session.containerName}")
            return
        }
        when {
            session.replaced -> {
                HostRuntime.log(
                    LogLevel.HIT,
                    "PURIFY",
                    "搜索中间页已净化（仅留搜索历史）",
                    "容器: ${session.containerName} | 原图纸: ${session.originalCards} -> 758327(历史)"
                )
                SafeToast.show("搜索净化生效：已去除推荐与瀑布流")
            }
            session.alreadyClean -> {
                HostRuntime.log(
                    LogLevel.HIT,
                    "PURIFY",
                    "搜索中间页源头已净化（仅留搜索历史）",
                    "容器: ${session.containerName} | 当前图纸: ${session.originalCards}"
                )
                SafeToast.show("搜索净化生效：仅保留搜索历史")
            }
            else -> {
                HostRuntime.log(
                    LogLevel.INFO,
                    "VISIT",
                    "进入搜索中间页（未触发新图纸刷新）",
                    "容器: ${session.containerName}"
                )
            }
        }
    }

    private fun notifyFragmentActivity(fragmentObj: Any?) {
        if (fragmentObj == null) return
        val activity = runCatching {
            XposedHelpers.callMethod(fragmentObj, "getActivity") as? Activity
        }.getOrNull()
        if (activity != null) {
            InAppDebugOverlay.markSearchPageActive(activity)
        }
    }

    private fun installConfigLoaders(cl: ClassLoader, targets: ResolvedTargets) {
        var successCount = 0
        val symbols = mutableListOf<String>()

        if (!targets.na2LoaderClass.isNullOrBlank() && !targets.na2LoaderMethod.isNullOrBlank()) {
            val cls = XposedHelpers.findClassIfExists(targets.na2LoaderClass, cl)
            if (cls != null) {
                runCatching {
                    val hooks = XposedBridge.hookAllMethods(cls, targets.na2LoaderMethod, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.masterEnabled || !cfg.hookConfigLoaders) return
                            val path = param.args?.firstOrNull() as? String ?: return
                            if (path.startsWith("intermediate/search_main_")) {
                                val clean = FeedModelHelper.createSingleHistoryFeedModel(cl)
                                if (clean != null) {
                                    param.result = clean
                                }
                            }
                        }
                    })
                    if (hooks.isNotEmpty()) {
                        successCount++
                        symbols.add("${targets.na2LoaderClass}.${targets.na2LoaderMethod}")
                    }
                }.onFailure {
                    HostRuntime.recordError("HOOK", "挂载本地图纸加载器失败", it)
                }
            }
        }

        if (!targets.generalProcessorClass.isNullOrBlank() && !targets.generalProcessorMethod.isNullOrBlank()) {
            val cls = XposedHelpers.findClassIfExists(targets.generalProcessorClass, cl)
            if (cls != null) {
                runCatching {
                    val hooks = XposedBridge.hookAllMethods(cls, targets.generalProcessorMethod, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.masterEnabled || !cfg.hookConfigLoaders) return
                            val scene = param.args?.getOrNull(1) as? String ?: return
                            if (scene == "general") {
                                val clean = FeedModelHelper.createSingleHistoryFeedModel(cl)
                                if (clean != null) {
                                    param.result = clean
                                }
                            }
                        }
                    })
                    if (hooks.isNotEmpty()) {
                        successCount++
                        symbols.add("${targets.generalProcessorClass}.${targets.generalProcessorMethod}")
                    }
                }.onFailure {
                    HostRuntime.recordError("HOOK", "挂载通用图纸加工出口失败", it)
                }
            }
        }

        if (!targets.fallbackAssetMethod.isNullOrBlank()) {
            val cls = XposedHelpers.findClassIfExists(TargetResolver.CONTAINER_INTERMEDIATE_FRAGMENT, cl)
            if (cls != null) {
                runCatching {
                    val hooks = XposedBridge.hookAllMethods(cls, targets.fallbackAssetMethod, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val cfg = HostRuntime.config
                            if (!cfg.masterEnabled || !cfg.hookConfigLoaders) return
                            val path = param.args?.getOrNull(1) as? String ?: return
                            if (path.startsWith("intermediate/search_main_")) {
                                val clean = FeedModelHelper.createSingleHistoryFeedModel(cl)
                                if (clean != null) {
                                    param.result = clean
                                }
                            }
                        }
                    })
                    if (hooks.isNotEmpty()) {
                        successCount++
                        symbols.add("ContainerIntermediateFragment.${targets.fallbackAssetMethod}")
                    }
                }.onFailure {
                    HostRuntime.recordError("HOOK", "挂载前端兜底图纸读取失败", it)
                }
            }
        }

        val state = when {
            successCount == 0 -> HookNodeState.NOT_FOUND
            HostRuntime.config.hookConfigLoaders -> HookNodeState.HOOKED
            else -> HookNodeState.DISABLED
        }
        HostRuntime.updateNodeStatus(
            HookNodeId.CONFIG_LOADERS,
            state,
            symbols.joinToString(" · "),
            "已接管 $successCount/3 个图纸源头"
        )
    }

    private fun installGuessPrefetchBlocker(cl: ClassLoader, targets: ResolvedTargets) {
        var successCount = 0
        val symbols = mutableListOf<String>()

        fun hookBooleanReturnFalse(clsName: String?, methodName: String?, label: String) {
            if (clsName.isNullOrBlank() || methodName.isNullOrBlank()) return
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: return
            runCatching {
                val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (!cfg.masterEnabled || !cfg.hookBlockGuessPrefetch) return
                        param.result = false
                        HostRuntime.recordBlockedPrefetch()
                        val now = System.currentTimeMillis()
                        if (now - lastPrefetchLogAt.get() > 800L) {
                            lastPrefetchLogAt.set(now)
                            HostRuntime.log(LogLevel.HIT, "NET", "已拦住猜你想搜后台预请求", "来源: $label ($clsName.$methodName)")
                        }
                    }
                })
                if (hooks.isNotEmpty()) {
                    successCount++
                    symbols.add("$clsName.$methodName")
                }
            }.onFailure {
                HostRuntime.recordError("HOOK", "挂载猜搜预请求阻断失败 ($label)", it)
            }
        }

        hookBooleanReturnFalse(targets.guessPrefetchNaClass, targets.guessPrefetchNaMethod, "原生猜搜预取")
        hookBooleanReturnFalse(targets.guessPrefetchHostClass, targets.guessPrefetchHostMethod, "中间页宿主预取")

        val state = when {
            successCount == 0 -> HookNodeState.NOT_FOUND
            HostRuntime.config.hookBlockGuessPrefetch -> HookNodeState.HOOKED
            else -> HookNodeState.DISABLED
        }
        HostRuntime.updateNodeStatus(
            HookNodeId.GUESS_PREFETCH_BLOCK,
            state,
            symbols.joinToString(" · "),
            "已阻断 $successCount/2 个预取入口"
        )
    }

    private fun installGlobalDowngrade(cl: ClassLoader, targets: ResolvedTargets) {
        val clsName = targets.globalDowngradeClass
        val methodName = targets.globalDowngradeMethod
        if (clsName.isNullOrBlank() || methodName.isNullOrBlank()) {
            HostRuntime.updateNodeStatus(HookNodeId.GLOBAL_DOWNGRADE, HookNodeState.NOT_FOUND, "", "未定位到官方降级开关")
            return
        }
        val cls = XposedHelpers.findClassIfExists(clsName, cl)
        if (cls == null) {
            HostRuntime.updateNodeStatus(HookNodeId.GLOBAL_DOWNGRADE, HookNodeState.NOT_FOUND, "$clsName.$methodName", "类不存在")
            return
        }
        runCatching {
            val hooks = XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = HostRuntime.config
                    if (!cfg.masterEnabled || !cfg.hookGlobalDowngrade) return
                    val scene = param.args?.firstOrNull() as? String ?: return
                    if (scene == "guess_you_search") {
                        param.result = true
                    }
                }
            })
            if (hooks.isEmpty()) {
                HostRuntime.updateNodeStatus(HookNodeId.GLOBAL_DOWNGRADE, HookNodeState.NOT_FOUND, "$clsName.$methodName", "方法未匹配")
            } else {
                val state = if (HostRuntime.config.hookGlobalDowngrade) HookNodeState.HOOKED else HookNodeState.DISABLED
                HostRuntime.updateNodeStatus(HookNodeId.GLOBAL_DOWNGRADE, state, "$clsName.$methodName", "guess_you_search 降级保险")
            }
        }.onFailure {
            HostRuntime.updateNodeStatus(HookNodeId.GLOBAL_DOWNGRADE, HookNodeState.ERROR, "$clsName.$methodName", it.message ?: "挂载失败")
            HostRuntime.recordError("HOOK", "官方降级位挂载失败", it)
        }
    }

    private fun installFallbackCards(cl: ClassLoader) {
        var successCount = 0
        val symbols = mutableListOf<String>()

        XposedHelpers.findClassIfExists(TAB_PAGER_ADAPTER, cl)?.let { cls ->
            runCatching {
                val hooks = XposedBridge.hookAllMethods(cls, "getItemCount", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (cfg.masterEnabled && cfg.hookFallbackCards) {
                            param.result = 0
                        }
                    }
                })
                if (hooks.isNotEmpty()) {
                    successCount++
                    symbols.add("TabPagerAdapter.getItemCount")
                }
            }.onFailure {
                HostRuntime.recordError("HOOK", "挂载瀑布流适配器兜底失败", it)
            }
        }

        XposedHelpers.findClassIfExists(GUESS_SEARCH_CARD, cl)?.let { cls ->
            runCatching {
                val hooks = XposedBridge.hookAllMethods(cls, "onBindData", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (cfg.masterEnabled && cfg.hookFallbackCards) {
                            collapseCardView(param.thisObject)
                            param.result = null
                        }
                    }
                })
                if (hooks.isNotEmpty()) {
                    successCount++
                    symbols.add("GuessSearchCard.onBindData")
                }
            }.onFailure {
                HostRuntime.recordError("HOOK", "挂载猜搜卡兜底失败", it)
            }
        }

        XposedHelpers.findClassIfExists(NA_TAB_CARD, cl)?.let { cls ->
            runCatching {
                val bindHooks = XposedBridge.hookAllMethods(cls, "bind", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (cfg.masterEnabled && cfg.hookFallbackCards) {
                            collapseCardView(param.thisObject)
                            param.result = null
                        }
                    }
                })
                val onBindHooks = XposedBridge.hookAllMethods(cls, "onBindData", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = HostRuntime.config
                        if (cfg.masterEnabled && cfg.hookFallbackCards) {
                            collapseCardView(param.thisObject)
                            param.result = null
                        }
                    }
                })
                if (bindHooks.isNotEmpty() || onBindHooks.isNotEmpty()) {
                    successCount++
                    symbols.add("NaTabCard.bind")
                }
            }.onFailure {
                HostRuntime.recordError("HOOK", "挂载瀑布流卡兜底失败", it)
            }
        }

        val state = when {
            successCount == 0 -> HookNodeState.NOT_FOUND
            HostRuntime.config.hookFallbackCards -> HookNodeState.HOOKED
            else -> HookNodeState.DISABLED
        }
        HostRuntime.updateNodeStatus(
            HookNodeId.FALLBACK_CARDS,
            state,
            symbols.joinToString(" · "),
            "已启用 $successCount/3 个防漏兜底"
        )
    }

    private fun collapseCardView(cardObj: Any?) {
        if (cardObj == null) return
        runCatching {
            val view = XposedHelpers.callMethod(cardObj, "getView") as? View ?: return
            view.visibility = View.GONE
            val lp = view.layoutParams
            if (lp != null) {
                lp.height = 0
                view.layoutParams = lp
            } else {
                view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0)
            }
        }
    }

    private fun installPullRefreshGuard(cl: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists(REFRESH_LOAD_LAYOUT, cl)
        if (cls == null) {
            HostRuntime.updateNodeStatus(HookNodeId.DISABLE_PULL_REFRESH, HookNodeState.NOT_FOUND, "SearchMiddleRefreshLoadLayout", "类未找到")
            return
        }
        runCatching {
            val hooks = XposedBridge.hookAllMethods(cls, "setOnRefresh", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = HostRuntime.config
                    if (!cfg.masterEnabled || !cfg.hookDisablePullRefresh) return
                    val view = param.thisObject as? View
                    view?.isEnabled = false
                    param.result = null
                }
            })
            if (hooks.isEmpty()) {
                HostRuntime.updateNodeStatus(HookNodeId.DISABLE_PULL_REFRESH, HookNodeState.NOT_FOUND, "SearchMiddleRefreshLoadLayout.setOnRefresh", "方法未匹配")
            } else {
                val state = if (HostRuntime.config.hookDisablePullRefresh) HookNodeState.HOOKED else HookNodeState.DISABLED
                HostRuntime.updateNodeStatus(HookNodeId.DISABLE_PULL_REFRESH, state, "SearchMiddleRefreshLoadLayout.setOnRefresh", "防止空下拉一直转圈")
            }
        }.onFailure {
            HostRuntime.updateNodeStatus(HookNodeId.DISABLE_PULL_REFRESH, HookNodeState.ERROR, "SearchMiddleRefreshLoadLayout.setOnRefresh", it.message ?: "挂载失败")
            HostRuntime.recordError("HOOK", "下拉刷新防护挂载失败", it)
        }
    }
}
