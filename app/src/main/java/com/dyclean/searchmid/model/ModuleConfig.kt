package com.dyclean.searchmid.model

import org.json.JSONObject

enum class FloatingMode(val value: Int, val label: String) {
    OFF(0, "关闭"),
    SEARCH_ONLY(1, "仅搜索页显示"),
    ALWAYS(2, "抖音内常驻");

    companion object {
        fun fromValue(v: Int): FloatingMode = entries.firstOrNull { it.value == v } ?: SEARCH_ONLY
    }
}

enum class ThemePalette(val value: String, val label: String) {
    EMERALD("emerald", "翡翠翠绿"),
    CYAN("cyan", "晴空青蓝"),
    AMBER("amber", "暖阳琥珀"),
    VIOLET("violet", "星云紫罗兰");

    companion object {
        fun fromValue(v: String?): ThemePalette =
            entries.firstOrNull { it.value == v } ?: EMERALD
    }
}

enum class DarkThemeMode(val value: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "始终浅色"),
    DARK("dark", "始终深色"),
    AMOLED("amoled", "AMOLED 纯黑");

    companion object {
        fun fromValue(v: String?): DarkThemeMode =
            entries.firstOrNull { it.value == v } ?: SYSTEM
    }
}

data class ModuleConfig(
    // 搜索净化全部原字段
    val masterEnabled: Boolean = true,
    val hookAllNativeSwitch: Boolean = true,
    val hookRenderGate: Boolean = true,
    val hookConfigLoaders: Boolean = true,
    val hookBlockGuessPrefetch: Boolean = true,
    val hookGlobalDowngrade: Boolean = true,
    val hookFallbackCards: Boolean = true,
    val hookDisablePullRefresh: Boolean = true,
    val floatingMode: FloatingMode = FloatingMode.SEARCH_ONLY,
    val debugToastEnabled: Boolean = true,
    val verboseLogEnabled: Boolean = true,
    val forceRescanToken: Long = 0L,
    // 评论实况保存字段
    val commentSaveEnabled: Boolean = true,
    val commentShowLiveBtn: Boolean = true,
    val commentShowVideoBtn: Boolean = true,
    val commentIconSizeDp: Int = 0,
    val commentIconOffsetDp: Int = 0,
    // 防套娃内存护卫（LeakGuard）字段
    val leakGuardEnabled: Boolean = true,
    val blockMiniAppPreload: Boolean = true,
    val trimStackEnabled: Boolean = true,
    val maxNestedStackDepth: Int = 3,
    val heapAutoTrimEnabled: Boolean = true,
    val heapWarnThresholdMb: Int = 360,
    val heapCriticalThresholdMb: Int = 480,
    // 极致性能瘦身（PerfTurbo v2.2.0）字段
    val stripDestroyedViews: Boolean = true,
    val disableTelemetryMonitors: Boolean = true,
    val disablePitayaAndHeavyPreload: Boolean = true,
    val disableAdAndLuckyPreload: Boolean = true,
    // Root 辅助协同（v6.8.0，仅在模块本体进程执行 su）
    val rootAssistEnabled: Boolean = true,
    // 本体 App Expressive 外观字段
    val themePalette: ThemePalette = ThemePalette.EMERALD,
    val darkThemeMode: DarkThemeMode = DarkThemeMode.SYSTEM,
    val useDynamicColor: Boolean = true,
    val useExpressiveMotion: Boolean = true,
    // 配置冲突消解时间戳（LWW，兼容旧 JSON 缺省 0）
    val updatedAt: Long = 0L
) {
    /**
     * 归一化边界，保证高压水位始终 >= 警戒水位 + 40 MB。
     */
    fun normalized(): ModuleConfig {
        val warn = heapWarnThresholdMb.coerceIn(240, 560)
        val minCritical = (warn + 40).coerceAtLeast(320)
        val critical = heapCriticalThresholdMb.coerceIn(minCritical, 680)
        return copy(
            commentIconSizeDp = commentIconSizeDp.coerceIn(0, 50),
            commentIconOffsetDp = commentIconOffsetDp.coerceIn(-30, 30),
            maxNestedStackDepth = maxNestedStackDepth.coerceIn(2, 5),
            heapWarnThresholdMb = warn,
            heapCriticalThresholdMb = critical
        )
    }

    fun toJson(): String {
        val safe = normalized()
        return JSONObject().apply {
            put("masterEnabled", safe.masterEnabled)
            put("hookAllNativeSwitch", safe.hookAllNativeSwitch)
            put("hookRenderGate", safe.hookRenderGate)
            put("hookConfigLoaders", safe.hookConfigLoaders)
            put("hookBlockGuessPrefetch", safe.hookBlockGuessPrefetch)
            put("hookGlobalDowngrade", safe.hookGlobalDowngrade)
            put("hookFallbackCards", safe.hookFallbackCards)
            put("hookDisablePullRefresh", safe.hookDisablePullRefresh)
            put("floatingMode", safe.floatingMode.value)
            put("debugToastEnabled", safe.debugToastEnabled)
            put("verboseLogEnabled", safe.verboseLogEnabled)
            put("forceRescanToken", safe.forceRescanToken)

            put("commentSaveEnabled", safe.commentSaveEnabled)
            put("commentShowLiveBtn", safe.commentShowLiveBtn)
            put("commentShowVideoBtn", safe.commentShowVideoBtn)
            put("commentIconSizeDp", safe.commentIconSizeDp)
            put("commentIconOffsetDp", safe.commentIconOffsetDp)

            put("leakGuardEnabled", safe.leakGuardEnabled)
            put("blockMiniAppPreload", safe.blockMiniAppPreload)
            put("trimStackEnabled", safe.trimStackEnabled)
            put("maxNestedStackDepth", safe.maxNestedStackDepth)
            put("heapAutoTrimEnabled", safe.heapAutoTrimEnabled)
            put("heapWarnThresholdMb", safe.heapWarnThresholdMb)
            put("heapCriticalThresholdMb", safe.heapCriticalThresholdMb)

            put("stripDestroyedViews", safe.stripDestroyedViews)
            put("disableTelemetryMonitors", safe.disableTelemetryMonitors)
            put("disablePitayaAndHeavyPreload", safe.disablePitayaAndHeavyPreload)
            put("disableAdAndLuckyPreload", safe.disableAdAndLuckyPreload)
            put("rootAssistEnabled", safe.rootAssistEnabled)

            put("themePalette", safe.themePalette.value)
            put("darkThemeMode", safe.darkThemeMode.value)
            put("useDynamicColor", safe.useDynamicColor)
            put("useExpressiveMotion", safe.useExpressiveMotion)
            put("updatedAt", safe.updatedAt)
        }.toString()
    }

    companion object {
        fun fromJson(raw: String?): ModuleConfig {
            if (raw.isNullOrBlank()) return ModuleConfig()
            return runCatching {
                val obj = JSONObject(raw)
                ModuleConfig(
                    masterEnabled = obj.optBoolean("masterEnabled", true),
                    hookAllNativeSwitch = obj.optBoolean("hookAllNativeSwitch", true),
                    hookRenderGate = obj.optBoolean("hookRenderGate", true),
                    hookConfigLoaders = obj.optBoolean("hookConfigLoaders", true),
                    hookBlockGuessPrefetch = obj.optBoolean("hookBlockGuessPrefetch", true),
                    hookGlobalDowngrade = obj.optBoolean("hookGlobalDowngrade", true),
                    hookFallbackCards = obj.optBoolean("hookFallbackCards", true),
                    hookDisablePullRefresh = obj.optBoolean("hookDisablePullRefresh", true),
                    floatingMode = FloatingMode.fromValue(obj.optInt("floatingMode", FloatingMode.SEARCH_ONLY.value)),
                    debugToastEnabled = obj.optBoolean("debugToastEnabled", true),
                    verboseLogEnabled = obj.optBoolean("verboseLogEnabled", true),
                    forceRescanToken = obj.optLong("forceRescanToken", 0L),

                    commentSaveEnabled = obj.optBoolean("commentSaveEnabled", true),
                    commentShowLiveBtn = obj.optBoolean("commentShowLiveBtn", true),
                    commentShowVideoBtn = obj.optBoolean("commentShowVideoBtn", true),
                    commentIconSizeDp = obj.optInt("commentIconSizeDp", 0),
                    commentIconOffsetDp = obj.optInt("commentIconOffsetDp", 0),

                    leakGuardEnabled = obj.optBoolean("leakGuardEnabled", true),
                    blockMiniAppPreload = obj.optBoolean("blockMiniAppPreload", true),
                    trimStackEnabled = obj.optBoolean("trimStackEnabled", true),
                    maxNestedStackDepth = obj.optInt("maxNestedStackDepth", 3),
                    heapAutoTrimEnabled = obj.optBoolean("heapAutoTrimEnabled", true),
                    heapWarnThresholdMb = obj.optInt("heapWarnThresholdMb", 360),
                    heapCriticalThresholdMb = obj.optInt("heapCriticalThresholdMb", 480),

                    stripDestroyedViews = obj.optBoolean("stripDestroyedViews", true),
                    disableTelemetryMonitors = obj.optBoolean("disableTelemetryMonitors", true),
                    disablePitayaAndHeavyPreload = obj.optBoolean("disablePitayaAndHeavyPreload", true),
                    disableAdAndLuckyPreload = obj.optBoolean("disableAdAndLuckyPreload", true),
                    rootAssistEnabled = obj.optBoolean("rootAssistEnabled", true),

                    themePalette = ThemePalette.fromValue(obj.optString("themePalette", ThemePalette.EMERALD.value)),
                    darkThemeMode = DarkThemeMode.fromValue(obj.optString("darkThemeMode", DarkThemeMode.SYSTEM.value)),
                    useDynamicColor = obj.optBoolean("useDynamicColor", true),
                    useExpressiveMotion = obj.optBoolean("useExpressiveMotion", true),
                    updatedAt = obj.optLong("updatedAt", 0L)
                ).normalized()
            }.getOrDefault(ModuleConfig())
        }
    }
}
