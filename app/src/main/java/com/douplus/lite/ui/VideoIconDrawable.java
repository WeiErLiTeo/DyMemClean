package com.douplus.lite.ui;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/**
 * 纯代码绘制的「视频」图标（向右圆角三角形线框）。
 */
public final class VideoIconDrawable extends Drawable {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final int sizePx;

    public VideoIconDrawable(int color, float strokePx, int sizePx) {
        this.sizePx = sizePx;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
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

        float th = s * 0.60f;
        float tw = th * 0.84f;
        float cx = s / 2f + s * 0.02f;
        float cy = s / 2f;

        float[] px = {cx - tw / 2f, cx - tw / 2f, cx + tw / 2f};
        float[] py = {cy - th / 2f, cy + th / 2f, cy};

        float r = th * 0.26f;

        path.reset();
        for (int i = 0; i < 3; i++) {
            float curX = px[i];
            float curY = py[i];
            float prevX = px[(i + 2) % 3];
            float prevY = py[(i + 2) % 3];
            float nextX = px[(i + 1) % 3];
            float nextY = py[(i + 1) % 3];

            float v1x = prevX - curX, v1y = prevY - curY;
            float l1 = (float) Math.sqrt(v1x * v1x + v1y * v1y);
            v1x /= l1;
            v1y /= l1;
            float v2x = nextX - curX, v2y = nextY - curY;
            float l2 = (float) Math.sqrt(v2x * v2x + v2y * v2y);
            v2x /= l2;
            v2y /= l2;

            float p1x = curX + v1x * r, p1y = curY + v1y * r;
            float p2x = curX + v2x * r, p2y = curY + v2y * r;

            if (i == 0) {
                path.moveTo(p1x, p1y);
            } else {
                path.lineTo(p1x, p1y);
            }
            path.quadTo(curX, curY, p2x, p2y);
        }
        path.close();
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
