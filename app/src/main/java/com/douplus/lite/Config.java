package com.douplus.lite;

import android.content.Context;
import android.content.SharedPreferences;

import com.douplus.lite.util.XLog;
import com.dyclean.searchmid.hook.HostRuntime;

/**
 * 模块配置：桥接 {@link HostRuntime} 的 {@code ModuleConfig} 实现双向同步。
 *
 * - LSPosed 环境：通过 {@code HostRuntime} 经 {@code BridgeContentProvider} 与本体 App 双向同步；
 * - LSPatch / FPA 便携环境（Provider 不可达）：自动降级读写宿主私有 SP，保证双环境 100% 可用。
 */
public final class Config {

    private static SharedPreferences legacyFallbackSp;

    private Config() {
    }

    public static void init(Context hostContext) {
        if (hostContext == null) {
            return;
        }
        try {
            Context appCtx = hostContext.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : hostContext;
            legacyFallbackSp = ctx.getSharedPreferences("douplus_lite", Context.MODE_PRIVATE);
            if (HostRuntime.INSTANCE.getAppContext() == null) {
                HostRuntime.INSTANCE.init(ctx, ctx.getPackageName());
            }
        } catch (Throwable t) {
            XLog.e("Config.init failed, use HostRuntime defaults", t);
        }
    }

    /** 评论区实况保存功能总开关 */
    public static boolean master() {
        try {
            HostRuntime.INSTANCE.syncConfigFromProvider(false);
            return HostRuntime.isCommentSaveEnabled();
        } catch (Throwable t) {
            return boolFallback("master", true);
        }
    }

    public static void master(boolean v) {
        encodeFallback("master", v);
        try {
            HostRuntime.setCommentSaveEnabled(v);
        } catch (Throwable t) {
            XLog.e("master write failed", t);
        }
    }

    /** 是否显示「实况」快捷按钮 */
    public static boolean showLive() {
        try {
            return HostRuntime.isCommentShowLiveBtn();
        } catch (Throwable t) {
            return boolFallback("showLive", true);
        }
    }

    public static void showLive(boolean v) {
        encodeFallback("showLive", v);
        try {
            HostRuntime.setCommentShowLiveBtn(v);
        } catch (Throwable t) {
            XLog.e("showLive write failed", t);
        }
    }

    /** 是否显示「视频」快捷按钮 */
    public static boolean showVideo() {
        try {
            return HostRuntime.isCommentShowVideoBtn();
        } catch (Throwable t) {
            return boolFallback("showVideo", true);
        }
    }

    public static void showVideo(boolean v) {
        encodeFallback("showVideo", v);
        try {
            HostRuntime.setCommentShowVideoBtn(v);
        } catch (Throwable t) {
            XLog.e("showVideo write failed", t);
        }
    }

    /** 保存行图标大小（dp）；0 = 自动（量取原生图标尺寸） */
    public static int iconSizeDp() {
        try {
            int v = HostRuntime.getCommentIconSizeDp();
            return (v >= 0 && v <= 50) ? v : 0;
        } catch (Throwable t) {
            int v = intFallback("iconSizeDp", 0);
            return (v >= 0 && v <= 50) ? v : 0;
        }
    }

    public static void iconSizeDp(int v) {
        int clamped = Math.max(0, Math.min(50, v));
        encodeFallback("iconSizeDp", clamped);
        try {
            HostRuntime.setCommentIconSizeDp(clamped);
        } catch (Throwable t) {
            XLog.e("iconSizeDp write failed", t);
        }
    }

    /** 保存行图标水平位置微调（dp）：正=右移 负=左移；范围 -30~30 */
    public static int iconOffsetDp() {
        try {
            int v = HostRuntime.getCommentIconOffsetDp();
            return (v >= -30 && v <= 30) ? v : 0;
        } catch (Throwable t) {
            int v = intFallback("iconOffsetDp", 0);
            return (v >= -30 && v <= 30) ? v : 0;
        }
    }

    public static void iconOffsetDp(int v) {
        int clamped = Math.max(-30, Math.min(30, v));
        encodeFallback("iconOffsetDp", clamped);
        try {
            HostRuntime.setCommentIconOffsetDp(clamped);
        } catch (Throwable t) {
            XLog.e("iconOffsetDp write failed", t);
        }
    }

    /**
     * 最近一次注入量取的图标规格调试信息（内存字段 + 同步推送至 HostRuntime 快照）。
     */
    public static volatile String iconDebugInfo = "";

    public static void updateIconDebugInfo(String info) {
        String safe = info == null ? "" : info;
        iconDebugInfo = safe;
        try {
            HostRuntime.updateCommentIconDebugInfo(safe);
        } catch (Throwable ignored) {
        }
    }

    private static int intFallback(String key, int def) {
        SharedPreferences s = legacyFallbackSp;
        try {
            return s != null ? s.getInt(key, def) : def;
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean boolFallback(String key, boolean def) {
        SharedPreferences s = legacyFallbackSp;
        try {
            return s != null ? s.getBoolean(key, def) : def;
        } catch (Throwable t) {
            return def;
        }
    }

    private static void encodeFallback(String key, boolean v) {
        SharedPreferences s = legacyFallbackSp;
        try {
            if (s != null) {
                s.edit().putBoolean(key, v).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void encodeFallback(String key, int v) {
        SharedPreferences s = legacyFallbackSp;
        try {
            if (s != null) {
                s.edit().putInt(key, v).apply();
            }
        } catch (Throwable ignored) {
        }
    }
}
