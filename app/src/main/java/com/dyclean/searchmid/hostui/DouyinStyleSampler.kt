package com.dyclean.searchmid.hostui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.dyclean.searchmid.hook.HostRuntime
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.ArrayDeque

/**
 * 抖音宿主原生控件反射工厂与样式实时采样器。
 *
 * 所有反射与宿主视图采样均使用 runCatching 完整兜底，绝不因版本差异引发宿主崩溃。
 */
internal object DouyinStyleSampler {

    const val ITEM_VIEW_CLASS = "com.bytedance.ies.dmt.ui.common.views.CommonItemView"
    private const val DUX_TITLE_BAR_CLASS = "com.bytedance.dux.titlebar.DuxTextTitleBar"
    private const val DUX_TITLE_LISTENER_CLASS = "com.bytedance.dux.titlebar.listener.OnTitleBarClickListener"
    private const val DMT_TITLE_BAR_CLASS = "com.bytedance.ies.dmt.ui.titlebar.TextTitleBar"
    private const val DMT_TITLE_LISTENER_CLASS = "com.bytedance.ies.dmt.ui.titlebar.listener.OnTitleBarClickListener"

    private const val TAG = "HOSTUI_STYLE"

    data class SampledStyle(
        val isDark: Boolean,
        val pageBgColor: Int,
        val titleBarBgColor: Int,
        val cardBgColor: Int,
        val cardBgState: Drawable.ConstantState?,
        val cardCornerRadiusPx: Float,
        val cardMarginH: Int,
        val cardMarginTop: Int,
        val cardPaddingV: Int,
        val dividerColor: Int,
        val dividerHeightPx: Int,
        val dividerMarginH: Int,
        val sectionTextSizeSp: Float,
        val sectionTextColor: Int,
        val sectionPaddingStart: Int,
        val primaryTextColor: Int,
        val secondaryTextColor: Int,
        val sheetBgColor: Int,
        val accentColor: Int,
        val statusBarColor: Int,
        val navigationBarColor: Int,
        val isLightStatusBar: Boolean,
        val isLightNavBar: Boolean
    )

    interface SwitchRowHandle {
        val view: View
        fun isChecked(): Boolean
        fun setChecked(checked: Boolean, animate: Boolean = true)
        fun setEnabledVisual(enabled: Boolean)
    }

    interface NavRowHandle {
        val view: View
        fun setRightText(text: CharSequence)
        fun setDescText(text: CharSequence?)
        fun setEnabledVisual(enabled: Boolean)
    }

