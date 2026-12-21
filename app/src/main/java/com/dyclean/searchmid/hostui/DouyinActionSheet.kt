package com.dyclean.searchmid.hostui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.dyclean.searchmid.hook.HostRuntime
import com.dyclean.searchmid.hook.SafeToast

/**
 * 抖音风格底部圆角半屏弹窗（全面替代 AlertDialog）。
 *
 * 特点：
 * - 顶部左右 16dp 圆角、居中抓取横条、半透明暗色遮罩点击关闭、平滑上下滑入/滑出动画；
 * - 完整适配全面屏底部导航栏 Insets；
 * - 支持单选列表、图标尺寸与水平偏移实时微调（附实时预览条）、调试信息查看与复制。
 */
internal object DouyinActionSheet {

    private const val TAG = "HOSTUI_SHEET"

    data class ChoiceOption<T>(
        val value: T,
        val title: String,
        val subtitle: String = ""
    )

    fun <T> showSingleChoice(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        title: String,
        subtitle: String? = null,
        options: List<ChoiceOption<T>>,
        selectedValue: T,
        onSelected: (T) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val sheet = BaseSheetDialog(activity, style)
            val dp16 = DouyinStyleSampler.dp(activity, 16f)
            val dp12 = DouyinStyleSampler.dp(activity, 12f)

            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            content.addView(buildHeader(activity, style, title, subtitle))
            content.addView(fullWidthDivider(activity, style))

            options.forEachIndexed { index, option ->
                val isSelected = option.value == selectedValue
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = DouyinStyleSampler.dp(activity, 54f)
                    setPadding(dp16, dp12, dp16, dp12)
                    background = DouyinStyleSampler.createRipple(style.isDark, 0f)
                }

                val textCol = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = dp12
                    }
                }
                val titleTv = TextView(activity).apply {
                    text = option.title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                    typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (isSelected) style.accentColor else style.primaryTextColor)
                }
                textCol.addView(titleTv)

                if (option.subtitle.isNotBlank()) {
                    val subTv = TextView(activity).apply {
                        text = option.subtitle
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(style.secondaryTextColor)
                        setPadding(0, DouyinStyleSampler.dp(activity, 3f), 0, 0)
                    }
                    textCol.addView(subTv)
                }

                row.addView(textCol)

                if (isSelected) {
                    val checkIcon = ImageView(activity).apply {
                        val sz = DouyinStyleSampler.dp(activity, 20f)
                        setImageDrawable(CheckMarkDrawable(style.accentColor))
                        layoutParams = LinearLayout.LayoutParams(sz, sz)
                    }
                    row.addView(checkIcon)
                }

                row.setOnClickListener {
                    runCatching { onSelected(option.value) }
                    sheet.dismissAnimated()
                }
                content.addView(row)

                if (index < options.lastIndex) {
                    content.addView(insetDivider(activity, style))
                }
            }

            // 抖音风格底部加粗分隔区 + 居中取消按钮
            val gapColor = if (style.isDark) 0xFF1A1C24.toInt() else 0xFFF3F3F4.toInt()
            content.addView(View(activity).apply {
                setBackgroundColor(gapColor)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    DouyinStyleSampler.dp(activity, 8f)
                )
            })

            val cancelBtn = TextView(activity).apply {
                text = "取消"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(style.primaryTextColor)
                gravity = Gravity.CENTER
                minimumHeight = DouyinStyleSampler.dp(activity, 52f)
                background = DouyinStyleSampler.createRipple(style.isDark, 0f)
                setOnClickListener { sheet.dismissAnimated() }
            }
            content.addView(cancelBtn)

            sheet.setSheetContent(content)
            sheet.show()
        }.onFailure {
            HostRuntime.recordError(TAG, "打开单选半屏弹窗失败: $title", it)
        }
    }

    /**
     * 图标尺寸与水平对齐实时微调半屏弹窗（整合实时预览条、双 SeekBar 与快捷重置按钮）。
     */
    fun showCommentIconTuner(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        onConfigChanged: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val sheet = BaseSheetDialog(activity, style)
            val dp16 = DouyinStyleSampler.dp(activity, 16f)
            val dp12 = DouyinStyleSampler.dp(activity, 12f)

            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }

            content.addView(
                buildHeader(
                    activity,
                    style,
                    "图标尺寸与水平对齐微调",
                    "拖动时实时预览相对原生槽位的位置，松手即刻保存生效"
                )
            )
            content.addView(fullWidthDivider(activity, style))

            val bodyScroll = ScrollView(activity).apply {
                isVerticalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp16, dp12, dp16, dp16)
            }
            bodyScroll.addView(
                body,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            // 实时预览条（模拟评论区长按面板的图标槽位 + 文字相对位置）
            var currentSizeDp = HostRuntime.config.commentIconSizeDp.coerceIn(0, 50)
            var currentOffsetDp = HostRuntime.config.commentIconOffsetDp.coerceIn(-30, 30)

            val previewCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp16, dp12, dp16, dp12)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = DouyinStyleSampler.dpF(activity, 12f)
                    setColor(if (style.isDark) 0xFF1A1C24.toInt() else 0xFFF5F5F7.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp16
                }
            }

            val slotWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val iconCircle = FrameLayout(activity).apply {
                val boxSize = DouyinStyleSampler.dp(activity, 56f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (style.isDark) 0xFF2B2E3B.toInt() else 0xFFFFFFFF.toInt())
                    setStroke(1, style.dividerColor)
                }
                layoutParams = LinearLayout.LayoutParams(boxSize, boxSize)
            }
            val previewIcon = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(
                    DouyinStyleSampler.createModuleIconDrawable(
                        style.primaryTextColor,
                        DouyinStyleSampler.dp(activity, 24f)
                    )
                )
            }
            iconCircle.addView(previewIcon)
            val previewLabel = TextView(activity).apply {
                text = "保存实况"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(style.secondaryTextColor)
                gravity = Gravity.CENTER
                setPadding(0, DouyinStyleSampler.dp(activity, 6f), 0, 0)
            }
            val previewSub = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(style.secondaryTextColor)
                gravity = Gravity.CENTER
                setPadding(dp16, 0, 0, 0)
            }

            fun updatePreview() {
                val visualSizeDp = if (currentSizeDp <= 0) 24 else currentSizeDp.coerceIn(12, 42)
                val px = DouyinStyleSampler.dp(activity, visualSizeDp.toFloat())
                previewIcon.layoutParams = FrameLayout.LayoutParams(px, px, Gravity.CENTER)
                previewIcon.translationX = DouyinStyleSampler.dpF(activity, currentOffsetDp.toFloat())
                val szStr = if (currentSizeDp == 0) "自动" else "${currentSizeDp}dp"
                val offStr = if (currentOffsetDp == 0) "0dp" else String.format("%+ddp", currentOffsetDp)
                previewSub.text = "当前参数：$szStr · 偏移 $offStr"
            }

            slotWrap.addView(iconCircle)
            slotWrap.addView(previewLabel)
            previewCard.addView(slotWrap)
            previewCard.addView(previewSub)
            body.addView(previewCard)
            updatePreview()

            // ---- 滑块 1：保存行图标大小（0=自动，1..50 dp） ----
            val sizeValueTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(style.accentColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val sizeSeek = createStyledSeekBar(activity, style, max = 50, progress = currentSizeDp)

            fun formatSize(v: Int) = if (v <= 0) "自动（跟随原生）" else "$v dp"
            sizeValueTv.text = formatSize(currentSizeDp)

            val sizeHeader = buildSliderHeaderRow(
                activity = activity,
                style = style,
                label = "图标大小",
                valueTv = sizeValueTv,
                resetText = "自动"
            ) {
                currentSizeDp = 0
                sizeSeek.progress = 0
                sizeValueTv.text = formatSize(0)
                updatePreview()
                HostRuntime.updateConfig { it.copy(commentIconSizeDp = 0) }
                onConfigChanged()
                safeToast(activity, "图标大小已恢复自动")
            }

            sizeSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    currentSizeDp = progress.coerceIn(0, 50)
                    sizeValueTv.text = formatSize(currentSizeDp)
                    updatePreview()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val finalVal = (bar?.progress ?: currentSizeDp).coerceIn(0, 50)
                    currentSizeDp = finalVal
                    HostRuntime.updateConfig { it.copy(commentIconSizeDp = finalVal) }
                    onConfigChanged()
                }
            })

            body.addView(sizeHeader)
            body.addView(sizeSeek, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DouyinStyleSampler.dp(activity, 6f)
                bottomMargin = dp16
            })

            // ---- 滑块 2：图标水平位置微调（0..60 映射 -30..+30 dp） ----
            val offsetValueTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(style.accentColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val offsetSeek = createStyledSeekBar(activity, style, max = 60, progress = currentOffsetDp + 30)

            fun formatOffset(v: Int) = if (v == 0) "0 dp（居中）" else String.format("%+d dp", v)
            offsetValueTv.text = formatOffset(currentOffsetDp)

            val offsetHeader = buildSliderHeaderRow(
                activity = activity,
                style = style,
                label = "水平对齐偏移",
                valueTv = offsetValueTv,
                resetText = "归零"
            ) {
                currentOffsetDp = 0
                offsetSeek.progress = 30
                offsetValueTv.text = formatOffset(0)
                updatePreview()
                HostRuntime.updateConfig { it.copy(commentIconOffsetDp = 0) }
                onConfigChanged()
                safeToast(activity, "图标水平位置已归零")
            }

            offsetSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    currentOffsetDp = (progress - 30).coerceIn(-30, 30)
                    offsetValueTv.text = formatOffset(currentOffsetDp)
                    updatePreview()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val finalVal = ((bar?.progress ?: (currentOffsetDp + 30)) - 30).coerceIn(-30, 30)
                    currentOffsetDp = finalVal
                    HostRuntime.updateConfig { it.copy(commentIconOffsetDp = finalVal) }
                    onConfigChanged()
                }
            })

            body.addView(offsetHeader)
            body.addView(offsetSeek, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DouyinStyleSampler.dp(activity, 6f)
                bottomMargin = dp16
            })

            // 完成按钮
            val doneBtn = buildPrimaryButton(activity, style, "完成") {
                sheet.dismissAnimated()
            }
            body.addView(doneBtn)

            content.addView(bodyScroll)
            sheet.setSheetContent(content)
            sheet.show()
        }.onFailure {
            HostRuntime.recordError(TAG, "打开图标微调半屏弹窗失败", it)
        }
    }

    /**
     * 套娃层数与放水阈值调校半屏弹窗（支持 2~5 层与警戒/高压双水位联动）。
     */
    fun showMemoryGuardTuner(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        onConfigChanged: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val sheet = BaseSheetDialog(activity, style)
            val dp16 = DouyinStyleSampler.dp(activity, 16f)
            val dp12 = DouyinStyleSampler.dp(activity, 12f)
            val dp8 = DouyinStyleSampler.dp(activity, 8f)

            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            content.addView(
                buildHeader(
                    activity,
                    style,
                    "套娃层数与放水阈值",
                    "超出层数自动回收旧套娃页面；到达堆阈值自动执行防重入放水"
                )
            )
            content.addView(fullWidthDivider(activity, style))

            val bodyScroll = ScrollView(activity).apply {
                isVerticalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp16, dp12, dp16, dp16)
            }
            bodyScroll.addView(
                body,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val initial = HostRuntime.config.normalized()
            var depth = initial.maxNestedStackDepth
            var warnMb = initial.heapWarnThresholdMb
            var criticalMb = initial.heapCriticalThresholdMb

            // 顶部实时摘要卡片
            val summaryTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(style.primaryTextColor)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp12, dp12, dp12, dp12)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = DouyinStyleSampler.dpF(activity, 10f)
                    setColor(if (style.isDark) 0xFF1A1C24.toInt() else 0xFFF5F5F7.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp16
                }
            }
            body.addView(summaryTv)

            // ---- 1. 最大套娃层数分段选择（2~5 层） ----
            val depthLabel = TextView(activity).apply {
                text = "最大保留套娃层数"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(style.primaryTextColor)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val depthValTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(style.accentColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val depthHeader = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp8
                }
            }
            depthHeader.addView(depthLabel)
            depthHeader.addView(depthValTv)
            body.addView(depthHeader)

            val depthSegmentRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp16
                }
            }
            val depthBtns = ArrayList<Pair<Int, TextView>>(4)

            fun saveCurrent() {
                HostRuntime.updateConfig {
                    it.copy(
                        maxNestedStackDepth = depth,
                        heapWarnThresholdMb = warnMb,
                        heapCriticalThresholdMb = criticalMb
                    )
                }
                onConfigChanged()
            }

            fun refreshDepthChips() {
                depthValTv.text = "$depth 层"
                val radius = DouyinStyleSampler.dpF(activity, 10f)
                val idleBg = if (style.isDark) 0xFF2E313E.toInt() else 0xFFF0F1F4.toInt()
                for ((d, tv) in depthBtns) {
                    val selected = d == depth
                    tv.setTextColor(if (selected) Color.WHITE else style.primaryTextColor)
                    tv.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    tv.background = DouyinStyleSampler.createRipple(
                        isDark = selected || style.isDark,
                        cornerRadiusPx = radius,
                        solidColor = if (selected) style.accentColor else idleBg
                    )
                }
            }

            // ---- 2. 警戒水位与高压水位双滑块 ----
            val warnValTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(style.accentColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val critValTv = TextView(activity).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(style.accentColor)
                typeface = Typeface.DEFAULT_BOLD
            }
            val warnSeek = createStyledSeekBar(activity, style, max = 320, progress = warnMb - 240)
            val critSeek = createStyledSeekBar(activity, style, max = 360, progress = criticalMb - 320)

            fun refreshTextAndBars() {
                val minCrit = (warnMb + 40).coerceAtLeast(320)
                if (criticalMb < minCrit) {
                    criticalMb = minCrit.coerceAtMost(680)
                }
                warnValTv.text = "$warnMb MB"
                critValTv.text = "$criticalMb MB"
                summaryTv.text = "保留 $depth 层  ·  警戒 $warnMb MB  ·  高压 $criticalMb MB"
                if (warnSeek.progress != warnMb - 240) warnSeek.progress = (warnMb - 240).coerceIn(0, 320)
                if (critSeek.progress != criticalMb - 320) critSeek.progress = (criticalMb - 320).coerceIn(0, 360)
                refreshDepthChips()
            }

            for (d in 2..5) {
                val btn = TextView(activity).apply {
                    text = "${d}层"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    gravity = Gravity.CENTER
                    minimumHeight = DouyinStyleSampler.dp(activity, 38f)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (d > 2) leftMargin = dp8
                    }
                    setOnClickListener {
                        depth = d
                        refreshTextAndBars()
                        saveCurrent()
                    }
                }
                depthBtns.add(d to btn)
                depthSegmentRow.addView(btn)
            }
            body.addView(depthSegmentRow)

            // 警戒水位头（带快捷预设为 360）
            val warnHeader = buildSliderHeaderRow(
                activity = activity,
                style = style,
                label = "警戒放水线 (240~560 MB)",
                valueTv = warnValTv,
                resetText = "360M"
            ) {
                warnMb = 360
                if (criticalMb < 400) criticalMb = 400
                refreshTextAndBars()
                saveCurrent()
            }
            warnSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    warnMb = (240 + progress).coerceIn(240, 560)
                    val minCrit = (warnMb + 40).coerceAtLeast(320)
                    if (criticalMb < minCrit) {
                        criticalMb = minCrit.coerceAtMost(680)
                    }
                    refreshTextAndBars()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    warnMb = (240 + (bar?.progress ?: (warnMb - 240))).coerceIn(240, 560)
                    val minCrit = (warnMb + 40).coerceAtLeast(320)
                    if (criticalMb < minCrit) {
                        criticalMb = minCrit.coerceAtMost(680)
                    }
                    refreshTextAndBars()
                    saveCurrent()
                }
            })
            body.addView(warnHeader)
            body.addView(warnSeek, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DouyinStyleSampler.dp(activity, 6f)
                bottomMargin = dp16
            })

            // 高压水位头（始终 >= 警戒 + 40 MB）
            val critHeader = buildSliderHeaderRow(
                activity = activity,
                style = style,
                label = "高压强排线 (≥警戒+40 MB)",
                valueTv = critValTv,
                resetText = "480M"
            ) {
                val minCrit = (warnMb + 40).coerceAtLeast(320)
                criticalMb = 480.coerceAtLeast(minCrit).coerceAtMost(680)
                refreshTextAndBars()
                saveCurrent()
            }
            critSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val minCrit = (warnMb + 40).coerceAtLeast(320)
                    criticalMb = (320 + progress).coerceIn(minCrit, 680)
                    refreshTextAndBars()
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {}

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val minCrit = (warnMb + 40).coerceAtLeast(320)
                    criticalMb = (320 + (bar?.progress ?: (criticalMb - 320))).coerceIn(minCrit, 680)
                    refreshTextAndBars()
                    saveCurrent()
                }
            })
            body.addView(critHeader)
            body.addView(critSeek, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = DouyinStyleSampler.dp(activity, 6f)
                bottomMargin = dp16
            })

            refreshTextAndBars()

            // 底部双按钮：恢复默认 + 完成
            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val resetAllBtn = buildSecondaryButton(activity, style, "恢复默认") {
                depth = 3
                warnMb = 360
                criticalMb = 480
                refreshTextAndBars()
                saveCurrent()
                safeToast(activity, "已恢复默认（3 层 / 360M / 480M）")
            }
            (resetAllBtn.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
                rightMargin = DouyinStyleSampler.dp(activity, 10f)
            }
            val doneBtn = buildPrimaryButton(activity, style, "完成") {
                sheet.dismissAnimated()
            }
            (doneBtn.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
            }
            btnRow.addView(resetAllBtn)
            btnRow.addView(doneBtn)
            body.addView(btnRow)

            content.addView(bodyScroll)
            sheet.setSheetContent(content)
            sheet.show()
        }.onFailure {
            HostRuntime.recordError(TAG, "打开套娃阈值调校半屏弹窗失败", it)
        }
    }

    /**
     * 图标布局调试信息查看与一键复制底部半屏弹窗。
     */
    fun showDebugInfoSheet(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        runCatching {
            val sheet = BaseSheetDialog(activity, style)
            val dp16 = DouyinStyleSampler.dp(activity, 16f)
            val dp12 = DouyinStyleSampler.dp(activity, 12f)

            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            content.addView(
                buildHeader(
                    activity,
                    style,
                    "图标布局调试信息",
                    "展示最近一次长按评论区图片量取的宿主原生槽位规格"
                )
            )
            content.addView(fullWidthDivider(activity, style))

            val raw = HostRuntime.getCommentIconDebugInfo()
            val displayText = raw.ifBlank { "暂无数据（请先在评论区长按一次图片或实况照片以触发量取）" }

            val bodyScroll = ScrollView(activity).apply {
                isVerticalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp16, dp12, dp16, dp16)
            }
            bodyScroll.addView(
                body,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val infoBox = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = DouyinStyleSampler.dpF(activity, 10f)
                    setColor(if (style.isDark) 0xFF1A1C24.toInt() else 0xFFF5F5F7.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp16
                }
            }
            val infoTv = TextView(activity).apply {
                text = displayText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(style.primaryTextColor)
                typeface = Typeface.MONOSPACE
                setLineSpacing(DouyinStyleSampler.dpF(activity, 3f), 1f)
                setTextIsSelectable(true)
                setPadding(dp12, dp12, dp12, dp12)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            infoBox.addView(infoTv)
            body.addView(infoBox)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val copyBtn = buildSecondaryButton(activity, style, "复制信息") {
                runCatching {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("DySearchClean_IconDebug", displayText))
                    safeToast(activity, "已复制到剪贴板", force = true)
                }.onFailure {
                    HostRuntime.recordError(TAG, "复制图标调试信息失败", it)
                }
            }
            (copyBtn.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
                rightMargin = DouyinStyleSampler.dp(activity, 10f)
            }

            val closeBtn = buildPrimaryButton(activity, style, "关闭") {
                sheet.dismissAnimated()
            }
            (closeBtn.layoutParams as LinearLayout.LayoutParams).apply {
                width = 0
                weight = 1f
            }

            btnRow.addView(copyBtn)
            btnRow.addView(closeBtn)
            body.addView(btnRow)

            content.addView(bodyScroll)
            sheet.setSheetContent(content)
            sheet.show()
        }.onFailure {
            HostRuntime.recordError(TAG, "打开调试信息半屏弹窗失败", it)
        }
    }

    private fun buildHeader(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        title: String,
        subtitle: String?
    ): View {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(
                DouyinStyleSampler.dp(activity, 20f),
                DouyinStyleSampler.dp(activity, 10f),
                DouyinStyleSampler.dp(activity, 20f),
                DouyinStyleSampler.dp(activity, 14f)
            )
        }

        // 顶部居中抓手条
        val handle = View(activity).apply {
            val w = DouyinStyleSampler.dp(activity, 36f)
            val h = DouyinStyleSampler.dp(activity, 4f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = h / 2f
                setColor(if (style.isDark) 0x33FFFFFF else 0x26161823)
            }
            layoutParams = LinearLayout.LayoutParams(w, h).apply {
                bottomMargin = DouyinStyleSampler.dp(activity, 12f)
            }
        }
        box.addView(handle)

        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(style.primaryTextColor)
            gravity = Gravity.CENTER
        }
        box.addView(titleTv)

        if (!subtitle.isNullOrBlank()) {
            val subTv = TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(style.secondaryTextColor)
                gravity = Gravity.CENTER
                setPadding(0, DouyinStyleSampler.dp(activity, 4f), 0, 0)
            }
            box.addView(subTv)
        }

        return box
    }

    private fun buildSliderHeaderRow(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        label: String,
        valueTv: TextView,
        resetText: String,
        onReset: () -> Unit
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val labelTv = TextView(activity).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(style.primaryTextColor)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val resetBtn = TextView(activity).apply {
            text = resetText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(style.primaryTextColor)
            gravity = Gravity.CENTER
            val pH = DouyinStyleSampler.dp(activity, 10f)
            val pV = DouyinStyleSampler.dp(activity, 5f)
            setPadding(pH, pV, pH, pV)
            background = DouyinStyleSampler.createRipple(
                style.isDark,
                DouyinStyleSampler.dpF(activity, 14f),
                if (style.isDark) 0xFF333645.toInt() else 0xFFEEEEF0.toInt()
            )
            setOnClickListener { runCatching { onReset() } }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = DouyinStyleSampler.dp(activity, 10f)
            }
        }

        row.addView(labelTv)
        row.addView(valueTv)
        row.addView(resetBtn)
        return row
    }

    private fun createStyledSeekBar(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        max: Int,
        progress: Int
    ): SeekBar {
        return SeekBar(activity).apply {
            this.max = max
            this.progress = progress.coerceIn(0, max)
            val trackBg = if (style.isDark) 0x33FFFFFF else 0x22161823
            progressTintList = ColorStateList.valueOf(style.accentColor)
            progressBackgroundTintList = ColorStateList.valueOf(trackBg)
            thumbTintList = ColorStateList.valueOf(style.accentColor)
        }
    }

    private fun buildPrimaryButton(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        text: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(activity).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minimumHeight = DouyinStyleSampler.dp(activity, 46f)
            background = DouyinStyleSampler.createRipple(
                isDark = true,
                cornerRadiusPx = DouyinStyleSampler.dpF(activity, 23f),
                solidColor = style.accentColor
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { runCatching { onClick() } }
        }
    }

    private fun buildSecondaryButton(
        activity: Activity,
        style: DouyinStyleSampler.SampledStyle,
        text: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(activity).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTextColor(style.primaryTextColor)
            gravity = Gravity.CENTER
            minimumHeight = DouyinStyleSampler.dp(activity, 46f)
            background = DouyinStyleSampler.createRipple(
                isDark = style.isDark,
                cornerRadiusPx = DouyinStyleSampler.dpF(activity, 23f),
                solidColor = if (style.isDark) 0xFF333645.toInt() else 0xFFEEEEF0.toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { runCatching { onClick() } }
        }
    }

    private fun fullWidthDivider(activity: Activity, style: DouyinStyleSampler.SampledStyle): View {
        return View(activity).apply {
            setBackgroundColor(style.dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                style.dividerHeightPx.coerceAtLeast(1)
            )
        }
    }

    private fun insetDivider(activity: Activity, style: DouyinStyleSampler.SampledStyle): View {
        return View(activity).apply {
            setBackgroundColor(style.dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                style.dividerHeightPx.coerceAtLeast(1)
            ).apply {
                leftMargin = DouyinStyleSampler.dp(activity, 16f)
                rightMargin = DouyinStyleSampler.dp(activity, 16f)
            }
        }
    }

    private fun safeToast(activity: Activity, message: String, force: Boolean = false) {
        runCatching {
            SafeToast.show(message, force)
        }.onFailure {
            runCatching {
                android.widget.Toast.makeText(activity.applicationContext, message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 底部圆角弹出基础 Dialog，封装遮罩淡入淡出、面板上滑下滑、导航栏 Insets 适配与防重入关闭。
     */
    private class BaseSheetDialog(
        private val activity: Activity,
        private val style: DouyinStyleSampler.SampledStyle
    ) : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {

        private val rootOverlay = FrameLayout(activity)
        private val sheetContainer = FrameLayout(activity)
        private var dismissing = false

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    @Suppress("DEPRECATION")
                    navigationBarColor = style.sheetBgColor
                }
                syncSystemBarsAppearance(this, style)
            }

            rootOverlay.setBackgroundColor(0x66000000)
            rootOverlay.alpha = 0f
            rootOverlay.setOnClickListener { dismissAnimated() }

            val radius = DouyinStyleSampler.dpF(activity, 16f)
            sheetContainer.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
                setColor(style.sheetBgColor)
            }
            sheetContainer.isClickable = true

            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            rootOverlay.addView(sheetContainer, lp)
            setContentView(rootOverlay)

            // 自动为底部导航栏预留安全内边距
            rootOverlay.setOnApplyWindowInsetsListener { _, insets ->
                val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.ime()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                sheetContainer.setPadding(0, 0, 0, bottomInset)
                insets
            }

            setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                    event.action == android.view.KeyEvent.ACTION_UP
                ) {
                    dismissAnimated()
                    true
                } else {
                    false
                }
            }
        }

        fun setSheetContent(child: View) {
            sheetContainer.removeAllViews()
            sheetContainer.addView(
                child,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        override fun show() {
            if (activity.isFinishing || activity.isDestroyed) return
            super.show()
            sheetContainer.post {
                val h = sheetContainer.height.toFloat().coerceAtLeast(DouyinStyleSampler.dpF(activity, 260f))
                sheetContainer.translationY = h
                rootOverlay.animate()
                    .alpha(1f)
                    .setDuration(200L)
                    .start()
                sheetContainer.animate()
                    .translationY(0f)
                    .setDuration(240L)
                    .setInterpolator(DecelerateInterpolator(2.0f))
                    .start()
            }
        }

        fun dismissAnimated() {
            if (dismissing) return
            dismissing = true
            runCatching {
                val h = sheetContainer.height.toFloat().coerceAtLeast(DouyinStyleSampler.dpF(activity, 260f))
                rootOverlay.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .start()
                ObjectAnimator.ofFloat(sheetContainer, View.TRANSLATION_Y, sheetContainer.translationY, h).apply {
                    duration = 200L
                    interpolator = DecelerateInterpolator(1.6f)
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            runCatching { superDismiss() }
                        }
                    })
                    start()
                }
            }.onFailure {
                runCatching { superDismiss() }
            }
        }

        override fun dismiss() {
            if (!dismissing) {
                dismissAnimated()
            }
        }

        private fun superDismiss() {
            if (isShowing) {
                super.dismiss()
            }
        }

        @Suppress("DEPRECATION")
        private fun syncSystemBarsAppearance(window: android.view.Window, style: DouyinStyleSampler.SampledStyle) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val c = window.insetsController ?: return@runCatching
                    val navMask = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    c.setSystemBarsAppearance(if (style.isLightNavBar) navMask else 0, navMask)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    var vis = window.decorView.systemUiVisibility
                    vis = if (style.isLightNavBar) {
                        vis or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                    } else {
                        vis and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                    }
                    window.decorView.systemUiVisibility = vis
                }
            }
        }
    }

    private class CheckMarkDrawable(private val color: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = this@CheckMarkDrawable.color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            paint.strokeWidth = (w * 0.12f).coerceAtLeast(3f)
            val x1 = b.left + w * 0.22f
            val y1 = b.top + h * 0.52f
            val x2 = b.left + w * 0.42f
            val y2 = b.top + h * 0.72f
            val x3 = b.left + w * 0.80f
            val y3 = b.top + h * 0.30f
            canvas.drawLine(x1, y1, x2, y2, paint)
            canvas.drawLine(x2, y2, x3, y3, paint)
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
