package com.dyclean.searchmid.hook

import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject

object FeedModelHelper {
    const val FEED_MODEL_CLASS = "com.ss.ugc.android.cachalot.core.model.FeedModel"
    private const val GSON_UTIL_CLASS = "com.ss.android.ugc.aweme.utils.GsonUtil"
    private const val GSON_CLASS = "com.google.gson.Gson"

    // Exact single-card native search history FeedModel cropped from assets/intermediate/search_main_na2.json
    private const val SINGLE_HISTORY_JSON = """{
  "business_data": [
    {
      "type": 758327,
      "data_id": "0",
      "data": {
        "raw_data": ""
      }
    }
  ],
  "render_info": [
    {
      "render_id": "0",
      "render_type": 0,
      "render_extra": {
        "card_type_name": "search_middle_na_history",
        "type": 758327
      }
    }
  ],
  "struct": {
    "id": "0",
    "layout_info": {},
    "children": [
      {
        "id": "1",
        "data_id": "0",
        "render_id": "0"
      }
    ]
  }
}"""

    data class CardSummary(
        val label: String,
        val totalCards: Int,
        val removedCount: Int,
        val alreadyClean: Boolean
    )

    private fun obtainGson(cl: ClassLoader): Any? {
        runCatching {
            val utilClass = XposedHelpers.findClass(GSON_UTIL_CLASS, cl)
            return XposedHelpers.callStaticMethod(utilClass, "getGson")
        }
        return runCatching {
            val gsonClass = XposedHelpers.findClass(GSON_CLASS, cl)
            gsonClass.getDeclaredConstructor().newInstance()
        }.getOrNull()
    }

    fun createSingleHistoryFeedModel(cl: ClassLoader): Any? {
        return runCatching {
            val gson = obtainGson(cl) ?: return null
            val feedModelClass = XposedHelpers.findClass(FEED_MODEL_CLASS, cl)
            XposedHelpers.callMethod(
                gson,
                "fromJson",
                arrayOf(String::class.java, Class::class.java),
                SINGLE_HISTORY_JSON,
                feedModelClass
            )
        }.onFailure {
            HostRuntime.recordError("FEED", "构造单卡历史 FeedModel 失败", it)
        }.getOrNull()
    }

    fun inspectCards(feedModel: Any?, cl: ClassLoader): CardSummary {
        if (feedModel == null) {
            return CardSummary(label = "空图纸", totalCards = 0, removedCount = 0, alreadyClean = false)
        }
        return runCatching {
            val gson = obtainGson(cl) ?: return CardSummary("未知图纸", 0, 0, false)
            val jsonStr = XposedHelpers.callMethod(gson, "toJson", feedModel) as? String
                ?: return CardSummary("未知图纸", 0, 0, false)
            val root = JSONObject(jsonStr)
            val bizArr = root.optJSONArray("business_data")
            if (bizArr == null || bizArr.length() == 0) {
                return CardSummary("空卡片列表", 0, 0, false)
            }
            val names = mutableListOf<String>()
            var removed = 0
            var hasHistory = false
            for (i in 0 until bizArr.length()) {
                val item = bizArr.optJSONObject(i) ?: continue
                val type = item.optInt("type", -1)
                when (type) {
                    758327 -> {
                        hasHistory = true
                        names.add("758327(历史)")
                    }
                    166816 -> {
                        removed++
                        names.add("166816(猜你想搜)")
                    }
                    680883 -> {
                        removed++
                        names.add("680883(双列瀑布流)")
                    }
                    1 -> {
                        removed++
                        names.add("1(Lynx前端页)")
                    }
                    else -> {
                        removed++
                        names.add("$type(其他)")
                    }
                }
            }
            CardSummary(
                label = names.joinToString(" + "),
                totalCards = bizArr.length(),
                removedCount = removed,
                alreadyClean = hasHistory && removed == 0 && bizArr.length() == 1
            )
        }.getOrDefault(CardSummary("解析跳过", 0, 0, false))
    }
}
