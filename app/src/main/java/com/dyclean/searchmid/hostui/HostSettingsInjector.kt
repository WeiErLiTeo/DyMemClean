package com.dyclean.searchmid.hostui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.dyclean.searchmid.hook.HostRuntime
import com.dyclean.searchmid.model.ModuleConfig
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 抖音原生设置页入口注入器。
 *
 * 在 SettingNewVersionActivity（及其子类，排除 .im.）的「通用设置」行正下方，
 * 动态插入一条宿主原生 CommonItemView（左标题 "DySearchClean"，右文字实时状态，左图标克隆宿主），
 * 点击打开全屏沉浸式原生寄生设置页，关闭时实时刷新入口行右文字。
 */
object HostSettingsInjector {

    private const val TAG = "HOSTUI_INJECT"
    private const val ANCHOR_TITLE = "通用设置"
    private const val TAG_ROW = "dyclean_settings_entry_row"
    private const val TAG_DIVIDER = "dyclean_settings_entry_divider"
    private val RETRY_DELAYS_MS = longArrayOf(0L, 400L, 1200L, 2600L)

    private val lifecycleRegistered = AtomicBoolean(false)

    @JvmStatic
    fun registerLifecycle(app: Application) {
        if (!lifecycleRegistered.compareAndSet(false, true)) return
        runCatching {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}

                override fun onActivityResumed(activity: Activity) {
                    runCatching {
                        if (isSettingsActivity(activity)) {
                            HostRuntime.syncConfigFromProvider(force = false)
                            scheduleInject(activity, 0)
                        }
                    }.onFailure {
                        HostRuntime.recordError(TAG, "设置页 onResume 调度入口注入失败", it)
                    }
                }

                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        }.onFailure {
            HostRuntime.recordError(TAG, "注册宿主设置页生命周期监听失败", it)
        }
    }

    private fun isSettingsActivity(activity: Activity): Boolean {
        val fullName = activity.javaClass.name
        if (fullName.startsWith("com.dyclean.searchmid")) return false
        var cls: Class<*>? = activity.javaClass
        while (cls != null && cls != Any::class.java) {
            val name = cls.name
            if (name.startsWith("android.") || name.startsWith("java.")) {
                return false
            }
            val simple = cls.simpleName
            if (simple == "SettingNewVersionActivity" ||
                simple == "DouYinSettingNewVersionActivity" ||
                simple == "SettingActivity" ||
                simple == "SettingNewActivity" ||
                simple == "GeneralSettingActivity"
            ) {
                return !name.contains(".im.")
            }
            if (name.contains("aweme.setting.ui") && simple.contains("Activity") && !name.contains(".im.")) {
                return true
            }
            cls = cls.superclass
        }
        return false
    }

    private fun scheduleInject(activity: Activity, attempt: Int) {
        if (activity.isFinishing || activity.isDestroyed || attempt >= RETRY_DELAYS_MS.size) {
            return
        }
        val decor = runCatching { activity.window?.decorView }.getOrNull() ?: return
        val delay = RETRY_DELAYS_MS[attempt]
        val task = Runnable {
            runCatching {
                if (activity.isFinishing || activity.isDestroyed) return@runCatching
                val allowFallbackAnchor = attempt == RETRY_DELAYS_MS.lastIndex
                if (!injectEntryRow(activity, allowFallbackAnchor)) {
                    scheduleInject(activity, attempt + 1)
                }
            }.onFailure {
                HostRuntime.recordError(TAG, "执行设置页入口注入失败 (attempt=$attempt)", it)
            }
        }
        if (delay <= 0L) {
            decor.post(task)
        } else {
            decor.postDelayed(task, delay)
        }
    }

    private fun injectEntryRow(activity: Activity, allowFallbackAnchor: Boolean): Boolean {
        val content = runCatching { activity.findViewById<ViewGroup>(android.R.id.content) }.getOrNull()
            ?: return false
        if (content.childCount == 0) return false

        // 若已注入过，直接刷新右文字状态并返回成功
        val existing = content.findViewWithTag<View>(TAG_ROW)
        if (existing != null) {
            refreshRowStatus(existing)
            return true
        }

        val itemClass = runCatching {
            activity.classLoader.loadClass(DouyinStyleSampler.ITEM_VIEW_CLASS)
        }.getOrNull() ?: return false

        val rows = ArrayList<View>(32)
        var anchor: View? = null
        val queue = ArrayDeque<View>()
        queue.add(content)
        var guard = 0
        while (!queue.isEmpty() && guard++ < 1800) {
            val v = queue.poll() ?: continue
            if (itemClass.isInstance(v)) {
                rows.add(v)
                if (anchor == null && readLeftText(v) == ANCHOR_TITLE) {
                    anchor = v
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    queue.add(v.getChildAt(i))
                }
            }
        }

        if (rows.isEmpty()) return false
        val targetAnchor = anchor ?: if (allowFallbackAnchor) rows.last() else return false
        val parent = targetAnchor.parent as? ViewGroup ?: return false

        val row = buildEntryRow(activity, itemClass, targetAnchor, parent) ?: return false
        val anchorIdx = parent.indexOfChild(targetAnchor)
        if (anchorIdx < 0) return false

        val insertIdx = anchorIdx + 1
        // 若同卡片内原本使用微细分割线，同步在「通用设置」与新入口行之间补齐同款分割线
        val sampleDivider = findSiblingDivider(parent, itemClass)
        if (sampleDivider != null && parent.findViewWithTag<View>(TAG_DIVIDER) == null) {
            val clonedDivider = cloneDividerView(activity, sampleDivider, parent)
            if (clonedDivider != null) {
                parent.addView(clonedDivider, insertIdx)
                parent.addView(row, insertIdx + 1)
                return true
            }
        }

        parent.addView(row, insertIdx)
        return true
    }

    private fun buildEntryRow(
        activity: Activity,
        itemClass: Class<*>,
        anchor: View,
        parent: ViewGroup
    ): View? {
        return runCatching {
            val ctor = itemClass.getConstructor(Context::class.java)
            val row = ctor.newInstance(activity) as View
            row.tag = TAG_ROW

            // 复制布局参数（严格匹配目标 parent 的 LayoutParams 子类）与宿主背景状态
            anchor.layoutParams?.let { lp ->
                row.layoutParams = cloneLayoutParams(lp, parent)
            }
            anchor.background?.constantState?.let { cs ->
                runCatching { row.background = cs.newDrawable(activity.resources).mutate() }
            }

            DouyinStyleSampler.invokeMethod(row, "setRightUIMode", arrayOf(Int::class.javaPrimitiveType!!), 0)
            DouyinStyleSampler.invokeMethod(row, "setHideRightIcon", arrayOf(Boolean::class.javaPrimitiveType!!), false)
            DouyinStyleSampler.invokeMethod(row, "setLeftText", arrayOf(CharSequence::class.java), "DySearchClean")
            refreshRowStatus(row)

            syncLeftIcon(activity, anchor, row)

            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener {
                runCatching {
                    HostRuntime.syncConfigFromProvider(force = true)
                    DouyinSettingsPage.show(activity) {
                        refreshRowStatus(row)
                    }
                }.onFailure {
                    HostRuntime.recordError(TAG, "点击设置页入口打开寄生设置页失败", it)
                }
            }
            row
        }.onFailure {
            HostRuntime.recordError(TAG, "构建设置页入口 CommonItemView 失败", it)
        }.getOrNull()
    }

    private fun syncLeftIcon(activity: Activity, anchor: View, row: View) {
        runCatching {
            val anchorIconView = DouyinStyleSampler.invokeMethod(anchor, "getIvwLeft", null) as? ImageView
            val rowIconView = DouyinStyleSampler.invokeMethod(row, "getIvwLeft", null) as? ImageView
                ?: return@runCatching

            // 严禁替换已挂载在 CommonItemView 内部的 rowIconView.layoutParams 实例类型（否则 LinearLayout 测量必触发 ClassCastException）
            val anchorLp = anchorIconView?.layoutParams
            val rowLp = rowIconView.layoutParams
            if (anchorLp != null && rowLp != null) {
                if (anchorLp.width != 0) rowLp.width = anchorLp.width
                if (anchorLp.height != 0) rowLp.height = anchorLp.height
                copyMargins(anchorLp, rowLp)
                if (anchorLp is LinearLayout.LayoutParams && rowLp is LinearLayout.LayoutParams) {
                    rowLp.weight = anchorLp.weight
                    rowLp.gravity = anchorLp.gravity
                }
                rowIconView.requestLayout()
            }
            rowIconView.visibility = anchorIconView?.visibility ?: View.VISIBLE

            val anchorDrawable: Drawable? = anchorIconView?.drawable
            val cloned = anchorDrawable?.constantState?.newDrawable(activity.resources)?.mutate()
            if (cloned != null) {
                rowIconView.setImageDrawable(cloned)
                anchorIconView.imageTintList?.let { rowIconView.imageTintList = it }
                anchorIconView.colorFilter?.let { rowIconView.colorFilter = it }
                if (rowIconView.visibility != View.VISIBLE) {
                    rowIconView.visibility = View.VISIBLE
                }
                return@runCatching
            }

            // 若宿主图标由 Fresco 控制器动态加载导致 getDrawable 为空，使用自绘矢量图标兜底
            val leftTv = DouyinStyleSampler.invokeMethod(anchor, "getTvwLeft", null) as? TextView
            val iconColor = leftTv?.currentTextColor ?: 0xFF161823.toInt()
            val fallbackSize = DouyinStyleSampler.dp(activity, 22f)
            rowIconView.visibility = View.VISIBLE
            rowIconView.setImageDrawable(DouyinStyleSampler.createModuleIconDrawable(iconColor, fallbackSize))
        }
    }

    private fun refreshRowStatus(row: View) {
        runCatching {
            val text = buildOverviewText(HostRuntime.config)
            DouyinStyleSampler.invokeMethod(row, "setRightText", arrayOf(CharSequence::class.java), text)
        }
    }

    private fun buildOverviewText(cfg: ModuleConfig): String {
        val searchOn = cfg.masterEnabled
        val commentOn = cfg.commentSaveEnabled
        val leakOn = cfg.leakGuardEnabled
        val enabledCount = (if (searchOn) 1 else 0) + (if (commentOn) 1 else 0) + (if (leakOn) 1 else 0)
        return when (enabledCount) {
            3 -> "已开启 · 3/3"
            0 -> "已关闭"
            else -> {
                val parts = ArrayList<String>(3)
                if (searchOn) parts.add("净化")
                if (commentOn) parts.add("实况")
                if (leakOn) parts.add("护卫")
                if (parts.size == 1) "仅${parts[0]}开启" else parts.joinToString("·") + "开"
            }
        }
    }

    private fun readLeftText(itemView: View): String? {
        return runCatching {
            DouyinStyleSampler.invokeMethod(itemView, "getTextLeft", null)?.toString()
        }.getOrNull()
    }

    private fun findSiblingDivider(parent: ViewGroup, itemClass: Class<*>): View? {
        val maxPx = (parent.resources.displayMetrics.density * 2.5f).toInt().coerceAtLeast(3)
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (!itemClass.isInstance(child) && child !is ViewGroup && child !is TextView) {
                val h = child.layoutParams?.height ?: 0
                val actualH = if (h > 0) h else child.height
                if (actualH in 1..maxPx && child.background != null) {
                    return child
                }
            }
        }
        return null
    }

    private fun cloneDividerView(activity: Activity, sample: View, parent: ViewGroup): View? {
        return runCatching {
            val div = View(activity)
            div.tag = TAG_DIVIDER
            sample.layoutParams?.let { lp ->
                div.layoutParams = cloneLayoutParams(lp, parent)
            }
            sample.background?.constantState?.let { cs ->
                div.background = cs.newDrawable(activity.resources).mutate()
            }
            div
        }.getOrNull()
    }

    private fun cloneLayoutParams(src: ViewGroup.LayoutParams, parent: ViewGroup): ViewGroup.LayoutParams {
        return when (parent) {
            is LinearLayout -> LinearLayout.LayoutParams(src.width, src.height).apply {
                copyMargins(src, this)
                if (src is LinearLayout.LayoutParams) {
                    weight = src.weight
                    gravity = src.gravity
                }
            }
            is RelativeLayout -> {
                val rlp = if (src is RelativeLayout.LayoutParams) {
                    RelativeLayout.LayoutParams(src)
                } else {
                    RelativeLayout.LayoutParams(src.width, src.height)
                }
                copyMargins(src, rlp)
                rlp
            }
            is FrameLayout -> FrameLayout.LayoutParams(src.width, src.height).apply {
                copyMargins(src, this)
                if (src is FrameLayout.LayoutParams) {
                    gravity = src.gravity
                }
            }
            else -> {
                val generated = runCatching {
                    val m = ViewGroup::class.java.getDeclaredMethod(
                        "generateLayoutParams",
                        ViewGroup.LayoutParams::class.java
                    )
                    m.isAccessible = true
                    m.invoke(parent, src) as? ViewGroup.LayoutParams
                }.getOrNull()
                if (generated != null) {
                    generated
                } else {
                    cloneFallbackBySrcType(src)
                }
            }
        }
    }

    private fun cloneFallbackBySrcType(src: ViewGroup.LayoutParams): ViewGroup.LayoutParams {
        return when (src) {
            is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(src.width, src.height).apply {
                copyMargins(src, this)
                weight = src.weight
                gravity = src.gravity
            }
            is RelativeLayout.LayoutParams -> RelativeLayout.LayoutParams(src).apply {
                copyMargins(src, this)
            }
            is FrameLayout.LayoutParams -> FrameLayout.LayoutParams(src.width, src.height).apply {
                copyMargins(src, this)
                gravity = src.gravity
            }
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(src.width, src.height).apply {
                copyMargins(src, this)
            }
            else -> ViewGroup.LayoutParams(src.width, src.height)
        }
    }

    private fun copyMargins(src: ViewGroup.LayoutParams, dst: ViewGroup.LayoutParams) {
        if (src is ViewGroup.MarginLayoutParams && dst is ViewGroup.MarginLayoutParams) {
            dst.leftMargin = src.leftMargin
            dst.topMargin = src.topMargin
            dst.rightMargin = src.rightMargin
            dst.bottomMargin = src.bottomMargin
            if (src.isMarginRelative) {
                dst.marginStart = src.marginStart
                dst.marginEnd = src.marginEnd
            }
        }
    }
}
