package com.xiaobai.quiz;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.view.KeyEvent;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 职责：Xposed 入口（com.xiaobai.quiz.XposedEntry，见 assets/xposed_init）。
 *
 *   - 包名白名单：只处理 Config.DEFAULT_TARGET（学习通），跳过自己 / android / systemui
 *   - 按键 hook：Activity / Dialog 的 dispatchKeyEvent / onKeyDown / onKeyUp
 *       音量+ (keyCode 24) → AutoAnswer.onVolumeUp   （单题触发）
 *       音量- (keyCode 25) → AutoAnswer.onVolumeDown （连续模式开关）
 *     只在 ACTION_DOWN 且 repeatCount==0 时触发，hook 里 setResult(TRUE) 把按键吞掉
 *   - 每个 Activity 实际类都会再挂一次按键 hook（有的页面覆写了 dispatchKeyEvent）
 *   - onResume / onPause（Activity 与 Instrumentation 两条路）维护「前台 Activity」
 *   - 同时装上 ScreenshotSkipHook（让悬浮岛不进截屏）
 */
public class XposedEntry implements IXposedHookLoadPackage {

    private static final Set<Class<?>> KEY_HOOKED_CLASSES =
            Collections.synchronizedSet(new HashSet<Class<?>>());

    private static final int KEY_VOLUME_UP = 24;
    private static final int KEY_VOLUME_DOWN = 25;

    private static boolean installed;
    private static XC_MethodHook keyHook;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }
        String pkg = lpparam.packageName;
        // 包名白名单
        if (ConfigBridge.PACKAGE.equals(pkg) || "android".equals(pkg)
                || "com.android.systemui".equals(pkg) || !Config.DEFAULT_TARGET.equals(pkg)) {
            return;
        }
        ScreenshotSkipHook.install(lpparam);
        // 模型接口可以填 http 地址：目标进程（学习通）targetSdk ≥ 28 时默认拒绝明文 HTTP，这里放行
        hookCleartext();
        if (installed) {
            return;
        }
        installed = true;
        HookLog.i("hook loading package=" + pkg + " sdk=" + Build.VERSION.SDK_INT);
        try {
            keyHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    KeyEvent ev = findKeyEvent(param.args);
                    if (ev == null) {
                        return;
                    }
                    int code = ev.getKeyCode();
                    if (code != KEY_VOLUME_UP && code != KEY_VOLUME_DOWN) {
                        return;
                    }
                    Activity activity = activityOf(param);
                    if (activity == null) {
                        return;
                    }
                    if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
                        if (code == KEY_VOLUME_UP) {
                            AutoAnswer.onVolumeUp(activity);
                        } else {
                            AutoAnswer.onVolumeDown(activity);
                        }
                    }
                    // 吞掉按键：不让学习通自己把音量改了
                    param.setResult(Boolean.TRUE);
                }
            };
            hookKeyClass(Activity.class);
            hookKeyClass(Dialog.class);

            XC_MethodHook resumeHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity activity = activityOf(param);
                    if (activity == null) {
                        return;
                    }
                    // 每个具体 Activity 类都挂一次按键（有的页面覆写了 dispatchKeyEvent）
                    hookKeyClass(activity.getClass());
                    AutoAnswer.onActivityResumed(activity);
                }
            };
            XC_MethodHook pauseHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Activity activity = activityOf(param);
                    if (activity != null) {
                        AutoAnswer.onActivityPaused(activity);
                    }
                }
            };
            XposedBridge.hookAllMethods(Activity.class, "onResume", resumeHook);
            XposedBridge.hookAllMethods(Activity.class, "onPause", pauseHook);
            try {
                XposedBridge.hookAllMethods(Instrumentation.class, "callActivityOnResume", resumeHook);
                XposedBridge.hookAllMethods(Instrumentation.class, "callActivityOnPause", pauseHook);
            } catch (Throwable t) {
                HookLog.e("instrumentation hook failed", t);
            }
        } catch (Throwable t) {
            HookLog.e("hook failed", t);
        }
    }

    private static boolean cleartextHooked;

    /**
     * 放行明文 HTTP：学习通 targetSdk ≥ 28 时 NetworkSecurityPolicy 默认拒绝 cleartext，
     * 而 panel 里可以把模型接口填成 http:// 开头，所以把 isCleartextTrafficPermitted 直接置 true。
     * 装不上也不影响其它 hook。
     */
    private static void hookCleartext() {
        if (cleartextHooked) {
            return;
        }
        try {
            Class<?> c = Class.forName("android.security.NetworkSecurityPolicy");
            XposedBridge.hookAllMethods(c, "isCleartextTrafficPermitted", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(Boolean.TRUE);
                }
            });
            cleartextHooked = true;
        } catch (Throwable t) {
            HookLog.e("cleartext hook failed", t);
        }
    }

    private static void hookKeyClass(Class<?> cls) {
        if (cls == null || keyHook == null || !KEY_HOOKED_CLASSES.add(cls)) {
            return;
        }
        try {
            XposedBridge.hookAllMethods(cls, "dispatchKeyEvent", keyHook);
            XposedBridge.hookAllMethods(cls, "onKeyDown", keyHook);
            XposedBridge.hookAllMethods(cls, "onKeyUp", keyHook);
        } catch (Throwable t) {
            try {
                XposedBridge.log("[Xiaobai] key hook failed for " + cls.getName() + ": " + t);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 从 hook 参数里找出 Activity：thisObject 本身 / args 里的 Activity / ContextWrapper 链 / Dialog 的 context。 */
    private static Activity activityOf(XC_MethodHook.MethodHookParam param) {
        if (param.thisObject instanceof Activity) {
            return (Activity) param.thisObject;
        }
        if (param.args != null) {
            for (Object o : param.args) {
                if (o instanceof Activity) {
                    return (Activity) o;
                }
            }
        }
        Context ctx = null;
        if (param.thisObject instanceof Context) {
            ctx = (Context) param.thisObject;
        } else if (param.thisObject instanceof Dialog) {
            ctx = ((Dialog) param.thisObject).getContext();
        }
        while (ctx != null) {
            if (ctx instanceof Activity) {
                return (Activity) ctx;
            }
            if (!(ctx instanceof ContextWrapper)) {
                break;
            }
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    private static KeyEvent findKeyEvent(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object o : args) {
            if (o instanceof KeyEvent) {
                return (KeyEvent) o;
            }
        }
        return null;
    }
}
