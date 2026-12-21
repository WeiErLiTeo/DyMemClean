package com.douplus.lite.util;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 线程池与主线程工具：保存链路全部走后台线程，UI 反馈（Toast）回主线程 */
public final class Th {

    /** 编排线程（保存流程） */
    public static final ExecutorService IO = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "douplus-io");
        t.setDaemon(true);
        return t;
    });

    /** 下载线程（实况照片 = 静帧 + 视频轨并行下载） */
    public static final ExecutorService DOWN = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "douplus-down");
        t.setDaemon(true);
        return t;
    });

    public static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Th() {
    }

    public static void toast(Context context, String msg) {
        final Context app;
        if (context == null) {
            app = null;
        } else {
            Context appCtx = context.getApplicationContext();
            app = appCtx != null ? appCtx : context;
        }
        MAIN.post(() -> {
            try {
                if (app != null) {
                    Toast.makeText(app, msg, Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable ignored) {
            }
        });
    }
}
