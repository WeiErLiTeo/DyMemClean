package com.douplus.lite.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.douplus.lite.Config;
import com.douplus.lite.save.MediaSaver;
import com.douplus.lite.util.Reflect;
import com.douplus.lite.util.XLog;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;

/**
 * 评论长按弹窗注入面板（已修复 13px 文字左偏问题：保持布局槽宽固定为原生 spec[0]，仅按 userDp 缩放内部图形与 iconInset）。
 */
public final class SavePanel {

    private static final String UI_MANAGER_CLASS = "com.ss.android.ugc.aweme.kiwi.ui.QUIManager";
    private static final String ITEM_VIEW_NAME = "CommentLongPressItemView";
    private static final Object TAG_INJECTED = "douplus_panel_injected";

    private static final int MAX_RETRY = 8;
    private static final long RETRY_MS = 150;

    private SavePanel() {
    }

    public static void inject(Object fragment, Dialog dialog) {
        tryInject(fragment, dialog, 0);
    }

    private static void tryInject(Object fragment, Dialog dialog, int attempt) {
        try {
            if (fragment == null || dialog == null) {
                return;
            }
            ViewGroup rootView = findRootView(dialog);
            if (rootView == null) {
                retry(fragment, dialog, attempt, "rootView not found");
                return;
            }

            View nativeItem = findViewByName(rootView, ITEM_VIEW_NAME);
            LinearLayout menu = findMenuContainer(rootView, nativeItem);
            if (menu == null) {
                retry(fragment, dialog, attempt, "menu container not found");
                return;
            }
            if (menu.findViewWithTag(TAG_INJECTED) != null) {
                return;
            }

            Object comment = findComment(fragment);
            if (comment == null) {
                retry(fragment, dialog, attempt, "Comment not found");
                return;
            }
            List<?> images = CommentMedia.images(comment);
            int count = images == null ? 0 : images.size();
            int pos = findCurrentPos(fragment, comment, count);

            Context ctx = dialog.getContext();
            TextView titleView = findTitleView(rootView);
            View panel = buildPanel(ctx, titleView, nativeItem, dialog, comment, images, pos);
            menu.addView(panel, 0);
        } catch (Throwable t) {
            XLog.e("SavePanel.inject failed", t);
        }
    }

    private static void retry(Object fragment, Dialog dialog, int attempt, String why) {
        if (attempt >= MAX_RETRY) {
            return;
        }
        try {
            if (dialog.getWindow() == null || dialog.getWindow().getDecorView() == null) {
                return;
            }
            dialog.getWindow().getDecorView().postDelayed(() -> {
                try {
                    if (dialog.isShowing()) {
                        tryInject(fragment, dialog, attempt + 1);
                    }
                } catch (Throwable t) {
                    XLog.e("SavePanel retry failed", t);
                }
            }, RETRY_MS);
        } catch (Throwable ignored) {
        }
    }

    private static View buildPanel(Context ctx, TextView titleView, View nativeItem,
                                   Dialog dialog, Object comment, List<?> images, int pos) {
        TextView styleSrc = nativeItem instanceof ViewGroup
                ? firstTextView((ViewGroup) nativeItem) : null;
        if (styleSrc == null) {
            styleSrc = titleView;
        }
        int textColor = styleSrc != null ? styleSrc.getCurrentTextColor()
                : Color.parseColor("#FF333333");
        float textSizePx = styleSrc != null ? styleSrc.getTextSize() : sp(ctx, 16);

        int count = images == null ? 0 : images.size();
        int cur = Math.max(0, Math.min(pos, count - 1));
        Object image = CommentMedia.image(comment, cur);
        String imageUrl = CommentMedia.imageUrl(image);
        String videoUrl = CommentMedia.videoUrl(image);
        boolean live = videoUrl != null;
        boolean hasImage = count > 0;

        // ---- 图标规格：布局槽宽固定为原生 spec[0]，仅按 userDp 缩放内部图形与 iconInset ----
        final int userDp = Config.iconSizeDp();
        int[] spec = measureNativeIcon(nativeItem, ctx);
        int slot = spec[0];
        int graphicSize = userDp > 0 ? dp(ctx, userDp) : Math.min(spec[1], slot);
        int containerSize = Math.max(slot, graphicSize);
        int iconInset = Math.max(0, (containerSize - graphicSize) / 2);
        float stroke = Math.max(dp(ctx, 0.95f),
                Math.min(dp(ctx, 1.35f), graphicSize * 0.055f));

        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setTag(TAG_INJECTED);
        panel.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (!hasImage) {
            return panel;
        }

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        applyNativeRowMetrics(ctx, nativeItem, row);

        final ImageView icon = new ImageView(ctx);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(containerSize, containerSize);
        ilp.leftMargin = spec[2] + dp(ctx, Config.iconOffsetDp());
        ilp.rightMargin = spec[3];
        icon.setLayoutParams(ilp);
        icon.setPadding(iconInset, iconInset, iconInset, iconInset);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImageDrawable(new SaveIconDrawable(textColor, stroke, graphicSize));
        row.addView(icon);
        recordIconDebug(ctx, spec, containerSize, graphicSize, ilp.leftMargin, nativeItem);

        final View nativeRef = nativeItem;
        row.post(() -> calibrate(ctx, nativeRef, row, icon));

        TextView saveImage = new TextView(ctx);
        saveImage.setText(live ? "保存实况/视频" : "保存图片");
        saveImage.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx);
        saveImage.setTextColor(textColor);
        saveImage.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(saveImage);

