package com.xiaobai.quiz;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewManager;
import android.view.ViewParent;
import android.view.WindowManager;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * 职责：悬浮岛（状态气泡）。
 *   - 挂载方式：直接往被注入的 Activity 自己的 WindowManager 上 addView
 *       LayoutParams(w, h, type=1000 TYPE_APPLICATION_PANEL, flags=808, format=-3)
 *       flags 808 = NOT_FOCUSABLE(8) | NOT_TOUCH_MODAL(32) | LAYOUT_NO_LIMITS(512) | LAYOUT_IN_SCREEN(256)
 *       必须 setTitle("XiaobaiIsland") —— ScreenshotSkipHook 靠这个标题认出自家窗口，把它排除在截屏之外
 *       必须把 lp.token 设成宿主 Activity 的 decorView 窗口 token（APPLICATION_PANEL 需要 token，否则 BadTokenException）
 *     => 不需要 SYSTEM_ALERT_WINDOW，不需要无障碍
 *   - 交互：按住拖动改 x/y；轻点展开 / 收起（展开态显示完整文本）
 *   - 文本：show() 自动隐藏；showPersistent() 常驻直到 endPersistent()
 *   - 开关：show / showPersistent / rebind / setIdleText / render / attach 全部先复查 enabled；
 *           setEnabled(false) 会清 persistent、撤 HIDE_TASK、主线程同步移除视图（失败重试 3 次兜底）
 *   - 线程：所有视图操作都收敛到主线程（postMain），后台线程调用也不会碰 View
 */
final class DynamicIsland {

    /** 窗口标题，ScreenshotSkipHook 的识别标记，改名要两边一起改。 */
    static final String WINDOW_TITLE = "XiaobaiIsland";
    /** TYPE_APPLICATION_PANEL。 */
    static final int WINDOW_TYPE = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL;
    /** FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_NO_LIMITS | FLAG_LAYOUT_IN_SCREEN。 */
    static final int WINDOW_FLAGS = 808;
    /** PixelFormat.TRANSLUCENT = -3。 */
    static final int WINDOW_FORMAT = -3;

    /** 收起态宽度（dp）。 */
    static final int COLLAPSED_WIDTH_DP = 168;
    /** 展开态宽度（dp）。 */
    static final int EXPANDED_WIDTH_DP = 280;
    /** 收起态高度（dp）。 */
    static final int HEIGHT_DP = 40;
    /** 收起态最多显示的字数。 */
    static final int COLLAPSED_CHARS = 16;
    /** show() 的自动隐藏时间（毫秒）。 */
    static final long AUTO_HIDE_MS = 3500L;
    /** 超过这个位移算拖动而不是点击（dp）。 */
    static final int DRAG_SLOP_DP = 6;
    /** 移除视图失败后的重试间隔（毫秒）。 */
    static final long DETACH_RETRY_MS = 60L;
    /** 移除视图最多重试次数。 */
    static final int DETACH_RETRY_MAX = 3;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static WeakReference<Activity> host = new WeakReference<Activity>(null);
    private static WindowManager wm;
    private static TextView label;
    private static WindowManager.LayoutParams lp;
    private static volatile String fullText = "";
    private static volatile boolean expanded;
    private static volatile boolean persistent;
    /** 开关：volatile，看门狗线程改、主线程视图路径读。 */
    private static volatile boolean enabled = true;
    private static int xPos;
    private static int yPos;
    private static boolean hasPos;

    private static final Runnable HIDE_TASK = new Runnable() {
        public void run() {
            if (!persistent) {
                detach();
            }
        }
    };

    private DynamicIsland() {
    }

    // ==================== 开关 ====================

    /**
     * 开关。false 时：清 persistent、撤掉 HIDE_TASK、主线程同步移除视图，并把 label/wm 置空。
     * true 时：只恢复允许显示；下一次 show/showPersistent/resume 触发才会挂出来（hasPos 保留）。
     */
    static void setEnabled(final boolean on) {
        enabled = on;
        if (!on) {
            persistent = false;
            MAIN.removeCallbacks(HIDE_TASK);
            postMain(new Runnable() {
                public void run() {
                    detach();
                }
            });
        }
    }

    static boolean isEnabled() {
        return enabled;
    }

    /** 当前是否真的挂在窗口上（看门狗判断用）。 */
    static boolean isMounted() {
        return label != null || wm != null;
    }

    // ==================== 显示 ====================

