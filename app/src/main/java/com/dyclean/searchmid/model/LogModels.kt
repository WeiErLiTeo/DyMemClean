package com.dyclean.searchmid.model

import org.json.JSONArray
import org.json.JSONObject

enum class LogLevel(val code: String, val label: String) {
    INFO("INFO", "系统"),
    HIT("HIT", "命中"),
    WARN("WARN", "警告"),
    ERROR("ERROR", "报错");

    companion object {
        fun fromCode(code: String?): LogLevel = entries.firstOrNull { it.code == code } ?: INFO
    }
}

data class LogEntry(
    val timestamp: Long,
    val level: LogLevel,
    val tag: String,
    val summary: String,
    val detail: String = ""
) {
    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("ts", timestamp)
        put("lvl", level.code)
        put("tag", tag)
        put("msg", summary)
        if (detail.isNotEmpty()) put("dtl", detail)
    }

    companion object {
        fun fromJsonObject(obj: JSONObject): LogEntry = LogEntry(
            timestamp = obj.optLong("ts", System.currentTimeMillis()),
            level = LogLevel.fromCode(obj.optString("lvl", "INFO")),
            tag = obj.optString("tag", "CORE"),
            summary = obj.optString("msg", ""),
            detail = obj.optString("dtl", "")
        )

        fun fromJsonLine(line: String): LogEntry? = runCatching {
            fromJsonObject(JSONObject(line))
        }.getOrNull()
    }
}

enum class HookNodeId(
    val key: String,
    val title: String,
    val shortTitle: String,
    val plainDesc: String,
    val anchorDesc: String,
    val isCore: Boolean
) {
    ALL_NATIVE_SWITCH(
        key = "all_native_switch",
        title = "全原生通道并轨",
        shortTitle = "全原生",
        plainDesc = "把所有账号统一导进官方纯原生搜索中间页，跳过前端 Lynx 页面，保留历史卡返回刷新和分割线自动隐藏（切换后重启抖音生效）",
        anchorDesc = "LX/0hHA.LIZIZ() · search_middle_card_native_config",
        isCore = true
    ),
    RENDER_GATE(
        key = "render_gate",
        title = "渲染总口单卡裁剪",
        shortTitle = "渲染门控",
        plainDesc = "仅在搜索中间页创建期间生效，把页面图纸原地裁成只留搜索历史 758327，无视云端下发，不误伤搜索结果页",
        anchorDesc = "SearchMiddleContentFragment / ContainerIntermediateFragment + LX/0hUH.LJJJZ",
        isCore = true
    ),
    CONFIG_LOADERS(
        key = "config_loaders",
        title = "图纸读取源头替换",
        shortTitle = "源头图纸",
        plainDesc = "在本地和云端图纸加工出口同步替换为单卡 758327，防止前端参数构造提前加载",
        anchorDesc = "LX/0gzq.LIZ · LX/0hIb.LIZ · ContainerIntermediateFragment.bN",
        isCore = true
    ),
    GUESS_PREFETCH_BLOCK(
        key = "guess_prefetch_block",
        title = "猜你想搜后台预请求阻断",
        shortTitle = "断猜搜网",
        plainDesc = "拦住进搜索页瞬间后台偷跑的猜你想搜热词与返回预取网络请求",
        anchorDesc = "LX/0h7P.LJFF · LX/0h7L.LJIIJJI (MidGuessSearchRequestNa)",
        isCore = true
    ),
    GLOBAL_DOWNGRADE(
        key = "global_downgrade",
        title = "官方猜搜全局降级位",
        shortTitle = "官方降级",
        plainDesc = "在查询 guess_you_search 时返回启用降级，作为前端页面的兼容保险",
        anchorDesc = "LX/0qql.LIZ(\"guess_you_search\")",
        isCore = false
    ),
    FALLBACK_CARDS(
        key = "fallback_cards",
        title = "双列瀑布流与猜搜卡兜底",
        shortTitle = "卡片兜底",
        plainDesc = "将底部双列页数锁死为 0，并拦截 680883 / 166816 卡片绑定防止意外回退漏出",
        anchorDesc = "SearchMiddleTabPagerAdapter · SearchMiddleNaTabCard · SearchMidGuessSearchCard",
        isCore = false
    ),
    DISABLE_PULL_REFRESH(
        key = "disable_pull_refresh",
        title = "禁用搜索页下拉刷新",
        shortTitle = "禁下拉",
        plainDesc = "拿掉底部瀑布流后屏蔽搜索历史页的下拉刷新触发，避免往下拉一直转圈",
        anchorDesc = "SearchMiddleRefreshLoadLayout.setOnRefresh",
        isCore = false
    );

    companion object {
        fun fromKey(key: String): HookNodeId? = entries.firstOrNull { it.key == key }
    }
}

enum class HookNodeState(val code: String, val label: String) {
    PENDING("PENDING", "待上报"),
    HOOKED("HOOKED", "已挂载"),
    DISABLED("DISABLED", "已关闭"),
    NOT_FOUND("NOT_FOUND", "未定位"),
    ERROR("ERROR", "挂载失败");

