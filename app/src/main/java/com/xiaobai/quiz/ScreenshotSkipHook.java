package com.xiaobai.quiz;

import android.view.SurfaceControl;
import android.view.WindowManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 职责：让「小白」自己的悬浮岛不出现在截屏里（视觉线路截图取题时不会被气泡挡住）。
 *   做法：hook android.view.ViewRootImpl 的 setView / relayoutWindow / performTraversals，
 *   在方法返回后看这个 ViewRootImpl 的 mWindowAttributes.getTitle() 是不是 "XiaobaiIsland"；
 *   是的话取它当前的 mSurfaceControl，用 SurfaceControl.Transaction.setSkipScreenshot(leash, true) 打开跳过标记。
 *   按 mSurfaceControl 实例做记忆化（WeakHashMap），SurfaceControl 变了才重新设一次。
 * 只 hook 目标进程；模块自己的进程不装。
 */
final class ScreenshotSkipHook {

    private static boolean installed;
    private static final Object LOCK = new Object();
    private static final Map<Object, Object> APPLIED = Collections.synchronizedMap(new WeakHashMap<Object, Object>());

    private ScreenshotSkipHook() {
    }

    static void install(XC_LoadPackage.LoadPackageParam lpparam) {
        synchronized (LOCK) {
            if (installed) {
                return;
            }
            installed = true;
            try {
                Class<?> vri = lpparam.classLoader.loadClass("android.view.ViewRootImpl");
                XC_MethodHook hook = new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            applyIfIsland(param.thisObject);
                        } catch (Throwable t) {
                            HookLog.e("island screenshot skip failed", t);
                        }
                    }
                };
                XposedBridge.hookAllMethods(vri, "setView", hook);
                XposedBridge.hookAllMethods(vri, "relayoutWindow", hook);
                XposedBridge.hookAllMethods(vri, "performTraversals", hook);
                HookLog.i("island screenshot skip hooks installed");
            } catch (Throwable t) {
                HookLog.e("island screenshot skip install failed", t);
            }
        }
    }

    private static void applyIfIsland(Object vri) {
        WindowManager.LayoutParams p = windowParams(vri);
        if (p == null) {
            return;
        }
        CharSequence title = p.getTitle();
        if (title == null || !DynamicIsland.WINDOW_TITLE.equals(title.toString())) {
            return;
        }
        try {
            Object sc = getFieldValue(vri, "mSurfaceControl");
            if (!(sc instanceof SurfaceControl)) {
                return;
            }
            if (!isValid(sc)) {
                APPLIED.remove(vri);
                return;
            }
            if (APPLIED.get(vri) == sc) {
                return;
            }
            if (setSkipScreenshot(sc)) {
                APPLIED.put(vri, sc);
                HookLog.i("island hidden from capture");
            }
        } catch (Throwable ignored) {
        }
    }

    private static WindowManager.LayoutParams windowParams(Object vri) {
        try {
            Object f = getFieldValue(vri, "mWindowAttributes");
            return f instanceof WindowManager.LayoutParams ? (WindowManager.LayoutParams) f : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isValid(Object surfaceControl) {
        try {
            Object r = callNoArg(surfaceControl, "isValid");
            return !(r instanceof Boolean) || ((Boolean) r).booleanValue();
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean setSkipScreenshot(Object surfaceControl) {
        try {
            Class<?> tx = Class.forName("android.view.SurfaceControl$Transaction");
            Constructor<?> ctor = tx.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object transaction = ctor.newInstance();
            Method setSkip = tx.getDeclaredMethod("setSkipScreenshot", SurfaceControl.class, Boolean.TYPE);
            setSkip.setAccessible(true);
            setSkip.invoke(transaction, surfaceControl, Boolean.TRUE);
            Method apply = tx.getDeclaredMethod("apply");
            apply.setAccessible(true);
            apply.invoke(transaction);
            return true;
        } catch (Throwable t) {
            HookLog.e("setSkipScreenshot failed", t);
            return false;
        }
    }

    private static Object getFieldValue(Object obj, String name) throws Exception {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Object callNoArg(Object obj, String name) throws Exception {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m.invoke(obj);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }
}
