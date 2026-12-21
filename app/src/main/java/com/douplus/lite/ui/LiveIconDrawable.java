package com.douplus.lite.ui;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/**
 * 纯代码绘制的「实况」图标（中心实心圆点 + 中层空心圆环 + 外圈 12 个放射状圆点）。
 */
public final class LiveIconDrawable extends Drawable {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int sizePx;

    public LiveIconDrawable(int color, float strokePx, int sizePx) {
        this.sizePx = sizePx;
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(strokePx);
        paint.setColor(color);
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
        float c = s / 2f;

        paint.setStyle(Paint.Style.FILL);
        canvas.drawCircle(c, c, s * 0.075f, paint);

        paint.setStyle(Paint.Style.STROKE);
        canvas.drawCircle(c, c, s * 0.21f, paint);

        paint.setStyle(Paint.Style.FILL);
        final int dots = 12;
        final float ringR = s * 0.40f;
        final float dotR = s * 0.033f;
        for (int i = 0; i < dots; i++) {
            double ang = Math.PI * 2.0 * i / dots;
            float dx = c + (float) (ringR * Math.cos(ang));
            float dy = c + (float) (ringR * Math.sin(ang));
            canvas.drawCircle(dx, dy, dotR, paint);
        }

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