    companion object {
        fun fromCode(code: String?): HookNodeState = entries.firstOrNull { it.code == code } ?: PENDING
    }
}

data class HookNodeStatus(
    val nodeId: HookNodeId,
    val state: HookNodeState = HookNodeState.PENDING,
    val symbol: String = "",
    val note: String = ""
)

data class RuntimeSnapshot(
    val hostPackage: String = "",
    val hostVersionName: String = "",
    val hostVersionCode: Long = 0L,
    val resolveSource: String = "",
    val lastHeartbeat: Long = 0L,
    val purifyHits: Int = 0,
    val blockedPrefetches: Int = 0,
    val mediaSaveHits: Int = 0,
    val errorCount: Int = 0,
    val lastContainer: String = "",
    val lastOriginalCards: String = "",
    val commentIconDebugInfo: String = "",
    // 防套娃内存护卫（LeakGuard）遥测字段
    val javaHeapUsedMb: Int = 0,
    val javaHeapMaxMb: Int = 0,
    val nestedStackDepth: Int = 0,
    val miniAppPreloadsBlocked: Int = 0,
    val activitiesTrimmed: Int = 0,
    val heapTrimCount: Int = 0,
    val lastHeapFreedMb: Int = 0,
    val totalHeapFreedMb: Int = 0,
    val perfTasksBlocked: Int = 0,
    val viewsStripped: Int = 0,
    val nodeStatuses: Map<HookNodeId, HookNodeStatus> = emptyMap()
) {
    fun toJson(): String {
        return JSONObject().apply {
            put("pkg", hostPackage)
            put("verName", hostVersionName)
            put("verCode", hostVersionCode)
            put("resSrc", resolveSource)
            put("hb", lastHeartbeat)
            put("hits", purifyHits)
            put("blk", blockedPrefetches)
            put("mediaHits", mediaSaveHits)
            put("err", errorCount)
            put("container", lastContainer)
            put("origCards", lastOriginalCards)
            put("iconDebug", commentIconDebugInfo)

            put("heapUsed", javaHeapUsedMb)
            put("heapMax", javaHeapMaxMb)
            put("stackDepth", nestedStackDepth)
            put("miniBlocked", miniAppPreloadsBlocked)
            put("actTrimmed", activitiesTrimmed)
            put("trimCount", heapTrimCount)
            put("lastFreed", lastHeapFreedMb)
            put("totalFreed", totalHeapFreedMb)
            put("perfBlocked", perfTasksBlocked)
            put("viewsStripped", viewsStripped)

            val arr = JSONArray()
            nodeStatuses.values.forEach { st ->
                arr.put(JSONObject().apply {
                    put("k", st.nodeId.key)
                    put("s", st.state.code)
                    put("sym", st.symbol)
                    put("n", st.note)
                })
            }
            put("nodes", arr)
        }.toString()
    }

    companion object {
        fun fromJson(raw: String?): RuntimeSnapshot {
            if (raw.isNullOrBlank()) return RuntimeSnapshot()
            return runCatching {
                val obj = JSONObject(raw)
                val map = mutableMapOf<HookNodeId, HookNodeStatus>()
                val arr = obj.optJSONArray("nodes")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = HookNodeId.fromKey(item.optString("k")) ?: continue
                        map[id] = HookNodeStatus(
                            nodeId = id,
                            state = HookNodeState.fromCode(item.optString("s")),
                            symbol = item.optString("sym", ""),
                            note = item.optString("n", "")
                        )
                    }
                }
                RuntimeSnapshot(
                    hostPackage = obj.optString("pkg", ""),
                    hostVersionName = obj.optString("verName", ""),
                    hostVersionCode = obj.optLong("verCode", 0L),
                    resolveSource = obj.optString("resSrc", ""),
                    lastHeartbeat = obj.optLong("hb", 0L),
                    purifyHits = obj.optInt("hits", 0),
                    blockedPrefetches = obj.optInt("blk", 0),
                    mediaSaveHits = obj.optInt("mediaHits", 0),
                    errorCount = obj.optInt("err", 0),
                    lastContainer = obj.optString("container", ""),
                    lastOriginalCards = obj.optString("origCards", ""),
                    commentIconDebugInfo = obj.optString("iconDebug", ""),
                    javaHeapUsedMb = obj.optInt("heapUsed", 0),
                    javaHeapMaxMb = obj.optInt("heapMax", 0),
                    nestedStackDepth = obj.optInt("stackDepth", 0),
                    miniAppPreloadsBlocked = obj.optInt("miniBlocked", 0),
                    activitiesTrimmed = obj.optInt("actTrimmed", 0),
                    heapTrimCount = obj.optInt("trimCount", 0),
                    lastHeapFreedMb = obj.optInt("lastFreed", 0),
                    totalHeapFreedMb = obj.optInt("totalFreed", 0),
                    perfTasksBlocked = obj.optInt("perfBlocked", 0),
                    viewsStripped = obj.optInt("viewsStripped", 0),
                    nodeStatuses = map
                )
            }.getOrDefault(RuntimeSnapshot())
        }
    }
}