    fun dp(ctx: Context, value: Float): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            ctx.resources.displayMetrics
        ).toInt().coerceAtLeast(if (value > 0f) 1 else 0)

    fun dpF(ctx: Context, value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            ctx.resources.displayMetrics
        )

    /**
     * 从当前宿主 SettingNewVersionActivity 视图树与 Window 实时采样皮肤样式，
     * 对无法直接读取的属性使用已从抖音 40.3.0 DEX/ARSC 核实过的浅色/暗黑精确值兜底。
     */
    fun sample(activity: Activity): SampledStyle {
        val density = activity.resources.displayMetrics.density
        val contentRoot = runCatching { activity.findViewById<ViewGroup>(android.R.id.content) }.getOrNull()

        var sampledPageBg: Int? = null
        var sampledTitleBarBg: Int? = null
        var sampledCardColor: Int? = null
        var sampledCardState: Drawable.ConstantState? = null
        var sampledCardRadius: Float? = null
        var sampledCardMarginH: Int? = null
        var sampledCardPaddingV: Int? = null
        var sampledDividerColor: Int? = null
        var sampledDividerHeight: Int? = null
        var sampledDividerMarginH: Int? = null
        var sampledSectionSizeSp: Float? = null
        var sampledSectionColor: Int? = null
        var sampledSectionPaddingStart: Int? = null
        var sampledPrimaryText: Int? = null
        var sampledSecondaryText: Int? = null
        var sampledAccent: Int? = null

        runCatching {
            val itemClass = activity.classLoader.loadClass(ITEM_VIEW_CLASS)
            val commonItems = ArrayList<View>(32)
            val allViews = ArrayList<View>(160)
            if (contentRoot != null) {
                val queue = ArrayDeque<View>()
                queue.add(contentRoot)
                var guard = 0
                while (!queue.isEmpty() && guard++ < 1500) {
                    val v = queue.poll() ?: continue
                    allViews.add(v)
                    if (itemClass.isInstance(v)) {
                        commonItems.add(v)
                    }
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) {
                            queue.add(v.getChildAt(i))
                        }
                    }
                }
            }

            // 1. 采样标题栏背景与页面根底色
            for (v in allViews) {
                val cname = v.javaClass.name
                if (sampledTitleBarBg == null &&
                    (cname.contains("TitleBar") || cname.contains("titlebar"))
                ) {
                    sampledTitleBarBg = extractSolidColor(v.background)
                }
                if (sampledPageBg == null && v.id != android.R.id.content &&
                    (v.javaClass.simpleName.contains("ScrollView") ||
                        cname.contains("SettingNestedScrollView") ||
                        (v is ViewGroup && v.parent?.let { it is View && it.id == android.R.id.content } == true))
                ) {
                    sampledPageBg = extractSolidColor(v.background)
                }
            }
            if (sampledPageBg == null && contentRoot != null) {
                sampledPageBg = extractSolidColor(contentRoot.background)
            }

            // 2. 采样分组卡片容器、分割线、分组标题与 CommonItemView 文本色
            val seenParents = HashSet<ViewGroup>()
            for (item in commonItems) {
                if (sampledPrimaryText == null) {
                    val leftTv = invokeMethod(item, "getTvwLeft", null) as? TextView
                    if (leftTv != null) {
                        sampledPrimaryText = leftTv.currentTextColor
                    }
                }
                if (sampledSecondaryText == null) {
                    val rightTv = invokeMethod(item, "getTvwRight", null) as? TextView
                    if (rightTv != null && rightTv.visibility == View.VISIBLE) {
                        sampledSecondaryText = rightTv.currentTextColor
                    }
                }
                if (sampledAccent == null) {
                    val sw = invokeMethod(item, "getSwitchRight", null)
                    if (sw != null) {
                        sampledAccent = extractCheckedTrackColor(sw)
                    }
                }

                val parent = item.parent as? ViewGroup ?: continue
                if (seenParents.add(parent)) {
                    // 检查是否为分组卡片（含多个 CommonItemView 或圆角背景且带水平 margin）
                    val lp = parent.layoutParams as? ViewGroup.MarginLayoutParams
                    val bg = parent.background
                    if (bg != null && sampledCardState == null) {
                        val bgColor = extractSolidColor(bg)
                        val radius = extractCornerRadius(bg)
                        if (radius > 0f || (lp != null && lp.leftMargin > 0)) {
                            sampledCardState = bg.constantState
                            sampledCardColor = bgColor
                            if (radius > 0f) sampledCardRadius = radius
                            if (lp != null && lp.leftMargin > 0) sampledCardMarginH = lp.leftMargin
                            if (parent.paddingTop > 0) sampledCardPaddingV = parent.paddingTop
                        }
                    }

                    // 查找紧邻的分组分割线
                    if (sampledDividerColor == null) {
                        for (i in 0 until parent.childCount) {
                            val child = parent.getChildAt(i)
                            if (!itemClass.isInstance(child) && child !is ViewGroup && child !is TextView) {
                                val h = child.layoutParams?.height ?: 0
                                val actualH = if (h > 0) h else child.height
                                if (actualH in 1..(3 * density).toInt().coerceAtLeast(3)) {
                                    val c = extractSolidColor(child.background)
                                    if (c != null) {
                                        sampledDividerColor = c
                                        sampledDividerHeight = actualH
                                        val mlp = child.layoutParams as? ViewGroup.MarginLayoutParams
                                        if (mlp != null && mlp.leftMargin > 0) {
                                            sampledDividerMarginH = mlp.leftMargin
                                        }
                                        break
                                    }
                                }
                            }
                        }
                    }

                    // 查找分组卡片前方的分组头 TextView
                    if (sampledSectionColor == null) {
                        val grandParent = parent.parent as? ViewGroup
                        if (grandParent != null) {
                            val idx = grandParent.indexOfChild(parent)
                            if (idx > 0) {
                                val prev = grandParent.getChildAt(idx - 1)
                                if (prev is TextView && !prev.text.isNullOrBlank()) {
                                    sampledSectionColor = prev.currentTextColor
                                    sampledSectionSizeSp = prev.textSize / activity.resources.displayMetrics.scaledDensity
                                    if (prev.paddingStart > 0) {
                                        sampledSectionPaddingStart = prev.paddingStart
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }.onFailure {
            HostRuntime.recordError(TAG, "实时采样宿主样式时发生异常，已自动回退精准默认配色", it)
        }

        val uiNight = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = sampledPageBg?.let { isColorDark(it) }
            ?: sampledPrimaryText?.let { !isColorDark(it) }
            ?: sampledCardColor?.let { isColorDark(it) }
            ?: uiNight

        // 40.3.0 ARSC 核实值：日间底色 #FFF3F3F4、文字 #FF161823/#99161823；夜间底色 #FF161616、卡底 #FF242632、文字 #E6FFFFFF/#80FFFFFF
        val pageBg = sampledPageBg ?: if (isDark) 0xFF161616.toInt() else 0xFFF3F3F4.toInt()
        val cardBg = sampledCardColor ?: if (isDark) 0xFF242632.toInt() else 0xFFFFFFFF.toInt()
        val titleBg = sampledTitleBarBg ?: pageBg
        val primaryText = sampledPrimaryText ?: if (isDark) 0xE6FFFFFF.toInt() else 0xFF161823.toInt()
        val secondaryText = sampledSecondaryText ?: if (isDark) 0x80FFFFFF.toInt() else 0x99161823.toInt()
        val sectionColor = sampledSectionColor ?: secondaryText
        val dividerColor = sampledDividerColor ?: if (isDark) 0x14FFFFFF else 0x14161823
        val sheetBg = if (isDark) 0xFF242632.toInt() else 0xFFFFFFFF.toInt()
        val accent = sampledAccent ?: 0xFFFE2C55.toInt()

        val cardMarginH = sampledCardMarginH ?: dp(activity, 12f)
        val sectionPaddingStart = sampledSectionPaddingStart ?: (cardMarginH + dp(activity, 12f))

        // 采样宿主 Window 系统栏外观
        val window = activity.window
        val winStatusColor = runCatching {
            val c = window.statusBarColor
            if (c == Color.TRANSPARENT) titleBg else c
        }.getOrDefault(titleBg)
        val winNavColor = runCatching {
            val c = window.navigationBarColor
            if (c == Color.TRANSPARENT) pageBg else c
        }.getOrDefault(pageBg)

        val (lightStatus, lightNav) = sampleSystemBarLuminance(activity, isDark, winStatusColor, winNavColor)

        return SampledStyle(
            isDark = isDark,
            pageBgColor = pageBg,
            titleBarBgColor = titleBg,
            cardBgColor = cardBg,
            cardBgState = sampledCardState,
            cardCornerRadiusPx = sampledCardRadius ?: dpF(activity, 12f),
            cardMarginH = cardMarginH,
            cardMarginTop = dp(activity, 4f),
            cardPaddingV = sampledCardPaddingV ?: 0,
            dividerColor = dividerColor,
            dividerHeightPx = sampledDividerHeight ?: 1,
            dividerMarginH = sampledDividerMarginH ?: dp(activity, 16f),
            sectionTextSizeSp = (sampledSectionSizeSp ?: 13f).coerceIn(11f, 16f),
            sectionTextColor = sectionColor,
            sectionPaddingStart = sectionPaddingStart,
            primaryTextColor = primaryText,
            secondaryTextColor = secondaryText,
            sheetBgColor = sheetBg,
            accentColor = accent,
            statusBarColor = winStatusColor,
            navigationBarColor = winNavColor,
            isLightStatusBar = lightStatus,
            isLightNavBar = lightNav
        )
    }

    @Suppress("DEPRECATION")
    private fun sampleSystemBarLuminance(
        activity: Activity,
        isDark: Boolean,
        statusColor: Int,
        navColor: Int
    ): Pair<Boolean, Boolean> {
        return runCatching {
            val window = activity.window
            val fallbackStatus = !isDark && !isColorDark(statusColor)
            val fallbackNav = !isDark && !isColorDark(navColor)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val controller = window.insetsController
                if (controller != null) {
                    val appearance = controller.systemBarsAppearance
                    val hasStatus = (appearance and WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS) != 0
                    val hasNav = (appearance and WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS) != 0
                    return@runCatching if (isDark) {
                        false to false
                    } else {
                        (hasStatus || fallbackStatus) to (hasNav || fallbackNav)
                    }
                }
            }
            val flags = window.decorView.systemUiVisibility
            val lightStatus = !isDark && ((flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR) != 0 || fallbackStatus)
            val lightNav = if (isDark) false else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    (flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) != 0 || fallbackNav
                } else {
                    false
                }
            }
            lightStatus to lightNav
        }.getOrDefault(!isDark to !isDark)
    }

    /**
     * 创建顶部原生标题栏：优先使用 DuxTextTitleBar，其次 TextTitleBar，最后高保真自绘兜底。
     */
    fun createTitleBar(
        activity: Activity,
        style: SampledStyle,
        title: String,
        onBackClick: () -> Unit
    ): View {
        val duxBar = tryBuildNativeTitleBar(
            activity = activity,
            style = style,
            barClassName = DUX_TITLE_BAR_CLASS,
            listenerClassName = DUX_TITLE_LISTENER_CLASS,
            title = title,
            onBackClick = onBackClick
        )
        if (duxBar != null) return duxBar

        val dmtBar = tryBuildNativeTitleBar(
            activity = activity,
            style = style,
            barClassName = DMT_TITLE_BAR_CLASS,
            listenerClassName = DMT_TITLE_LISTENER_CLASS,
            title = title,
            onBackClick = onBackClick
        )
        if (dmtBar != null) return dmtBar

        return buildFallbackTitleBar(activity, style, title, onBackClick)
    }

    private fun tryBuildNativeTitleBar(
        activity: Activity,
        style: SampledStyle,
        barClassName: String,
        listenerClassName: String,
        title: String,
        onBackClick: () -> Unit
    ): View? {
        return runCatching {
            val cl = activity.classLoader
            val barClass = cl.loadClass(barClassName)
            val ctor = barClass.getConstructor(Context::class.java, AttributeSet::class.java)
            val bar = ctor.newInstance(activity, null) as View

            // 设置居中标题（setTitle 在 AbstractTitleBar / DuxTitleBar 基类中）
            invokeMethod(bar, "setTitle", arrayOf(CharSequence::class.java), title)
            invokeMethod(bar, "setTitleColor", arrayOf(Int::class.javaPrimitiveType!!), style.primaryTextColor)
            invokeMethod(bar, "setUseBackIcon", arrayOf(Boolean::class.javaPrimitiveType!!), true)
            invokeMethod(bar, "showDividerLine", arrayOf(Boolean::class.javaPrimitiveType!!), true)
            invokeMethod(bar, "setDividerLineBackground", arrayOf(Int::class.javaPrimitiveType!!), style.dividerColor)
            invokeMethod(bar, "setLineBackground", arrayOf(Int::class.javaPrimitiveType!!), style.dividerColor)

            // 保证返回图标可见且着宿主前景色，同时尽量复用动态代理监听
            val backBtn = invokeMethod(bar, "getBackBtn", null) as? ImageView
            if (backBtn != null) {
                backBtn.visibility = View.VISIBLE
                backBtn.setColorFilter(style.primaryTextColor)
            }

            val listenerIntf = runCatching { cl.loadClass(listenerClassName) }.getOrNull()
            if (listenerIntf != null) {
                val proxy = Proxy.newProxyInstance(
                    cl,
                    arrayOf(listenerIntf)
                ) { _, method, _ ->
                    if (method.name == "onBackClick") {
                        runCatching { onBackClick() }
                    }
                    null
                }
                val bound = invokeMethod(bar, "setOnTitleBarClickListener", arrayOf(listenerIntf), proxy) != null ||
                    findAndInvokeMethod(bar, "setOnTitleBarClickListener", proxy)
                if (!bound && backBtn != null) {
                    backBtn.setOnClickListener { runCatching { onBackClick() } }
                }
            } else {
                backBtn?.setOnClickListener { runCatching { onBackClick() } }
            }

            bar.setBackgroundColor(style.titleBarBgColor)
            bar.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 44f)
            )
            bar
        }.onFailure {
            HostRuntime.recordError(TAG, "反射构造宿主标题栏失败: $barClassName", it)
        }.getOrNull()
    }

    private fun buildFallbackTitleBar(
        activity: Activity,
        style: SampledStyle,
        title: String,
        onBackClick: () -> Unit
    ): View {
        val bar = FrameLayout(activity).apply {
            setBackgroundColor(style.titleBarBgColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(activity, 44f)
            )
        }

        val backBtn = ImageView(activity).apply {
            val size = dp(activity, 44f)
            val padH = dp(activity, 10f)
            val padV = dp(activity, 10f)
            setPadding(padH, padV, padH, padV)
            setImageDrawable(BackArrowDrawable(style.primaryTextColor))
            background = createRipple(style.isDark, 0f)
            contentDescription = "返回"
            setOnClickListener { runCatching { onBackClick() } }
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.START or Gravity.CENTER_VERTICAL)
        }

        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(style.primaryTextColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            val hMargin = dp(activity, 56f)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                leftMargin = hMargin
                rightMargin = hMargin
            }
        }

        val divider = View(activity).apply {
            setBackgroundColor(style.dividerColor)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                style.dividerHeightPx,
                Gravity.BOTTOM
            )
        }

        bar.addView(backBtn)
        bar.addView(titleTv)
        bar.addView(divider)
        return bar
    }

    /**
     * 创建抖音原生分组头 TextView。
     */
    fun createSectionHeader(activity: Activity, style: SampledStyle, text: String): TextView {
        return TextView(activity).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, style.sectionTextSizeSp)
            setTextColor(style.sectionTextColor)
            setPadding(
                style.sectionPaddingStart,
                dp(activity, 14f),
                style.sectionPaddingStart,
                dp(activity, 6f)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    /**
     * 创建抖音原生分组圆角卡片容器（带圆角 Outline 裁剪，确保内部 CommonItemView 水波纹不破坏卡片圆角）。
     */
    fun createCardContainer(activity: Activity, style: SampledStyle): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = style.cardMarginH
                rightMargin = style.cardMarginH
                topMargin = style.cardMarginTop
                bottomMargin = dp(activity, 2f)
            }
            if (style.cardPaddingV > 0) {
                setPadding(0, style.cardPaddingV, 0, style.cardPaddingV)
            }
        }

        val cloned = runCatching {
            style.cardBgState?.newDrawable(activity.resources)?.mutate()
        }.getOrNull()
        card.background = cloned ?: GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = style.cardCornerRadiusPx
            setColor(style.cardBgColor)
        }

        val radius = style.cardCornerRadiusPx
        card.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        card.clipToOutline = true
        return card
    }

    /**
     * 创建分组卡片内部的微细分割线。
     */
    fun createCardDivider(activity: Activity, style: SampledStyle): View {
        return View(activity).apply {
            setBackgroundColor(style.dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                style.dividerHeightPx.coerceAtLeast(1)
            ).apply {
                leftMargin = style.dividerMarginH
                rightMargin = style.dividerMarginH
            }
        }
    }

    /**
     * 构建开关行：直接实例化宿主原生 CommonItemView，调用 setRightUIMode(1) 自动装配 DmtSettingSwitch，
     * 遵循宿主 setEnableTouch(false) 行为，整行点击切换状态并播放原生平滑动画。
     */
    fun createSwitchRow(
        activity: Activity,
        style: SampledStyle,
        title: String,
        desc: String? = null,
        initialChecked: Boolean,
        onToggle: (Boolean) -> Unit
    ): SwitchRowHandle {
        val nativeRow = runCatching {
            val itemClass = activity.classLoader.loadClass(ITEM_VIEW_CLASS)
            val ctor = itemClass.getConstructor(Context::class.java)
            val row = ctor.newInstance(activity) as View

            invokeMethod(row, "setColorLeft", arrayOf(Int::class.javaPrimitiveType!!), style.primaryTextColor)
            invokeMethod(row, "setColorDesc", arrayOf(Int::class.javaPrimitiveType!!), style.secondaryTextColor)
            invokeMethod(row, "setRightUIMode", arrayOf(Int::class.javaPrimitiveType!!), 1)
            invokeMethod(row, "setLeftText", arrayOf(CharSequence::class.java), title)
            if (!desc.isNullOrBlank()) {
                invokeMethod(row, "setDesc", arrayOf(CharSequence::class.java), desc)
            }
            applyCardItemVisualTweaks(row, style)

            invokeMethod(row, "setCheckedWithoutAnimator", arrayOf(Boolean::class.javaPrimitiveType!!), initialChecked)

            // 确保内部 DmtSettingSwitch 不拦截触摸，完全由整行点击驱动切换
            val sw = invokeMethod(row, "getSwitchRight", null)
            if (sw != null) {
                invokeMethod(sw, "setEnableTouch", arrayOf(Boolean::class.javaPrimitiveType!!), false)
            }

            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener {
                runCatching {
                    val current = (invokeMethod(row, "isChecked", null) as? Boolean) ?: false
                    val next = !current
                    invokeMethod(row, "setChecked", arrayOf(Boolean::class.javaPrimitiveType!!), next)
                    onToggle(next)
                }.onFailure {
                    HostRuntime.recordError(TAG, "切换原生开关行失败: $title", it)
                }
            }

            object : SwitchRowHandle {
                override val view: View = row
                override fun isChecked(): Boolean =
                    runCatching { (invokeMethod(row, "isChecked", null) as? Boolean) ?: false }.getOrDefault(false)

                override fun setChecked(checked: Boolean, animate: Boolean) {
                    runCatching {
                        val current = isChecked()
                        if (current != checked) {
                            val method = if (animate) "setChecked" else "setCheckedWithoutAnimator"
                            invokeMethod(row, method, arrayOf(Boolean::class.javaPrimitiveType!!), checked)
                        }
                    }
                }

                override fun setEnabledVisual(enabled: Boolean) {
                    row.alpha = if (enabled) 1.0f else 0.48f
                }
            }
        }.onFailure {
            HostRuntime.recordError(TAG, "创建原生 CommonItemView 开关行失败，使用兜底行: $title", it)
        }.getOrNull()

        if (nativeRow != null) return nativeRow

        return buildFallbackSwitchRow(activity, style, title, desc, initialChecked, onToggle)
    }

    /**
     * 构建导航/数值选择行：直接实例化宿主原生 CommonItemView，调用 setRightUIMode(0) 显示原生右文字与右箭头。
     */
    fun createNavRow(
        activity: Activity,
        style: SampledStyle,
        title: String,
        desc: String? = null,
        rightText: String = "",
        hideArrow: Boolean = false,
        onClick: () -> Unit
    ): NavRowHandle {
        val nativeRow = runCatching {
            val itemClass = activity.classLoader.loadClass(ITEM_VIEW_CLASS)
            val ctor = itemClass.getConstructor(Context::class.java)
            val row = ctor.newInstance(activity) as View

            invokeMethod(row, "setColorLeft", arrayOf(Int::class.javaPrimitiveType!!), style.primaryTextColor)
            invokeMethod(row, "setColorDesc", arrayOf(Int::class.javaPrimitiveType!!), style.secondaryTextColor)
            invokeMethod(row, "setColorRight", arrayOf(Int::class.javaPrimitiveType!!), style.secondaryTextColor)
            invokeMethod(row, "setRightUIMode", arrayOf(Int::class.javaPrimitiveType!!), 0)
            invokeMethod(row, "setHideRightIcon", arrayOf(Boolean::class.javaPrimitiveType!!), hideArrow)
            invokeMethod(row, "setLeftText", arrayOf(CharSequence::class.java), title)
            if (!desc.isNullOrBlank()) {
                invokeMethod(row, "setDesc", arrayOf(CharSequence::class.java), desc)
            }
            if (rightText.isNotEmpty()) {
                invokeMethod(row, "setRightText", arrayOf(CharSequence::class.java), rightText)
            }
            applyCardItemVisualTweaks(row, style)

            row.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener {
                runCatching { onClick() }.onFailure {
                    HostRuntime.recordError(TAG, "点击原生跳转行失败: $title", it)
                }
            }

            object : NavRowHandle {
                override val view: View = row
                override fun setRightText(text: CharSequence) {
                    runCatching {
                        invokeMethod(row, "setRightText", arrayOf(CharSequence::class.java), text)
                        (invokeMethod(row, "getTvwRight", null) as? TextView)?.setTextColor(style.secondaryTextColor)
                    }
                }

                override fun setDescText(text: CharSequence?) {
                    runCatching {
                        if (!text.isNullOrBlank()) {
                            invokeMethod(row, "setDesc", arrayOf(CharSequence::class.java), text)
                            (invokeMethod(row, "getTvwDesc", null) as? TextView)?.setTextColor(style.secondaryTextColor)
                        }
                    }
                }

                override fun setEnabledVisual(enabled: Boolean) {
                    row.alpha = if (enabled) 1.0f else 0.48f
                }
            }
        }.onFailure {
            HostRuntime.recordError(TAG, "创建原生 CommonItemView 跳转行失败，使用兜底行: $title", it)
        }.getOrNull()

        if (nativeRow != null) return nativeRow

        return buildFallbackNavRow(activity, style, title, desc, rightText, hideArrow, onClick)
    }

    /**
     * 让宿主 CommonItemView 与圆角卡片容器完美融合（卡片底色透明化 + 保留原生水波纹 + 字体颜色同步）。
     */
    private fun applyCardItemVisualTweaks(row: View, style: SampledStyle) {
        runCatching {
            row.background = createRipple(style.isDark, 0f)
            (invokeMethod(row, "getTvwLeft", null) as? TextView)?.setTextColor(style.primaryTextColor)
            (invokeMethod(row, "getTvwDesc", null) as? TextView)?.setTextColor(style.secondaryTextColor)
            (invokeMethod(row, "getTvwRight", null) as? TextView)?.setTextColor(style.secondaryTextColor)
            (invokeMethod(row, "getIvwRight", null) as? ImageView)?.setColorFilter(style.secondaryTextColor)
        }
    }

    private fun buildFallbackSwitchRow(
        activity: Activity,
        style: SampledStyle,
        title: String,
        desc: String?,
        initialChecked: Boolean,
        onToggle: (Boolean) -> Unit
    ): SwitchRowHandle {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(activity, 52f)
            setPadding(dp(activity, 16f), dp(activity, 14f), dp(activity, 16f), dp(activity, 14f))
            background = createRipple(style.isDark, 0f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(activity, 12f)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(style.primaryTextColor)
        }
        textCol.addView(titleTv)
        if (!desc.isNullOrBlank()) {
            val descTv = TextView(activity).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(style.secondaryTextColor)
                setPadding(0, dp(activity, 3f), 0, 0)
            }
            textCol.addView(descTv)
        }

        val sw = Switch(activity).apply {
            isChecked = initialChecked
            isClickable = false
            isFocusable = false
        }

        row.addView(textCol)
        row.addView(sw)
        row.setOnClickListener {
            val next = !sw.isChecked
            sw.isChecked = next
            runCatching { onToggle(next) }
        }

        return object : SwitchRowHandle {
            override val view: View = row
            override fun isChecked(): Boolean = sw.isChecked
            override fun setChecked(checked: Boolean, animate: Boolean) {
                sw.isChecked = checked
            }

            override fun setEnabledVisual(enabled: Boolean) {
                row.alpha = if (enabled) 1.0f else 0.48f
            }
        }
    }

    private fun buildFallbackNavRow(
        activity: Activity,
        style: SampledStyle,
        title: String,
        desc: String?,
        rightText: String,
        hideArrow: Boolean,
        onClick: () -> Unit
    ): NavRowHandle {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(activity, 52f)
            setPadding(dp(activity, 16f), dp(activity, 14f), dp(activity, 16f), dp(activity, 14f))
            background = createRipple(style.isDark, 0f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(activity, 10f)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(style.primaryTextColor)
        }
        textCol.addView(titleTv)

        var descTv: TextView? = null
        if (!desc.isNullOrBlank()) {
            descTv = TextView(activity).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(style.secondaryTextColor)
                setPadding(0, dp(activity, 3f), 0, 0)
            }
            textCol.addView(descTv)
        }

        val rightTv = TextView(activity).apply {
            text = rightText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTextColor(style.secondaryTextColor)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (rightText.isEmpty()) View.GONE else View.VISIBLE
        }

        row.addView(textCol)
        row.addView(rightTv)
        if (!hideArrow) {
            val arrow = ImageView(activity).apply {
                val sz = dp(activity, 16f)
                setImageDrawable(RightArrowDrawable(style.secondaryTextColor))
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    leftMargin = dp(activity, 4f)
                }
            }
            row.addView(arrow)
        }

        row.setOnClickListener { runCatching { onClick() } }

        return object : NavRowHandle {
            override val view: View = row
            override fun setRightText(text: CharSequence) {
                rightTv.text = text
                rightTv.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            }

            override fun setDescText(text: CharSequence?) {
                if (descTv != null && !text.isNullOrBlank()) {
                    descTv.text = text
                }
            }

            override fun setEnabledVisual(enabled: Boolean) {
                row.alpha = if (enabled) 1.0f else 0.48f
            }
        }
    }

    fun createRipple(isDark: Boolean, cornerRadiusPx: Float, solidColor: Int = Color.TRANSPARENT): Drawable {
        val rippleColor = if (isDark) 0x1AFFFFFF else 0x12000000
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.WHITE)
        }
        val content = if (solidColor == Color.TRANSPARENT) null else GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(solidColor)
        }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    /**
     * 当无法从锚点行克隆左图标时，生成与抖音原生设置行一致的简约线性矢量图标。
     */
    fun createModuleIconDrawable(color: Int, sizePx: Int): Drawable {
        return ModuleSettingIconDrawable(color, sizePx)
    }

    fun invokeMethod(target: Any, name: String, paramTypes: Array<Class<*>>?, vararg args: Any?): Any? {
        return runCatching {
            val m: Method = if (paramTypes == null) {
                target.javaClass.getMethod(name)
            } else {
                target.javaClass.getMethod(name, *paramTypes)
            }
            m.invoke(target, *args)
        }.getOrNull()
    }

    private fun findAndInvokeMethod(target: Any, name: String, arg: Any?): Boolean {
        return runCatching {
            val method = target.javaClass.methods.firstOrNull {
                it.name == name && it.parameterTypes.size == 1 &&
                    (arg == null || it.parameterTypes[0].isInstance(arg))
            } ?: return@runCatching false
            method.invoke(target, arg)
            true
        }.getOrDefault(false)
    }

    fun isColorDark(color: Int): Boolean {
        val r = Color.red(color) / 255.0
        val g = Color.green(color) / 255.0
        val b = Color.blue(color) / 255.0
        val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
        return lum < 0.45
    }

    private fun extractSolidColor(drawable: Drawable?): Int? {
        if (drawable == null) return null
        if (drawable is ColorDrawable) {
            val c = drawable.color
            return if (Color.alpha(c) > 200) c else null
        }
        if (drawable is GradientDrawable) {
            val c = drawable.color?.defaultColor
            if (c != null && Color.alpha(c) > 200) return c
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val current = drawable.current
            if (current !== drawable) {
                return extractSolidColor(current)
            }
        }
        return null
    }

    private fun extractCornerRadius(drawable: Drawable?): Float {
        if (drawable is GradientDrawable) {
            return runCatching { drawable.cornerRadius }.getOrDefault(0f)
        }
        return 0f
    }

    private fun extractCheckedTrackColor(switchView: Any): Int? {
        return runCatching {
            val csl = invokeMethod(switchView, "getTrackTintList", null) as? ColorStateList
                ?: return@runCatching null
            val checkedColor = csl.getColorForState(intArrayOf(android.R.attr.state_checked), Color.TRANSPARENT)
            if (Color.alpha(checkedColor) > 128 && checkedColor != Color.WHITE && checkedColor != Color.BLACK) {
                checkedColor
            } else {
                null
            }
        }.getOrNull()
    }

    /** 自绘兜底设置项矢量图标（双滑块调节符号，粗细和视觉重量对齐抖音原生 20-24dp 线框图标） */
    private class ModuleSettingIconDrawable(
        private val color: Int,
        private val sizePx: Int
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = this@ModuleSettingIconDrawable.color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val rect = RectF()

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return

            val stroke = (w * 0.085f).coerceAtLeast(2f)
            paint.strokeWidth = stroke
            paint.style = Paint.Style.STROKE

            val inset = w * 0.16f
            rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
            val corner = w * 0.2f
            canvas.drawRoundRect(rect, corner, corner, paint)

            val y1 = b.top + h * 0.39f
            val y2 = b.top + h * 0.61f
            val xL = b.left + w * 0.32f
            val xR = b.left + w * 0.68f
            canvas.drawLine(xL, y1, xR, y1, paint)
            canvas.drawLine(xL, y2, xR, y2, paint)

            paint.style = Paint.Style.FILL
            val r = stroke * 1.15f
            canvas.drawCircle(b.left + w * 0.57f, y1, r, paint)
            canvas.drawCircle(b.left + w * 0.43f, y2, r, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class BackArrowDrawable(private val color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = this@BackArrowDrawable.color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            paint.strokeWidth = (w * 0.085f).coerceAtLeast(2.5f)
            val cx = b.centerX().toFloat()
            val cy = b.centerY().toFloat()
            val dx = w * 0.16f
            val dy = h * 0.28f
            canvas.drawLine(cx + dx * 0.5f, cy - dy, cx - dx, cy, paint)
            canvas.drawLine(cx - dx, cy, cx + dx * 0.5f, cy + dy, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class RightArrowDrawable(private val color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = this@RightArrowDrawable.color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            paint.strokeWidth = (w * 0.11f).coerceAtLeast(2f)
            val cx = b.centerX().toFloat()
            val cy = b.centerY().toFloat()
            val dx = w * 0.18f
            val dy = h * 0.30f
            canvas.drawLine(cx - dx * 0.6f, cy - dy, cx + dx, cy, paint)
            canvas.drawLine(cx + dx, cy, cx - dx * 0.6f, cy + dy, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