    /** 显示一条消息，AUTO_HIDE_MS 后自动收起。返回是否接受显示。 */
    static boolean show(final Activity activity, final String text) {
        if (!enabled || text == null) {
            return false;
        }
        postMain(new Runnable() {
            public void run() {
                if (!enabled) {
                    return;
                }
                if (!attach(activity)) {
                    return;
                }
                fullText = text;
                expanded = false;
                persistent = false;
                render(activity);
                MAIN.removeCallbacks(HIDE_TASK);
                MAIN.postDelayed(HIDE_TASK, AUTO_HIDE_MS);
            }
        });
        return true;
    }

    /** 常驻显示（识别中 / 请求中）。 */
    static void showPersistent(final Activity activity, final String text) {
        if (!enabled || text == null) {
            return;
        }
        postMain(new Runnable() {
            public void run() {
                if (!enabled) {
                    return;
                }
                if (!attach(activity)) {
                    return;
                }
                fullText = text;
                persistent = true;
                render(activity);
                MAIN.removeCallbacks(HIDE_TASK);
            }
        });
    }

    static void endPersistent() {
        persistent = false;
        MAIN.removeCallbacks(HIDE_TASK);
        postMain(new Runnable() {
            public void run() {
                detach();
            }
        });
    }

    /** 空闲态：如果岛正挂在当前 Activity 上，就把文案换成「待命」。disabled 时不动。 */
    static void setIdleText(final Activity activity, final String text) {
        if (!enabled) {
            return;
        }
        postMain(new Runnable() {
            public void run() {
                if (!enabled) {
                    return;
                }
                Activity cur = host == null ? null : host.get();
                if (cur != null && cur == activity && label != null) {
                    fullText = text;
                    render(activity);
                }
            }
        });
    }

    /** 重新挂到新的 Activity（Activity 切换、原 Activity 销毁时调用）。 */
    static void rebind(final Activity activity) {
        if (!enabled || activity == null) {
            return;
        }
        postMain(new Runnable() {
            public void run() {
                if (!enabled) {
                    // 同步阶段要么已经关了，要么排队的这次 rebind 不该再挂
                    detach();
                    return;
                }
                detach();
                if (enabled) {
                    attach(activity);
                }
            }
        });
    }

    // ==================== 视图 ====================

