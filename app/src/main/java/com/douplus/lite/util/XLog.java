package com.douplus.lite.util;

import android.util.Log;

import com.dyclean.searchmid.hook.HostRuntime;
import com.dyclean.searchmid.model.LogLevel;

import de.robv.android.xposed.XposedBridge;

/**
 * 统一日志：桥接 {@link HostRuntime}，同时兼容 XposedBridge.log 与 logcat。
 */
public final class XLog {

    private static final String TAG = "DouPlusLite";

    private XLog() {
    }

    public static void i(String msg) {
        if (msg == null) {
            return;
        }
        try {
            HostRuntime.INSTANCE.log(LogLevel.INFO, "COMMENT", msg, "");
        } catch (Throwable ignored) {
        }
    }

    public static void e(String msg, Throwable t) {
        String out = "[" + TAG + "][E] " + msg
                + (t == null ? "" : "\n" + Log.getStackTraceString(t));
        try {
            XposedBridge.log(out);
        } catch (Throwable ignored) {
        }
        Log.e(TAG, msg, t);
        try {
            HostRuntime.INSTANCE.recordError("COMMENT", msg == null ? "评论实况异常" : msg, t);
        } catch (Throwable ignored) {
        }
    }
}