        final Context appCtx = ctx;
        final String iu = imageUrl;
        final String vu = videoUrl;
        row.setOnClickListener(v -> {
            dialog.dismiss();
            if (live) {
                MediaSaver.saveLivePhoto(appCtx, iu, vu);
            } else {
                MediaSaver.saveImage(appCtx, iu);
            }
        });

        if (live && Config.showLive()) {
            View liveBtn = iconButton(ctx, new LiveIconDrawable(textColor, dp(ctx, 1.2f), dp(ctx, 20)), textColor);
            liveBtn.setOnClickListener(v -> {
                dialog.dismiss();
                MediaSaver.saveLivePhoto(appCtx, iu, vu);
            });
            row.addView(liveBtn);
        }
        if (live && Config.showVideo()) {
            View videoBtn = iconButton(ctx, new VideoIconDrawable(textColor, dp(ctx, 1.2f), dp(ctx, 20)), textColor);
            videoBtn.setOnClickListener(v -> {
                dialog.dismiss();
                MediaSaver.saveVideo(appCtx, vu);
            });
            row.addView(videoBtn);
        }
        panel.addView(row);
        return panel;
    }

    private static int[] measureNativeIcon(View nativeItem, Context ctx) {
        int container = dp(ctx, 22);
        int graphic = container;
        int leftM = 0;
        int rightM = dp(ctx, 8);
        if (nativeItem instanceof ViewGroup) {
            ImageView iv = bestIconView((ViewGroup) nativeItem);
            if (iv != null) {
                if (iv.getWidth() > 0 && iv.getHeight() > 0) {
                    container = Math.min(iv.getWidth(), iv.getHeight());
                } else {
                    ViewGroup.LayoutParams lp0 = iv.getLayoutParams();
                    if (lp0 != null && lp0.width > 0 && lp0.height > 0) {
                        container = Math.min(lp0.width, lp0.height);
                    }
                }
                Drawable d = iv.getDrawable();
                if (d != null) {
                    // 1) 先取内在尺寸（onShow 阶段即可用）
                    int iw = d.getIntrinsicWidth();
                    int ih = d.getIntrinsicHeight();
                    if (iw > 0 && ih > 0 && iw <= container && ih <= container) {
                        graphic = Math.min(iw, ih);
                    }
                    // 2) 布局后 bounds 更准，且必须严格小于容器才采信
                    Rect b = d.getBounds();
                    if (b.width() > 0 && b.height() > 0 && b.width() < container) {
                        graphic = Math.min(b.width(), b.height());
                    }
                }
                ViewGroup.LayoutParams lp = iv.getLayoutParams();
                if (lp instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                    if (llp.leftMargin > 0) {
                        leftM = llp.leftMargin;
                    }
                    if (llp.rightMargin > 0) {
                        rightM = llp.rightMargin;
                    }
                }
            }
        }
        if (container < dp(ctx, 14)) {
            container = dp(ctx, 22);
        }
        if (graphic > container || graphic < dp(ctx, 8)) {
            graphic = container;
        }
        return new int[]{container, graphic, leftM, rightM};
    }

    /**
     * 布局后二次校准：无论自动还是手动模式，布局槽宽均锁死为原生 spec[0]（除非图形更大），
     * 图形尺寸由 userDp 决定并通过对称 padding 居中，确保右侧文字起点与原生条目零偏差对齐。
     */
    private static void calibrate(Context ctx, View nativeItem, LinearLayout row, ImageView icon) {
        try {
            boolean changed = false;
            int[] s = measureNativeIcon(nativeItem, ctx);
            int userDp = Config.iconSizeDp();
            int off = dp(ctx, Config.iconOffsetDp());
            int slot = s[0];
            int graphic = userDp > 0 ? dp(ctx, userDp) : Math.min(s[1], slot);
            int cs = Math.max(slot, graphic);
            int ins = Math.max(0, (cs - graphic) / 2);

            ViewGroup.LayoutParams lp = icon.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
                if (llp.width != cs || llp.height != cs
                        || llp.leftMargin != s[2] + off || llp.rightMargin != s[3]) {
                    llp.width = cs;
                    llp.height = cs;
                    llp.leftMargin = s[2] + off;
                    llp.rightMargin = s[3];
                    changed = true;
                }
            }
            if (icon.getPaddingLeft() != ins || icon.getPaddingRight() != ins
                    || icon.getPaddingTop() != ins || icon.getPaddingBottom() != ins) {
                icon.setPadding(ins, ins, ins, ins);
                changed = true;
            }
            float stroke = Math.max(dp(ctx, 0.95f),
                    Math.min(dp(ctx, 1.35f), graphic * 0.055f));
            Drawable d = icon.getDrawable();
            if (d instanceof SaveIconDrawable) {
                ((SaveIconDrawable) d).updateStroke(stroke);
            }
            int nh = nativeItem != null ? nativeItem.getHeight() : 0;
            if (nh > 0 && row.getMinimumHeight() != nh) {
                row.setMinimumHeight(nh);
                changed = true;
            }
            if (changed) {
                icon.requestLayout();
                row.requestLayout();
            }
            if (lp instanceof LinearLayout.LayoutParams) {
                recordIconDebug(ctx, s, cs, graphic,
                        ((LinearLayout.LayoutParams) lp).leftMargin, nativeItem);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void recordIconDebug(Context ctx, int[] spec, int containerSize,
                                        int graphicSize, int appliedLeft, View nativeItem) {
        try {
            float d = ctx.getResources().getDisplayMetrics().density;
            int nh = nativeItem != null ? nativeItem.getHeight() : 0;
            int inset = Math.max(0, (containerSize - graphicSize) / 2);
            String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            String info = String.format(
                    Locale.US,
                    "[%s] 原生量取: 槽宽 %dpx(%.1fdp)  图形 %dpx(%.1fdp)\n"
                            + "原生边距: 左 %dpx(%.1fdp)  右 %dpx(%.1fdp)  行高 %dpx\n"
                            + "实际生效: 槽宽 %dpx(%.1fdp)  图形 %dpx(%.1fdp)  留白 %dpx  左距 %dpx\n"
                            + "当前设置: 大小 %ddp(0=自动)  偏移 %+ddp",
                    ts,
                    spec[0], spec[0] / d, spec[1], spec[1] / d,
                    spec[2], spec[2] / d, spec[3], spec[3] / d, nh,
                    containerSize, containerSize / d, graphicSize, graphicSize / d, inset, appliedLeft,
                    Config.iconSizeDp(), Config.iconOffsetDp());
            Config.updateIconDebugInfo(info);
        } catch (Throwable ignored) {
        }
    }

    private static ImageView bestIconView(ViewGroup root) {
        if (root == null) {
            return null;
        }
        ImageView fallback = null;
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 100) {
            View v = queue.poll();
            if (v instanceof ImageView) {
                ImageView iv = (ImageView) v;
                if (iv.getDrawable() != null) {
                    return iv;
                }
                if (fallback == null) {
                    fallback = iv;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return fallback;
    }

    private static View iconButton(Context ctx, Drawable icon, int textColor) {
        ImageView btn = new ImageView(ctx);
        int size = dp(ctx, 36);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.leftMargin = dp(ctx, 10);
        lp.gravity = Gravity.CENTER_VERTICAL;
        btn.setLayoutParams(lp);
        btn.setScaleType(ImageView.ScaleType.FIT_CENTER);
        btn.setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 8), dp(ctx, 8));

        int c = textColor & 0xFFFFFF;
        double lum = (0.2126 * ((c >> 16) & 0xFF)
                + 0.7152 * ((c >> 8) & 0xFF)
                + 0.0722 * (c & 0xFF)) / 255.0;
        int bg = lum < 0.5 ? Color.parseColor("#FFF2F2F4")
                : Color.parseColor("#FF2C2C2E");
        GradientDrawable bd = new GradientDrawable();
        bd.setShape(GradientDrawable.OVAL);
        bd.setColor(bg);
        btn.setBackground(bd);
        btn.setImageDrawable(icon);
        return btn;
    }

    private static void applyNativeRowMetrics(Context ctx, View nativeItem, LinearLayout row) {
        int hPad = dp(ctx, 20);
        int vPad = dp(ctx, 12);
        int minH = dp(ctx, 48);
        if (nativeItem != null) {
            if (nativeItem.getPaddingLeft() > 0) {
                hPad = nativeItem.getPaddingLeft();
            }
            if (nativeItem.getPaddingTop() > 0) {
                vPad = nativeItem.getPaddingTop();
            }
            if (nativeItem.getHeight() > 0) {
                minH = nativeItem.getHeight();
            } else if (nativeItem.getLayoutParams() != null
                    && nativeItem.getLayoutParams().height > 0) {
                minH = nativeItem.getLayoutParams().height;
            }
            ViewGroup.LayoutParams lp = nativeItem.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams src = (LinearLayout.LayoutParams) lp;
                LinearLayout.LayoutParams mine = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                mine.topMargin = src.topMargin;
                mine.bottomMargin = src.bottomMargin;
                mine.leftMargin = src.leftMargin;
                mine.rightMargin = src.rightMargin;
                row.setLayoutParams(mine);
            }
        }
        if (row.getLayoutParams() == null) {
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        row.setPadding(hPad, vPad, hPad, vPad);
        row.setMinimumHeight(minH);

        try {
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(
                    android.R.attr.selectableItemBackground, tv, true)
                    && tv.resourceId != 0) {
                row.setBackgroundResource(tv.resourceId);
            }
        } catch (Throwable ignored) {
        }
    }

    private static TextView firstTextView(ViewGroup root) {
        if (root == null) {
            return null;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 200) {
            View v = queue.poll();
            if (v instanceof TextView) {
                return (TextView) v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return null;
    }

    private static ViewGroup findRootView(Dialog dialog) {
        Object uiManager = fieldByType(dialog, UI_MANAGER_CLASS);
        if (uiManager == null) {
            uiManager = Reflect.field(dialog, "uiManager");
        }
        if (uiManager != null) {
            Object rv = Reflect.field(uiManager, "rootView");
            if (rv == null) {
                rv = Reflect.callQuiet(uiManager, "rootView");
            }
            if (rv instanceof ViewGroup) {
                return (ViewGroup) rv;
            }
        }
        try {
            if (dialog.getWindow() != null
                    && dialog.getWindow().getDecorView() instanceof ViewGroup) {
                return (ViewGroup) dialog.getWindow().getDecorView();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static LinearLayout findMenuContainer(ViewGroup rootView, View item) {
        if (item != null) {
            LinearLayout c = firstLinearAncestor(item);
            if (c != null && c.getChildCount() > 0) {
                return c;
            }
        }
        TextView title = findTitleView(rootView);
        LinearLayout c = firstLinearAncestor(title);
        if (c != null) {
            return c;
        }
        return firstLinearLayout(rootView, 0);
    }

    private static TextView findTitleView(ViewGroup rootView) {
        try {
            View content = findViewByIdName(rootView, "content");
            if (content instanceof ViewGroup) {
                View t = findViewByIdName((ViewGroup) content, "title");
                if (t instanceof TextView) {
                    return (TextView) t;
                }
            }
            View t = findViewByIdName(rootView, "title");
            if (t instanceof TextView) {
                return (TextView) t;
            }
        } catch (Throwable t) {
            XLog.e("findTitleView failed", t);
        }
        return null;
    }

    private static View findViewByIdName(ViewGroup root, String name) {
        try {
            Context ctx = root.getContext();
            int id = ctx.getResources().getIdentifier(name, "id", ctx.getPackageName());
            if (id != 0) {
                return root.findViewById(id);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static LinearLayout firstLinearAncestor(View start) {
        try {
            if (start == null) {
                return null;
            }
            ViewParent cur = start.getParent();
            while (cur instanceof View) {
                if (cur instanceof LinearLayout) {
                    return (LinearLayout) cur;
                }
                cur = ((View) cur).getParent();
            }
        } catch (Throwable t) {
            XLog.e("firstLinearAncestor failed", t);
        }
        return null;
    }

    private static View findViewByName(ViewGroup root, String classNamePart) {
        if (root == null) {
            return null;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int guard = 0;
        while (!queue.isEmpty() && guard++ < 2000) {
            View v = queue.poll();
            if (v.getClass().getName().contains(classNamePart)) {
                return v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return null;
    }

    private static LinearLayout firstLinearLayout(ViewGroup root, int depth) {
        if (root == null || depth > 8) {
            return null;
        }
        LinearLayout best = null;
        for (int i = 0; i < root.getChildCount(); i++) {
            View c = root.getChildAt(i);
            if (c instanceof LinearLayout) {
                LinearLayout ll = (LinearLayout) c;
                if (ll.getChildCount() > 0) {
                    if (ll.getOrientation() == LinearLayout.VERTICAL) {
                        return ll;
                    }
                    best = ll;
                }
            }
            if (c instanceof ViewGroup) {
                LinearLayout r = firstLinearLayout((ViewGroup) c, depth + 1);
                if (r != null) {
                    return r;
                }
            }
        }
        return best;
    }

    private static final String COMMENT_CLASS = "com.ss.android.ugc.aweme.comment.model.Comment";

    private static Object findComment(Object fragment) {
        Object params = Reflect.field(fragment, "actionParams");
        Object c = params != null ? findFieldByType(params, COMMENT_CLASS, 3) : null;
        if (c == null) {
            c = findFieldByType(fragment, COMMENT_CLASS, 3);
        }
        return c;
    }

    private static int findCurrentPos(Object fragment, Object comment, int imageCount) {
        Object params = Reflect.field(fragment, "actionParams");
        Integer pos = readIntField(params, "currentPos");
        if (pos == null) {
            pos = readIntField(fragment, "currentPos");
        }
        if (pos == null) {
            pos = readIntField(fragment, "mCurrentPos");
        }
        if (pos != null) {
            return pos;
        }
        if (comment == null || imageCount <= 1) {
            return -1;
        }
        Object holder = findCommentHolder(fragment, comment);
        if (holder == null || holder == fragment) {
            holder = fragment;
        }
        for (Integer v : intFieldValues(holder)) {
            if (v != null && v >= 0 && v < imageCount) {
                return v;
            }
        }
        return -1;
    }

    private static Object findCommentHolder(Object root, Object comment) {
        if (root == null || comment == null) {
            return null;
        }
        for (Class<?> c = root.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object v = f.get(root);
                    if (v == null || v == root || v == comment) {
                        continue;
                    }
                    for (Class<?> k = v.getClass(); k != null && k != Object.class;
                         k = k.getSuperclass()) {
                        for (Field ff : k.getDeclaredFields()) {
                            try {
                                if (Modifier.isStatic(ff.getModifiers())) {
                                    continue;
                                }
                                ff.setAccessible(true);
                                if (ff.get(v) == comment) {
                                    return v;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static List<Integer> intFieldValues(Object obj) {
        java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
        if (obj == null) {
            return out;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    if (f.getType() == int.class || f.getType() == Integer.class) {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v instanceof Integer) {
                            out.add((Integer) v);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static Integer readIntField(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                Class<?> t = f.getType();
                if (t == int.class || t == Integer.class) {
                    Object v = f.get(obj);
                    return v instanceof Integer ? (Integer) v : null;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object findFieldByType(Object root, String className, int depth) {
        if (root == null || depth <= 0) {
            return null;
        }
        ArrayDeque<Object> queue = new ArrayDeque<>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        queue.add(root);
        seen.put(root, Boolean.TRUE);
        int level = 0;
        while (!queue.isEmpty() && level < depth) {
            int size = queue.size();
            while (size-- > 0) {
                Object obj = queue.poll();
                Class<?> cls = obj.getClass();
                if (cls.getName().equals(className)) {
                    return obj;
                }
                for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        try {
                            if (Modifier.isStatic(f.getModifiers())) {
                                continue;
                            }
                            f.setAccessible(true);
                            Object v = f.get(obj);
                            if (v == null || seen.containsKey(v)) {
                                continue;
                            }
                            Class<?> vt = v.getClass();
                            if (vt.getName().equals(className)) {
                                return v;
                            }
                            if (isSearchable(vt)) {
                                seen.put(v, Boolean.TRUE);
                                queue.add(v);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            level++;
        }
        return null;
    }

    private static boolean isSearchable(Class<?> c) {
        String n = c.getName();
        if (n.startsWith("java.") || n.startsWith("android.")
                || n.startsWith("androidx.")) {
            return false;
        }
        return !c.isArray() && !c.isPrimitive();
    }

    private static Object fieldByType(Object obj, String className) {
        if (obj == null) {
            return null;
        }
        Class<?> target;
        try {
            target = obj.getClass().getClassLoader().loadClass(className);
        } catch (Throwable t) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    if (f.getType() == target) {
                        f.setAccessible(true);
                        return f.get(obj);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static float sp(Context ctx, int v) {
        return v * ctx.getResources().getDisplayMetrics().scaledDensity;
    }
}
