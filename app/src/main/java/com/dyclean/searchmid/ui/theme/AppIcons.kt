package com.dyclean.searchmid.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * 轻量化定制矢量图标集：保留经典模块语义图标与实况合成专用图标，
 * 搭配 Material Rounded 图标库使用。
 */
object AppIcons {
    val ShieldClean: ImageVector by lazy {
        ImageVector.Builder(
            name = "ShieldClean",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 3f)
                lineTo(19f, 6f)
                verticalLineTo(11.5f)
                curveTo(19f, 16.1f, 16.0f, 19.6f, 12f, 21f)
                curveTo(8.0f, 19.6f, 5f, 16.1f, 5f, 11.5f)
                verticalLineTo(6f)
                close()
            }
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(9f, 12.2f)
                lineTo(11.1f, 14.3f)
                lineTo(15.2f, 9.8f)
            }
        }.build()
    }

    val HookNode: ImageVector by lazy {
        ImageVector.Builder(
            name = "HookNode",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(10f, 14f)
                lineTo(14f, 10f)
                moveTo(8.5f, 17.5f)
                lineTo(6.5f, 17.5f)
                curveTo(4.6f, 17.5f, 3f, 15.9f, 3f, 14f)
                curveTo(3f, 12.1f, 4.6f, 10.5f, 6.5f, 10.5f)
                lineTo(8.5f, 10.5f)
                moveTo(15.5f, 6.5f)
                lineTo(17.5f, 6.5f)
                curveTo(19.4f, 6.5f, 21f, 8.1f, 21f, 10f)
                curveTo(21f, 11.9f, 19.4f, 13.5f, 17.5f, 13.5f)
                lineTo(15.5f, 13.5f)
            }
        }.build()
    }

    val LogTerminal: ImageVector by lazy {
        ImageVector.Builder(
            name = "LogTerminal",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 5f)
                horizontalLineTo(20f)
                verticalLineTo(19f)
                horizontalLineTo(4f)
                close()
                moveTo(8f, 10f)
                lineTo(10.5f, 12f)
                lineTo(8f, 14f)
                moveTo(12.5f, 14f)
                horizontalLineTo(16f)
            }
        }.build()
    }

    val LivePhotoMark: ImageVector by lazy {
        ImageVector.Builder(
            name = "LivePhotoMark",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            // 外圈虚线感环（用四段圆弧模拟 Live Photo 标志）
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(12f, 3.2f)
                curveTo(16.86f, 3.2f, 20.8f, 7.14f, 20.8f, 12f)
                moveTo(20.8f, 12f)
                curveTo(20.8f, 16.86f, 16.86f, 20.8f, 12f, 20.8f)
                moveTo(12f, 20.8f)
                curveTo(7.14f, 20.8f, 3.2f, 16.86f, 3.2f, 12f)
                moveTo(3.2f, 12f)
                curveTo(3.2f, 7.14f, 7.14f, 3.2f, 12f, 3.2f)
            }
            // 中环
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(12f, 7.2f)
                curveTo(14.65f, 7.2f, 16.8f, 9.35f, 16.8f, 12f)
                curveTo(16.8f, 14.65f, 14.65f, 16.8f, 12f, 16.8f)
                curveTo(9.35f, 16.8f, 7.2f, 14.65f, 7.2f, 12f)
                curveTo(7.2f, 9.35f, 9.35f, 7.2f, 12f, 7.2f)
                close()
            }
            // 实心中心点
            path(fill = SolidColor(Color.White)) {
                moveTo(12f, 10.2f)
                curveTo(12.99f, 10.2f, 13.8f, 11.01f, 13.8f, 12f)
                curveTo(13.8f, 12.99f, 12.99f, 13.8f, 12f, 13.8f)
                curveTo(11.01f, 13.8f, 10.2f, 12.99f, 10.2f, 12f)
                curveTo(10.2f, 11.01f, 11.01f, 10.2f, 12f, 10.2f)
                close()
            }
        }.build()
    }

    val SaveDownloadMark: ImageVector by lazy {
        ImageVector.Builder(
            name = "SaveDownloadMark",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 4f)
                verticalLineTo(14.5f)
                moveTo(8f, 11f)
                lineTo(12f, 15f)
                lineTo(16f, 11f)
                moveTo(5f, 17f)
                verticalLineTo(19f)
                horizontalLineTo(19f)
                verticalLineTo(17f)
            }
        }.build()
    }

    val DouyinShareMock: ImageVector by lazy {
        ImageVector.Builder(
            name = "DouyinShareMock",
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 1.85f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(14f, 5f)
                lineTo(20f, 11f)
                lineTo(14f, 17f)
                verticalLineTo(13.5f)
                curveTo(9.5f, 13.5f, 6.2f, 15.2f, 4f, 19f)
                curveTo(4.8f, 12.8f, 8.2f, 8.8f, 14f, 8.5f)
                close()
            }
        }.build()
    }
}
