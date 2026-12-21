package com.douplus.lite.ui;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/**
 * 纯代码绘制的「图片」线条图标（圆角相框 + 太阳 + 山峰）。
 */
public final class SaveIconDrawable extends Drawable {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final int sizePx;

    public SaveIconDrawable(int color, float strokePx, int sizePx) {
        this.sizePx = sizePx;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(strokePx);
        paint.setColor(color);
    }

    /** 二次校准时更新线宽（尺寸变化后等比缩放），并触发重绘 */
    public void updateStroke(float strokePx) {
        paint.setStrokeWidth(strokePx);
        invalidateSelf();
    }

    @Override
    public void draw(Canvas canvas) {
        float w = getBounds().width();
        float h = getBounds().height();
        if (w <= 0 || h <= 0) {
            return;
        }
        float s = Math.min(w, h);
        canvas.save();
        canvas.translate((w - s) / 2f, (h - s) / 2f);

        float stroke = paint.getStrokeWidth();

        rect.set(stroke / 2f, stroke / 2f, s - stroke / 2f, s - stroke / 2f);
        canvas.drawRoundRect(rect, s * 0.22f, s * 0.22f, paint);

        canvas.drawCircle(s * 0.31f, s * 0.32f, s * 0.065f, paint);

        path.reset();
        path.moveTo(s * 0.16f, s * 0.74f);
        path.lineTo(s * 0.39f, s * 0.49f);
        path.lineTo(s * 0.55f, s * 0.62f);
        path.lineTo(s * 0.84f, s * 0.37f);
        canvas.drawPath(path, paint);

        canvas.restore();
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return sizePx;
    }

    @Override
    public int getIntrinsicHeight() {
        return sizePx;
    }
}
