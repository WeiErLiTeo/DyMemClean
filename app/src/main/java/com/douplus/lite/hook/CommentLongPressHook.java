package com.douplus.lite.hook;

import android.app.Dialog;
import android.os.Bundle;

import com.douplus.lite.Config;
import com.douplus.lite.ui.SavePanel;
import com.douplus.lite.util.XLog;
import com.dyclean.searchmid.hook.HostRuntime;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 评论区长按菜单钩子：
 *
 * 目标类：com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment
 * 目标方法：onCreateDialog(android.os.Bundle): android.app.Dialog
 * 钩子类型：AFTER——原生 Dialog 构造完成后给它挂自定义 OnShowListener，
 * 等 Dialog 弹出时再把模块的保存面板塞进原生菜单容器顶部。
 */
public final class CommentLongPressHook {

    public static final String FRAGMENT =
            "com.ss.android.ugc.aweme.comment.ui.longpress.CommentLongPressDialogFragment";

    private CommentLongPressHook() {
    }

    public static void hook(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(FRAGMENT, cl, "onCreateDialog", Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                HostRuntime.INSTANCE.syncConfigFromProvider(false);
                                if (!Config.master()) {
                                    return;
                                }
                                Dialog dialog = (Dialog) param.getResult();
                                if (dialog == null) {
                                    return;
                                }
                                final Object fragment = param.thisObject;
                                dialog.setOnShowListener(di -> SavePanel.inject(fragment, dialog));
                            } catch (Throwable t) {
                                XLog.e("onCreateDialog after hook error", t);
                            }
                        }
                    });
            XLog.i("CommentLongPressDialogFragment.onCreateDialog 已挂载");
        } catch (Throwable t) {
            XLog.e("hook CommentLongPressDialogFragment failed", t);
        }
    }
}
