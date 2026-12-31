package com.xiaobai.quiz;

import android.util.Log;

import de.robv.android.xposed.XposedBridge;

/**
 * 职责：目标进程（学习通）侧的日志。
 *   同时打 logcat 与 Xposed 日志；XposedBridge 在模块自己的进程里不存在，
 *   所以每处调用都包 try/catch，绝不因为日志把流程打断。
 */
final class HookLog {

    static final String TAG = "XiaobaiHook";

    private HookLog() {
    }

    static void i(String msg) {
        if (msg == null) {
            return;
        }
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
        try {
            XposedBridge.log("[Xiaobai] " + msg);
        } catch (Throwable ignored) {
        }
    }

    static void e(String msg, Throwable t) {
        String s = msg == null ? "" : msg;
        if (t != null) {
            s = s + ": " + t;
        }
        try {
            Log.e(TAG, s);
        } catch (Throwable ignored) {
        }
        try {
            XposedBridge.log("[Xiaobai] " + s);
        } catch (Throwable ignored) {
        }
    }
}