    private static void postMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            MAIN.post(r);
        }
    }

    private static boolean attach(Activity activity) {
        if (!enabled || activity == null || activity.getWindow() == null) {
            return false;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) {
            // 视图只能在主线程挂；调用方都走 postMain，这里兜底
            return false;
        }
        Activity cur = host == null ? null : host.get();
        if (label != null && cur == activity && wm != null) {
            return true;
        }
        detach();
        try {
            wm = (WindowManager) activity.getSystemService("window");
            if (wm == null) {
                return false;
            }
            label = new TextView(activity);
            label.setTextColor(Color.WHITE);
            label.setGravity(Gravity.CENTER_VERTICAL);
            label.setSingleLine(false);
            label.setMaxLines(3);
            label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            label.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(dp(activity, HEIGHT_DP / 2));
            bg.setColor(0xCC14161A);
            bg.setStroke(dp(activity, 1), 0x55FFFFFF);
            label.setBackground(bg);
            label.setOnTouchListener(new DragTouch(activity));
            int w = dp(activity, COLLAPSED_WIDTH_DP);
            int h = dp(activity, HEIGHT_DP);
            lp = new WindowManager.LayoutParams(w, h, WINDOW_TYPE, WINDOW_FLAGS, WINDOW_FORMAT);
            lp.setTitle(WINDOW_TITLE);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.token = activity.getWindow().getDecorView().getWindowToken();
            if (!hasPos) {
                xPos = Math.max(0, activity.getResources().getDisplayMetrics().widthPixels - w - dp(activity, 12));
                yPos = dp(activity, 96);
                hasPos = true;
            }
            lp.x = xPos;
            lp.y = yPos;
            label.setText(fullText);
            wm.addView(label, lp);
            host = new WeakReference<Activity>(activity);
            return true;
        } catch (Throwable t) {
            HookLog.e("island attach failed", t);
            final TextView failedLabel = label;
            final WindowManager failedWm = wm;
            label = null;
            wm = null;
            lp = null;
            host = new WeakReference<Activity>(null);
            if (failedLabel != null) {
                removeFromWindow(failedLabel, failedWm, 0);
            }
            return false;
        }
    }

    /** 主线程移除；removeViewImmediate 失败 → removeView → 从 parent 摘 → 定时重试（最多 3 次）。 */
    private static void detach() {
        persistent = false;
        MAIN.removeCallbacks(HIDE_TASK);
        final TextView v = label;
        final WindowManager w = wm;
        label = null;
        wm = null;
        lp = null;
        host = new WeakReference<Activity>(null);
        if (v != null) {
            removeFromWindow(v, w, 0);
        }
    }

    private static void removeFromWindow(final TextView v, final WindowManager w, final int attempt) {
        if (v == null) {
            return;
        }
        boolean attached = v.getParent() != null || v.isAttachedToWindow();
        if (!attached) {
            return;
        }
        boolean ok = false;
        if (w != null) {
            try {
                w.removeViewImmediate(v);
                ok = true;
            } catch (Throwable t) {
                try {
                    w.removeView(v);
                    ok = true;
                } catch (Throwable ignored) {
                }
            }
        }
        if (!ok) {
            ViewParent p = v.getParent();
            if (p instanceof ViewManager) {
                try {
                    ((ViewManager) p).removeView(v);
                    ok = true;
                } catch (Throwable ignored) {
                }
            }
        }
        if (v.getParent() != null && attempt < DETACH_RETRY_MAX) {
            MAIN.postDelayed(new Runnable() {
                public void run() {
                    removeFromWindow(v, w, attempt + 1);
                }
            }, DETACH_RETRY_MS);
        }
    }

    /** 把 fullText 按展开 / 收起状态画到气泡上。 */
    private static void render(Activity activity) {
        if (!enabled) {
            return;
        }
        if (label == null || lp == null || activity == null) {
            return;
        }
        try {
            String shown = fullText == null ? "" : fullText;
            if (!expanded && shown.length() > COLLAPSED_CHARS) {
                shown = shown.substring(0, COLLAPSED_CHARS) + "…";
            }
            label.setText(shown);
            lp.width = dp(activity, expanded ? EXPANDED_WIDTH_DP : COLLAPSED_WIDTH_DP);
            lp.height = dp(activity, HEIGHT_DP);
            if (wm != null) {
                wm.updateViewLayout(label, lp);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int dp(Activity activity, int v) {
        float d = activity == null ? 3f : activity.getResources().getDisplayMetrics().density;
        return (int) (v * d + 0.5f);
    }

    /** 拖动 + 点击展开/收起。 */
    private static final class DragTouch implements View.OnTouchListener {
        private final WeakReference<Activity> act;
        private float downX;
        private float downY;
        private int startX;
        private int startY;
        private boolean moved;

        DragTouch(Activity activity) {
            this.act = new WeakReference<Activity>(activity);
        }

        public boolean onTouch(View v, MotionEvent event) {
            Activity a = act.get();
            if (!enabled || a == null || lp == null || wm == null || label == null) {
                return false;
            }
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    downX = event.getRawX();
                    downY = event.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    moved = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    if (!moved && (Math.abs(dx) > dp(a, DRAG_SLOP_DP) || Math.abs(dy) > dp(a, DRAG_SLOP_DP))) {
                        moved = true;
                    }
                    if (moved) {
                        lp.x = startX + (int) dx;
                        lp.y = startY + (int) dy;
                        xPos = lp.x;
                        yPos = lp.y;
                        try {
                            wm.updateViewLayout(label, lp);
                        } catch (Throwable ignored) {
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!moved) {
                        toggle(a);
                    }
                    return true;
                default:
                    return false;
            }
        }

        private void toggle(Activity a) {
            if (!enabled) {
                return;
            }
            expanded = !expanded;
            render(a);
            MAIN.removeCallbacks(HIDE_TASK);
            if (!persistent) {
                MAIN.postDelayed(HIDE_TASK, AUTO_HIDE_MS + 2000L);
            }
        }
    }

    /** 从目标进程直接拉起模块面板（悬浮岛长按/双击时用，普通点击已用于展开）。 */
    static void openPanel(Activity activity) {
        try {
            Intent it = activity.getPackageManager().getLaunchIntentForPackage(ConfigBridge.PACKAGE);
            if (it == null) {
                it = new Intent();
                it.setClassName(ConfigBridge.PACKAGE, ConfigBridge.PACKAGE + ".MainActivity");
            }
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(it);
        } catch (Throwable t) {
            HookLog.e("open panel failed", t);
        }
    }

    static ViewGroup.LayoutParams currentParams() {
        return lp;
    }
}
