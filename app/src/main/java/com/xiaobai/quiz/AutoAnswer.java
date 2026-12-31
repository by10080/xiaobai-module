package com.xiaobai.quiz;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 职责：答题主流程与状态机（在目标进程里跑）。
 *
 *   onVolumeUp  ── 单题触发： 连续模式会被关掉 → trigger(activity, false)
 *   onVolumeDown── 连续模式开关：setContinuous(!continuous)
 *   trigger → requestConfig（镜像 → Service → Broadcast）
 *           → extractQuestions（WebView 的 EXTRACT_JS；失败掉原生控件兜底）
 *           → chooseQuestion（挑一道未作答 / 未复查的题）
 *           → 组 prompt（选择 / 填空 / 简答 / 视觉）
 *           → ApiClient.askWithFallback（主 → 备用 → DeepSeek）
 *           → applyAnswer（选择题点击三路径 / 填空题 FILL_JS / 原生 setText）
 *           → finishAnswer（落记录 + afterConfirmedAnswer）
 *           → autoNext 时 NEXT_JS 找「下一题」并点
 *
 * 所有可调数字都是本类顶部的具名常量（README 有对照表）。
 */
public final class AutoAnswer {

    // ==================== 可调常量（改这里即可） ====================

    /** 找 WebView 的控件树深度上限。 */
    public static final int MAX_WEBVIEW_DEPTH = 40;
    /** 音量+ 单题触发的防抖（毫秒）。 */
    public static final long DEBOUNCE_SINGLE_MS = 350L;
    /** 音量- 连续模式切换的防抖（毫秒）。 */
    public static final long DEBOUNCE_TOGGLE_MS = 350L;
    /** busy 时按音量+ 的重试间隔（毫秒）。 */
    public static final long SINGLE_RETRY_DELAY_MS = 500L;
    /** busy 时单题触发最多重试几次。 */
    public static final int SINGLE_RETRY_MAX = 6;
    /** MotionEvent DOWN → UP 的间隔（毫秒）。 */
    public static final int TAP_GAP_MS = 70;
    /** 连续模式的轮询节拍（毫秒）。 */
    public static final long CONTINUOUS_TICK_MS = 1000L;
    /** 连续模式被锁 / busy 时的重排间隔（毫秒）。 */
    public static final long CONTINUOUS_RETRY_MS = 400L;
    /** 连续模式「检查完一页」后等多久再点下一题（毫秒）。 */
    public static final long AUTO_NEXT_DELAY_MS = 1000L;
    /** 点完下一题后的锁定时间（毫秒），防止连点翻页。 */
    public static final long NEXT_LOCK_MS = 2000L;
    /** 点完下一题后暂停连续采集（毫秒），等页面切换。 */
    public static final long NEXT_PAUSE_MS = 1000L;
    /** 点完下一题后的宽限期（毫秒）。 */
    public static final long NEXT_GRACE_MS = 8000L;
    /** 等 NEXT_JS 回调的总超时（毫秒）。 */
    public static final long NEXT_FIND_TIMEOUT_MS = 6000L;
    /** 等 EXTRACT_JS 回调的总超时（毫秒）。 */
    public static final long EXTRACT_TIMEOUT_MS = 4000L;
    /** 拿到题后先等一下再请求模型（毫秒），让页面稳定。 */
    public static final long API_SETTLE_DELAY_MS = 1000L;
    /** 本地题库命中后，落答案前的短暂等待（毫秒），让页面稳定。 */
    public static final long BANK_APPLY_DELAY_MS = 200L;
    /** 等配置服务 / 配置广播的超时（毫秒）。 */
    public static final long CONFIG_WAIT_MS = 3500L;
    /** 两个相邻选项点击之间的间隔（毫秒）。 */
    public static final long CLICK_STEP_DELAY_MS = 120L;
    /** 视觉线路的读超时下限（秒）。 */
    public static final int VISION_MIN_TIMEOUT_SEC = 60;
    /** 上报「hook 已生效」的最小间隔（毫秒）。 */
    public static final long ACTIVATION_REPORT_INTERVAL_MS = 5000L;
    /** 悬浮岛看门狗轮询间隔（毫秒）：关掉「显示灵动岛」后 ≤ 这个间隔岛就会被移除。 */
    public static final long ISLAND_WATCH_MS = 1500L;
    /** 镜像读不到时，走 Service / Broadcast 通道的最小重试间隔（毫秒），避免每 1.5s 起一次 bind。 */
    public static final long ISLAND_CHANNEL_RETRY_MS = 5000L;

    // ==================== 内置提示词 ====================

    /** 填空题系统提示词（覆盖面板里那份通用提示词）。 */
    public static final String FILL_SYSTEM_PROMPT =
            "你是填空答题助手。只输出每个空的答案本身，多个空按顺序每行输出一个，不要编号、不要解释。";
    /** 简答题系统提示词。 */
    public static final String ESSAY_SYSTEM_PROMPT =
            "你是简答/论述题答题助手。直接给出可直接抄写的答案正文，分点用「1.」开头，不要复述题目。";
    /** 视觉线路系统提示词。 */
    public static final String VISION_SYSTEM_PROMPT =
            "你是答题助手。图片是屏幕上的题目，请仔细识别题干与选项，直接给出正确答案。"
            + "选择题输出选项字母（多选连写，如 ABD）；填空只输出答案；简答输出答案正文。不要输出解析。";

    // ==================== 运行状态 ====================

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService NET = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xiaobai-net");
            t.setDaemon(true);
            return t;
        }
    });
    /** 题库写入池：provider insert 会拉起模块 App 的进程，单独一个线程，绝不占答题主线程。 */
    private static final ExecutorService BANK_WRITE = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xiaobai-bank-write");
            t.setDaemon(true);
            return t;
        }
    });

    /** 悬浮岛看门狗：单线程定时读最新配置。 */
    private static final ScheduledExecutorService ISLAND_WATCH = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xiaobai-island-watch");
            t.setDaemon(true);
            return t;
        }
    });
    private static volatile boolean islandWatchStarted;
    private static volatile long lastIslandChannelTryMs;

    /** 已作答过的题（内容指纹），避免连续模式下重复请求。 */
    private static final Set<String> ANSWERED = new HashSet<String>();
    /** 连续模式本轮已复查的题（内容指纹）。 */
    private static final Set<String> RECHECKED = new HashSet<String>();
    /** 解析失败 / 答案为空被跳过的题（内容指纹）：不重复请求、不乱点、不计已答。 */
    private static final Set<String> SKIPPED = new HashSet<String>();
    /** 最近一次选中的题（内容指纹），只用于日志与同屏去重。 */
    private static String LAST_CHOSEN = "";
    /** 多次采样取多数的上限（n=1 即只问一次，默认就是 1）。 */
    public static final int ANSWER_SAMPLES_MAX = 5;
    /** evaluateJavascript 反射方法缓存。 */
    private static final Map<Class<?>, Method> EVAL_METHODS = new HashMap<Class<?>, Method>();

    private static final Pattern LEADING_LETTERS = Pattern.compile("^([A-H](?:[\\s,，、/；;]*[A-H])*)");
    private static final Pattern SINGLE_LETTER = Pattern.compile("(?<![A-Z])[A-H](?![A-Z])");

    private static WeakReference<Activity> currentActivity = new WeakReference<Activity>(null);
    private static Context appContext;
    private static volatile boolean continuous;
    private static volatile boolean busy;
    private static volatile boolean autoNextEnabled;
    private static volatile boolean islandEnabled = true;
    private static volatile boolean visionEnabled = true;
    private static volatile int continuousIntervalMs = 2200;
    private static long lastSingleAt;
    private static long lastToggleAt;
    private static long lastTriggerAt;
    private static long lastActivationReportAt;
    private static long nextLockUntil;
    private static long pauseUntil;
    private static long graceUntil;
    private static int singleRetryCount;
    private static boolean pendingSingleTrigger;
    private static boolean autoNextScheduled;
    private static Runnable autoNextRunnable;
    private static final List<View> LAST_WEBVIEWS = new ArrayList<View>();

    /** 回调：拿到配置（error != null 表示失败）。 */
    interface ConfigCallback {
        void onResult(Config config, String error);
    }

    /** 回调：拿到题目列表。 */
    interface ExtractCallback {
        void onResult(List<Question> questions, String error);
    }

    /** 回调：JS evaluateJavascript 的返回值（已解码一层）。 */
    interface JsCallback {
        void onResult(String value);
    }

    /** 回调：某个动作是否成功。 */
    interface ActionCallback {
        void onResult(boolean ok, String detail);
    }

    private AutoAnswer() {
    }

    // ==================== 生命周期 / 入口 ====================

    public static void onActivityResumed(Activity activity) {
        if (activity == null) {
            return;
        }
        currentActivity = new WeakReference<Activity>(activity);
        try {
            appContext = activity.getApplicationContext();
        } catch (Throwable ignored) {
        }
        // 同步读一次镜像（Settings.Global.getString 一次 binder 调用），
        // 先把最新的 showIsland 应用掉，避免 rebind 拿着旧的 enabled=true 把岛挂出来
        Config fresh = ConfigMirror.read(activity);
        if (fresh != null) {
            applyRuntimeConfig(fresh);
        }
        DynamicIsland.rebind(activity);
        reportActivation(activity);
        prefetchConfig(activity);
        startIslandWatch(activity);
    }

    public static void onActivityPaused(Activity activity) {
        // 暂停时只清掉「当前页」，连续模式会在下一个 Activity resume 后继续
        Activity cur = currentActivity.get();
        if (cur != null && cur == activity) {
            DynamicIsland.endPersistent();
        }
    }

    private static void reportActivation(final Activity activity) {
        long now = SystemClock.uptimeMillis();
        if (now - lastActivationReportAt < ACTIVATION_REPORT_INTERVAL_MS) {
            return;
        }
        lastActivationReportAt = now;
        try {
            Intent it = new Intent(ConfigBridge.ACTION_HOOK_ACTIVE);
            it.setPackage(ConfigBridge.PACKAGE);
            it.setComponent(new ComponentName(ConfigBridge.PACKAGE, ConfigBridge.RECEIVER));
            it.putExtra(ConfigBridge.EXTRA_TOKEN, ConfigBridge.token(activity));
            activity.sendBroadcast(it);
        } catch (Throwable ignored) {
        }
    }

    private static void prefetchConfig(final Activity activity) {
        NET.execute(new Runnable() {
            public void run() {
                Config c = ConfigMirror.read(activity);
                if (c != null) {
                    applyRuntimeConfig(c);
                }
                // 预热 bridge token：目标进程首次可能要走一次 su（很慢），放后台线程做，之后命中缓存
                ConfigBridge.token(activity);
            }
        });
    }

    /**
     * 悬浮岛看门狗：只起一次，每 ISLAND_WATCH_MS 在后台线程读一次最新配置。
     *   镜像（Settings.Global）优先；读不到时按 ISLAND_CHANNEL_RETRY_MS 节流走 Service → Broadcast；
     *   两条都拿不到就保持现有状态（不误关）。拿到 showIsland == false 立刻让岛消失。
     */
    private static void startIslandWatch(final Activity activity) {
        if (activity == null || islandWatchStarted) {
            return;
        }
        islandWatchStarted = true;
        try {
            ISLAND_WATCH.scheduleWithFixedDelay(new Runnable() {
                public void run() {
                    try {
                        islandWatchTick();
                    } catch (Throwable t) {
                        HookLog.e("island watch tick failed", t);
                    }
                }
            }, ISLAND_WATCH_MS, ISLAND_WATCH_MS, TimeUnit.MILLISECONDS);
            HookLog.i("island watchdog started, interval=" + ISLAND_WATCH_MS + "ms");
        } catch (Throwable t) {
            islandWatchStarted = false;
            HookLog.e("island watchdog start failed", t);
        }
    }

    private static void islandWatchTick() {
        final Activity activity = currentActivity == null ? null : currentActivity.get();
        if (activity == null) {
            return;
        }
        Config c = ConfigMirror.read(activity);
        if (c != null) {
            applyRuntimeConfig(c);
            return;
        }
        // 镜像不可用（无 root / 还没写进去）→ 节流走 Service / Broadcast
        long now = SystemClock.uptimeMillis();
        if (now - lastIslandChannelTryMs < ISLAND_CHANNEL_RETRY_MS) {
            return;
        }
        lastIslandChannelTryMs = now;
        ConfigBridge.invalidateTokenCache();
        requestConfigViaService(activity, new ConfigCallback() {
            public void onResult(final Config fromService, String serviceError) {
                if (fromService != null) {
                    applyRuntimeConfig(fromService);
                    return;
                }
                requestConfigViaBroadcast(activity, new ConfigCallback() {
                    public void onResult(Config fromBroadcast, String broadcastError) {
                        if (fromBroadcast == null) {
                            // 两条通道都拿不到 → 保持现有状态
                            return;
                        }
                        applyRuntimeConfig(fromBroadcast);
                    }
                });
            }
        });
    }

    private static void applyRuntimeConfig(Config c) {
        if (c == null) {
            return;
        }
        final boolean show = c.showIsland;
        autoNextEnabled = c.autoNext;
        visionEnabled = c.visionEnabled;
        continuousIntervalMs = c.continuousIntervalMs;
        if (islandEnabled != show) {
            islandEnabled = show;
            DynamicIsland.setEnabled(show);
        } else if (!show) {
            // 已经是关：再强制一次，兜住「兜底路径又挂上」的情况
            DynamicIsland.setEnabled(false);
        }
    }

    public static boolean isContinuous() {
        return continuous;
    }

    public static void updateIslandIdle(Activity activity) {
        if (activity == null) {
            return;
        }
        DynamicIsland.setIdleText(activity, "小白：待命");
    }

    // ==================== 按键 ====================

    public static void onVolumeUp(final Activity activity) {
        if (activity == null) {
            return;
        }
        markForeground(activity);
        long now = System.currentTimeMillis();
        if (now - lastSingleAt < DEBOUNCE_SINGLE_MS) {
            return;
        }
        lastSingleAt = now;
        if (continuous) {
            setContinuous(false, true);
        }
        nextLockUntil = 0L;
        pauseUntil = 0L;
        graceUntil = 0L;
        autoNextScheduled = false;
        if (autoNextRunnable != null) {
            MAIN.removeCallbacks(autoNextRunnable);
            autoNextRunnable = null;
        }
        if (busy) {
            pendingSingleTrigger = true;
            singleRetryCount = 0;
            MAIN.removeCallbacks(SINGLE_RETRY);
            MAIN.postDelayed(SINGLE_RETRY, SINGLE_RETRY_DELAY_MS);
            return;
        }
        pendingSingleTrigger = false;
        trigger(activity, false);
    }

    public static void onVolumeDown(Activity activity) {
        if (activity == null) {
            return;
        }
        markForeground(activity);
        long now = System.currentTimeMillis();
        if (now - lastToggleAt < DEBOUNCE_TOGGLE_MS) {
            return;
        }
        lastToggleAt = now;
        setContinuous(!continuous, false);
    }

    private static void markForeground(Activity activity) {
        currentActivity = new WeakReference<Activity>(activity);
        try {
            appContext = activity.getApplicationContext();
        } catch (Throwable ignored) {
        }
    }

    private static final Runnable SINGLE_RETRY = new Runnable() {
        public void run() {
            if (!pendingSingleTrigger) {
                return;
            }
            Activity a = currentActivity.get();
            if (a == null) {
                pendingSingleTrigger = false;
                return;
            }
            if (busy) {
                if (singleRetryCount++ >= SINGLE_RETRY_MAX) {
                    pendingSingleTrigger = false;
                    status(a, "小白：正在处理中…");
                    return;
                }
                MAIN.postDelayed(this, SINGLE_RETRY_DELAY_MS);
                return;
            }
            pendingSingleTrigger = false;
            trigger(a, false);
        }
    };

    public static void setContinuous(final boolean on, final boolean silent) {
        if (continuous == on) {
            return;
        }
        continuous = on;
        Activity a = currentActivity.get();
        if (on) {
            RECHECKED.clear();
            pendingSingleTrigger = false;
            MAIN.removeCallbacks(SINGLE_RETRY);
            MAIN.removeCallbacks(CONTINUOUS_RUNNABLE);
            nextLockUntil = 0L;
            pauseUntil = 0L;
            graceUntil = 0L;
            lastTriggerAt = 0L;
            MAIN.post(CONTINUOUS_RUNNABLE);
        } else {
            MAIN.removeCallbacks(CONTINUOUS_RUNNABLE);
            MAIN.removeCallbacks(SINGLE_RETRY);
            pendingSingleTrigger = false;
            autoNextScheduled = false;
            if (autoNextRunnable != null) {
                MAIN.removeCallbacks(autoNextRunnable);
                autoNextRunnable = null;
            }
        }
        HookLog.i("continuous=" + on);
        if (!silent) {
            status(a, on ? "小白：连续答题已开启" : "小白：连续答题已关闭");
        }
    }

    private static final Runnable CONTINUOUS_RUNNABLE = new Runnable() {
        public void run() {
            if (!continuous) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            Activity a = currentActivity.get();
            if (a == null || a.isFinishing()) {
                MAIN.postDelayed(this, CONTINUOUS_TICK_MS);
                return;
            }
            if (busy || now < nextLockUntil || now < pauseUntil) {
                MAIN.postDelayed(this, CONTINUOUS_RETRY_MS);
                return;
            }
            if (now < graceUntil && now - lastTriggerAt < continuousIntervalMs) {
                MAIN.postDelayed(this, CONTINUOUS_RETRY_MS);
                return;
            }
            if (continuousIntervalMs > 0 && now - lastTriggerAt < continuousIntervalMs) {
                MAIN.postDelayed(this, CONTINUOUS_RETRY_MS);
                return;
            }
            trigger(a, true);
            MAIN.postDelayed(this, CONTINUOUS_TICK_MS);
        }
    };

    // ==================== 触发 → 配置 → 抓题 ====================

    private static void trigger(final Activity activity, final boolean fromContinuous) {
        if (busy) {
            return;
        }
        busy = true;
        lastTriggerAt = SystemClock.uptimeMillis();
        showBusy(activity);
        HookLog.i("trigger fromContinuous=" + fromContinuous);
        requestConfig(activity, new ConfigCallback() {
            public void onResult(final Config config, final String error) {
                MAIN.post(new Runnable() {
                    public void run() {
                        onConfig(activity, fromContinuous, config, error);
                    }
                });
            }
        });
    }

    private static void onConfig(final Activity activity, final boolean fromContinuous,
                                 final Config config, final String error) {
        if (error != null) {
            busy = false;
            HookLog.i("config error: " + error);
            fail(activity, fromContinuous, error);
            return;
        }
        if (config == null) {
            busy = false;
            fail(activity, fromContinuous, "读取配置失败");
            return;
        }
        applyRuntimeConfig(config);
        updateIslandIdle(activity);
        String target = config.targetPackage == null ? "" : config.targetPackage.trim();
        if (!target.isEmpty() && !target.equals(activity.getPackageName())) {
            busy = false;
            HookLog.i("target package mismatch: " + target + " vs " + activity.getPackageName());
            if (!fromContinuous) {
                fail(activity, false, "目标包名不是当前 App（" + activity.getPackageName() + "）");
            }
            return;
        }
        HookLog.i("config ready primary=" + config.isPrimaryComplete()
                + " backup=" + config.isBackupComplete()
                + " deepseek=" + config.isDeepseekComplete());
        // 没有模型线路时不再直接失败：先照常抓题，命中本地题库就直接作答；
        // 没命中才在 onExtracted 里给出原来那句提示。这样纯题库也能用。
        final boolean hasApi = config.hasAnyApi();
        if (!hasApi) {
            HookLog.i("no api configured: local bank only");
        }
        extractQuestions(activity, new ExtractCallback() {
            public void onResult(List<Question> questions, String err) {
                MAIN.post(new Runnable() {
                    public void run() {
                        onExtracted(activity, config, fromContinuous, questions, err, hasApi);
                    }
                });
            }
        });
    }

    private static void onExtracted(final Activity activity, final Config config,
                                    final boolean fromContinuous,
                                    final List<Question> questions, final String error,
                                    final boolean hasApi) {
        lastQuestions.clear();
        if (questions != null) {
            lastQuestions.addAll(questions);
        }
        HookLog.i("extract count=" + (questions == null ? 0 : questions.size())
                + (error == null ? "" : " error=" + error));
        if (error != null) {
            busy = false;
            DynamicIsland.endPersistent();
            if (!fromContinuous) {
                fail(activity, false, error);
            }
            return;
        }
        final Question target = chooseQuestion(questions, fromContinuous);
        if (target == null) {
            busy = false;
            DynamicIsland.endPersistent();
            HookLog.i("no unanswered question");
            if (!fromContinuous) {
                status(activity, "小白：当前页没有未作答的题目");
            } else if (autoNextEnabled) {
                scheduleAutoNext(activity);
            }
            return;
        }
        HookLog.i("chose id=" + target.id + " hash=" + target.hash + " last=" + LAST_CHOSEN);
        final Config cfg = config.copy();
        final String prompt;
        if (target.isFill()) {
            cfg.systemPrompt = target.isEssay() ? ESSAY_SYSTEM_PROMPT : FILL_SYSTEM_PROMPT;
            prompt = target.isEssay() ? buildEssayPrompt(target) : buildFillPrompt(target);
        } else {
            prompt = buildChoicePrompt(target);
        }
        HookLog.i("ask fill=" + target.isFill() + " essay=" + target.isEssay()
                + " blanks=" + target.blanks + " options=" + target.options.size()
                + " images=" + target.hasImages + " judge=" + target.isJudge()
                + " titleLen=" + (target.title == null ? 0 : target.title.length())
                + " material=" + (target.material == null ? 0 : target.material.length())
                + (target.materialFrom == null || target.materialFrom.isEmpty()
                        ? "" : " materialFrom=" + target.materialFrom));
        NET.execute(new Runnable() {
            public void run() {
                // 先查本地题库：命中就直接走落答案那套（不请求模型）；没命中再问 LLM
                if (tryBankAnswer(activity, fromContinuous, target)) {
                    return;
                }
                // 题库都没命中 → 只有在题库列表里勾选了「AI 模型作答」才请求模型；
                // 取消勾选时这里直接跳过该题（不点、不填、不计已答），不发任何模型请求。
                final Context aiCtx = appContext != null ? appContext : activity;
                if (!BankClient.aiEnabled(aiCtx)) {
                    HookLog.i("AI 已禁用，跳过 id=" + target.id
                            + " title=" + ApiClient.abbreviate(target.title, 40));
                    MAIN.post(new Runnable() {
                        public void run() {
                            busy = false;
                            DynamicIsland.endPersistent();
                            skipQuestion(activity, fromContinuous, target, "AI 模型作答已禁用");
                        }
                    });
                    return;
                }
                HookLog.i("AI 作答（已启用） id=" + target.id);
                if (!hasApi) {
                    MAIN.post(new Runnable() {
                        public void run() {
                            busy = false;
                            DynamicIsland.endPersistent();
                            fail(activity, fromContinuous,
                                    "题库（本地 / 在线）都没命中，且还没配置模型：请先在小白面板里填好模型 / "
                                            + "Key / 接口地址，并点「测试连接」通过");
                        }
                    });
                    return;
                }
                askAndApply(activity, cfg, fromContinuous, questions, target, prompt);
            }
        });
    }

    // ==================== 本地题库 ====================

    /** 题库查询次数（日志里的 seq=N，从 1 递增）。 */
    private static final AtomicInteger BANK_SEQ = new AtomicInteger(0);

    /**
     * 查本地题库，命中就直接落答案。
     *   命中 → 日志「题库命中 seq=N level=exact bank=xxx」，并用 ApiClient.ok 的结果走 onAnswer
     *          （点击 / 填空 / 多选取消 / 记录 / 下一题 全部复用原来那条链路，不请求模型）；
     *   没命中 / 题库不可用 / 任何异常 → 返回 false，调用方继续走 LLM。
     * 该方法在 NET 线程上跑，任何异常都在这里吞掉，绝不打断正常答题。
     */
    private static boolean tryBankAnswer(final Activity activity, final boolean fromContinuous,
                                         final Question q) {
        try {
            if (q == null || q.title == null || q.title.trim().isEmpty()) {
                return false;
            }
            final Context ctx = appContext != null ? appContext : activity;
            if (ctx == null) {
                return false;
            }
            List<String> optionTexts = new ArrayList<String>();
            for (int i = 0; i < q.options.size(); i++) {
                Question.Option o = q.options.get(i);
                optionTexts.add(o == null || o.text == null ? "" : o.text);
            }
            BankIndex.Match hit = BankClient.lookup(ctx, q.title, optionTexts);
            if (hit == null || hit.answer == null || hit.answer.trim().isEmpty()) {
                HookLog.i("题库未命中 title=" + ApiClient.abbreviate(q.title, 60));
                // ① 本地题库没命中 → ② 在线题库源（OCS）：按保存顺序逐条 HTTP 查，第一条命中的就用
                hit = queryOnlineSources(ctx, q, optionTexts);
                if (hit == null) {
                    return false;
                }
            }
            final int seq = BANK_SEQ.incrementAndGet();
            HookLog.i("题库命中 seq=" + seq + " level=" + hit.level + " bank=" + hit.bank
                    + " score=" + twoDigits(hit.score)
                    + " answer=" + ApiClient.abbreviate(hit.answer, 60));
            sleepQuietly(BANK_APPLY_DELAY_MS);
            // 来源小字：本地库要写出库名 / 命中级别 / 分数；在线源（hit.level == ocs）写源名
            final String sourceText = "ocs".equals(hit.level)
                    ? "在线题库命中 · " + (hit.bank == null ? "" : hit.bank)
                    : "本地题库命中 · " + hit.bank + " · 级别 " + hit.level
                            + " · 分数 " + twoDigits(hit.score);
            final ApiClient.Result r = ApiClient.ok(hit.answer, "bank:" + hit.bank + "/" + hit.level, sourceText);
            MAIN.post(new Runnable() {
                public void run() {
                    onAnswer(activity, fromContinuous, q, r);
                }
            });
            return true;
        } catch (Throwable t) {
            HookLog.e("题库查询失败，回退模型", t);
            return false;
        }
    }

    /** 选项文本拼成 OCS 占位符 ${options} 用的串：每行 "A. xxx"。 */
    private static String optionsText(List<String> optionTexts) {
        StringBuilder sb = new StringBuilder();
        if (optionTexts != null) {
            for (int i = 0; i < optionTexts.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append((char) ('A' + i)).append(". ").append(optionTexts.get(i));
            }
        }
        return sb.toString();
    }

    /**
     * 查在线题库源（OCS）：按 sources 里保存的顺序逐条 HTTP 查，命中即返回，失败 / 超时 / 未命中就下一条。
     * 单条超时 5s；任何一个源异常都不影响后面的源（OcsClient.query 自己吞掉异常返回 null）。
     */
    private static BankIndex.Match queryOnlineSources(Context ctx, Question q, List<String> optionTexts) {
        try {
            List<BankSource> ocs = BankClient.ocsSources(ctx);
            if (ocs == null || ocs.isEmpty()) {
                return null;
            }
            String opts = optionsText(optionTexts);
            for (int i = 0; i < ocs.size(); i++) {
                BankSource src = ocs.get(i);
                if (src == null || !src.enabled || src.url == null || src.url.trim().isEmpty()) {
                    continue;
                }
                long t0 = SystemClock.elapsedRealtime();
                String got = OcsClient.query(src, q.title, q.type, opts);
                long cost = SystemClock.elapsedRealtime() - t0;
                if (got == null || got.trim().isEmpty()) {
                    HookLog.i("在线题库未命中 name=" + src.name + " cost=" + cost + "ms");
                    continue;
                }
                HookLog.i("在线题库命中 name=" + src.name + " cost=" + cost + "ms"
                        + " answer=" + ApiClient.abbreviate(got, 60));
                return new BankIndex.Match(got, "ocs", src.name, q.title, 1.0d);
            }
        } catch (Throwable t) {
            HookLog.e("在线题库查询失败", t);
        }
        return null;
    }

    private static String twoDigits(double v) {
        try {
            return String.valueOf(Math.round(v * 100.0d) / 100.0d);
        } catch (Throwable t) {
            return "?";
        }
    }

    // ==================== 抓题 ====================

    public static void extractQuestions(final Activity activity, final ExtractCallback callback) {
        final ArrayList<View> views = new ArrayList<View>();
        try {
            if (activity != null && activity.getWindow() != null) {
                collectWebViews(activity.getWindow().getDecorView(), views, 0);
            }
        } catch (Throwable t) {
            HookLog.e("collectWebViews failed", t);
        }
        setWebViews(views);
        if (views.isEmpty()) {
            // 没有 WebView → 原生控件兜底
            List<Question> nativeQs = NativeExtractor.extract(activity);
            if (!nativeQs.isEmpty()) {
                callback.onResult(prepareAll(nativeQs), null);
            } else {
                callback.onResult(new ArrayList<Question>(), "没有找到可读取的页面 WebView");
            }
            return;
        }
        final String js = JsScripts.extract(appContext != null ? appContext : activity);
        final List<Question> merged = new ArrayList<Question>();
        final StringBuilder errors = new StringBuilder();
        final int[] pending = new int[]{views.size()};
        final boolean[] finished = new boolean[]{false};
        final Runnable watchdog = new Runnable() {
            public void run() {
                if (finished[0]) {
                    return;
                }
                finished[0] = true;
                HookLog.i("extract watchdog fired, got " + merged.size());
                callback.onResult(prepareAll(merged), merged.isEmpty() ? "读取页面超时" : null);
            }
        };
        MAIN.postDelayed(watchdog, EXTRACT_TIMEOUT_MS);
        for (int i = 0; i < views.size(); i++) {
            evaluateJs(views.get(i), js, new JsCallback() {
                public void onResult(String raw) {
                    String text = decodeJsValue(raw);
                    if (text != null) {
                        try {
                            parseExtract(text, merged);
                        } catch (Throwable t) {
                            errors.append(t);
                        }
                    }
                    pending[0]--;
                    if (pending[0] <= 0 && !finished[0]) {
                        finished[0] = true;
                        MAIN.removeCallbacks(watchdog);
                        if (merged.isEmpty()) {
                            HookLog.i("js extract empty, fallback native: " + errors);
                            List<Question> nativeQs = NativeExtractor.extract(activity);
                            if (!nativeQs.isEmpty()) {
                                callback.onResult(prepareAll(nativeQs), null);
                                return;
                            }
                            callback.onResult(prepareAll(merged), "未找到题目，请确认题目页面已加载");
                        } else {
                            callback.onResult(prepareAll(merged), null);
                        }
                    }
                }
            });
        }
    }

    private static void parseExtract(String text, List<Question> out) throws Exception {
        JSONObject root = new JSONObject(text);
        JSONArray arr = root.optJSONArray("questions");
        if (arr == null) {
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            Question q = new Question();
            q.id = o.optString("id", "");
            q.title = AnswerParser.clamp(o.optString("title", ""), AnswerParser.CAP_TITLE);
            q.material = AnswerParser.clamp(o.optString("material", ""), 6000);
            q.materialFrom = o.optString("materialFrom", "");
            String type = o.optString("type", "single");
            if ("multi".equals(type) || "fill".equals(type) || "essay".equals(type)
                    || "judge".equals(type)) {
                q.type = type;
            } else {
                q.type = "single";
            }
            q.selected = o.optBoolean("selected", false);
            q.blanks = o.optInt("blanks", 0);
            q.hasImages = o.optBoolean("hasImages", false);
            JSONArray values = o.optJSONArray("values");
            if (values != null) {
                for (int v = 0; v < values.length(); v++) {
                    q.values.add(values.optString(v, ""));
                }
            }
            JSONArray images = o.optJSONArray("imageUrls");
            if (images != null) {
                for (int v = 0; v < images.length(); v++) {
                    String url = images.optString(v, "");
                    if (!url.isEmpty()) {
                        q.imageUrls.add(url);
                    }
                }
            }
            JSONArray opts = o.optJSONArray("options");
            if (opts != null) {
                for (int k = 0; k < opts.length(); k++) {
                    JSONObject oo = opts.optJSONObject(k);
                    if (oo == null) {
                        continue;
                    }
                    q.options.add(new Question.Option(
                            oo.optString("letter", ""),
                            AnswerParser.clamp(oo.optString("text", ""), AnswerParser.CAP_OPTION),
                            oo.optBoolean("selected", false)));
                }
            }
            if (q.title != null && !q.title.trim().isEmpty()) {
                out.add(q);
            }
        }
    }

    private static List<Question> prepareAll(List<Question> list) {
        List<Question> out = new ArrayList<Question>();
        if (list == null) {
            return out;
        }
        for (Question q : list) {
            if (q == null) {
                continue;
            }
            if (q.id == null || q.id.isEmpty()) {
                q.id = "q_" + q.title.hashCode();
            }
            // 去重指纹只跟题干 + 选项有关（不含 qid 里的题序号），
            // 同一道题反复抽取指纹不变，ANSWERED / SKIPPED 才能命中。
            q.hash = AnswerParser.contentHash(q);
            out.add(q);
        }
        return out;
    }

    private static void setWebViews(List<View> views) {
        synchronized (LAST_WEBVIEWS) {
            LAST_WEBVIEWS.clear();
            LAST_WEBVIEWS.addAll(views);
        }
    }

    private static List<View> snapshotWebViews() {
        synchronized (LAST_WEBVIEWS) {
            return new ArrayList<View>(LAST_WEBVIEWS);
        }
    }

    private static void collectWebViews(View view, List<View> out, int depth) {
        if (view == null || depth > MAX_WEBVIEW_DEPTH) {
            return;
        }
        if (view.getVisibility() == View.VISIBLE && view.isShown()
                && looksLikeWebView(view) && evalMethod(view) != null) {
            out.add(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) view;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) {
                collectWebViews(g.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static boolean looksLikeWebView(View view) {
        for (Class<?> c = view.getClass(); c != null; c = c.getSuperclass()) {
            String name = c.getName();
            if (name.contains("WebView") || name.contains("webview")) {
                return true;
            }
        }
        return false;
    }

    /** 找 evaluateJavascript(String, ValueCallback) 这个双参方法。 */
    private static Method evalMethod(View view) {
        Class<?> cls = view.getClass();
        synchronized (EVAL_METHODS) {
            if (EVAL_METHODS.containsKey(cls)) {
                return EVAL_METHODS.get(cls);
            }
            Method found = null;
            try {
                for (Method m : cls.getMethods()) {
                    if (!"evaluateJavascript".equals(m.getName())) {
                        continue;
                    }
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[0] == String.class && pt[1].isInterface()) {
                        found = m;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            EVAL_METHODS.put(cls, found);
            return found;
        }
    }

    /** 反射调用 WebView.evaluateJavascript，返回值用 Proxy 接住。 */
    private static void evaluateJs(final View view, final String js, final JsCallback cb) {
        final Method m = evalMethod(view);
        if (m == null || view == null) {
            MAIN.post(new Runnable() {
                public void run() {
                    cb.onResult(null);
                }
            });
            return;
        }
        try {
            Class<?> cbType = m.getParameterTypes()[1];
            Object proxy = Proxy.newProxyInstance(cbType.getClassLoader(), new Class<?>[]{cbType},
                    new InvocationHandler() {
                        public Object invoke(Object proxyObj, Method method, Object[] args) {
                            String name = method.getName();
                            if ("toString".equals(name)) {
                                return "xiaobai-callback";
                            }
                            if ("hashCode".equals(name)) {
                                return Integer.valueOf(System.identityHashCode(proxyObj));
                            }
                            if ("equals".equals(name)) {
                                return Boolean.valueOf(args != null && args.length > 0 && proxyObj == args[0]);
                            }
                            if (args != null && args.length > 0) {
                                final String value = args[0] == null ? null : String.valueOf(args[0]);
                                MAIN.post(new Runnable() {
                                    public void run() {
                                        cb.onResult(value);
                                    }
                                });
                            }
                            return null;
                        }
                    });
            m.invoke(view, js, proxy);
        } catch (Throwable t) {
            HookLog.e("evaluateJavascript failed", t);
            MAIN.post(new Runnable() {
                public void run() {
                    cb.onResult(null);
                }
            });
        }
    }

    /** e.g. "\"{\\\"a\\\":1}\"" → {"a":1}；"null" / "undefined" → null。 */
    static String decodeJsValue(String raw) {
        if (raw == null) {
            return null;
        }
        String t = raw.trim();
        if (t.isEmpty() || "null".equals(t) || "undefined".equals(t)) {
            return null;
        }
        try {
            Object v = new JSONTokener(t).nextValue();
            if (v instanceof String) {
                return (String) v;
            }
        } catch (Exception ignored) {
        }
        return t;
    }

    /** 多 WebView 依次求值，第一个返回非空结果时停下并把「哪个 View + 原始返回值」交回。 */
    private static void findPoint(final List<View> views, final int index, final String js,
                                 final String letter, final PointCallback cb) {
        if (index >= views.size()) {
            cb.onResult(null);
            return;
        }
        final View v = views.get(index);
        evaluateJs(v, js, new JsCallback() {
            public void onResult(String raw) {
                PointHit hit = parsePoint(v, letter, raw);
                if (hit != null) {
                    cb.onResult(hit);
                } else {
                    findPoint(views, index + 1, js, letter, cb);
                }
            }
        });
    }

    /** 依次求值，任一返回非空就回调该字符串。 */
    private static void evalFirst(final List<View> views, final int index, final String js,
                                 final JsCallback cb) {
        if (index >= views.size()) {
            cb.onResult(null);
            return;
        }
        evaluateJs(views.get(index), js, new JsCallback() {
            public void onResult(String raw) {
                if (raw != null && !raw.trim().isEmpty() && !"null".equals(raw.trim())) {
                    cb.onResult(raw);
                } else {
                    evalFirst(views, index + 1, js, cb);
                }
            }
        });
    }

    interface PointCallback {
        void onResult(PointHit hit);
    }

    /** 一个 WebView 里的命中点：x/y 是 CSS 像素，vw/vh 是该 WebView 视口尺寸。 */
    static final class PointHit {
        final View view;
        final float x;
        final float y;
        final int vw;
        final int vh;

        PointHit(View view, float x, float y, int vw, int vh) {
            this.view = view;
            this.x = x;
            this.y = y;
            this.vw = vw;
            this.vh = vh;
        }
    }

    private static PointHit parsePoint(View view, String letter, String raw) {
        String text = decodeJsValue(raw);
        if (text == null) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(text);
            int vw = o.optInt("vw", 0);
            int vh = o.optInt("vh", 0);
            JSONArray points = o.optJSONArray("points");
            if (points == null) {
                return null;
            }
            for (int i = 0; i < points.length(); i++) {
                JSONObject p = points.optJSONObject(i);
                if (p == null) {
                    continue;
                }
                if (letter != null && !letter.equalsIgnoreCase(p.optString("letter", ""))) {
                    continue;
                }
                float x = (float) p.optDouble("x", 0);
                float y = (float) p.optDouble("y", 0);
                if (vw <= 0 || vh <= 0) {
                    continue;
                }
                return new PointHit(view, x, y, vw, vh);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 提示词 ====================

    /** 【材料】→【问题】→【选项】：材料（阅读文章）放最前、题面放后面。 */
    static String stemBlock(Question q) {
        StringBuilder sb = new StringBuilder();
        if (q.material != null && !q.material.isEmpty()) {
            sb.append("【材料】").append(q.material).append('\n');
        }
        sb.append("【问题】").append(q.title).append('\n');
        if (!q.options.isEmpty()) {
            sb.append("【选项】\n");
            for (Question.Option o : q.options) {
                sb.append(o.letter).append(". ").append(o.text).append('\n');
            }
        }
        return sb.toString();
    }

    static String buildChoicePrompt(Question q) {
        StringBuilder sb = new StringBuilder();
        sb.append(stemBlock(q));
        String selected = q.selectedLetters();
        if (!selected.isEmpty()) {
            sb.append("【当前已选】").append(selected).append('\n');
        }
        sb.append("【题型】").append(q.isMulti() ? "多选题（可能多个正确选项）"
                : (q.isJudge() ? "判断题" : "单选题")).append('\n');
        sb.append("【输出要求】只输出答案本身，不要输出解析过程、不要复述题目。\n");
        if (q.isMulti()) {
            sb.append("请把正确选项的字母全部写出来，连写不加分隔符，例如：ABD\n");
        } else if (q.isJudge()) {
            sb.append("请输出正确选项的字母（如 A）；选项是「正确/错误」时也可以写「正确」或「错误」。\n");
        } else {
            sb.append("请只输出一个选项字母，例如：A\n");
        }
        return sb.toString();
    }

    static String buildFillPrompt(Question q) {
        int n = q.blanks <= 0 ? 1 : q.blanks;
        StringBuilder sb = new StringBuilder();
        sb.append(stemBlock(q));
        sb.append("【空的数量】").append(n).append('\n');
        if (!q.values.isEmpty()) {
            sb.append("【当前已填】").append(joinFillAnswers(q.values)).append('\n');
        }
        sb.append("【输出要求】只输出每个空要填的文字本身，不要解析过程、不要编号。\n");
        sb.append("请按顺序输出 ").append(n).append(" 个空的答案，每行一个。");
        return sb.toString();
    }

    static String buildEssayPrompt(Question q) {
        return stemBlock(q)
                + "【输出要求】只输出答案正文本身，不要输出解析过程、不要复述题目。\n"
                + "请直接给出可直接拄写的答案。";
    }

    static String buildVisionPrompt(Question q) {
        StringBuilder sb = new StringBuilder();
        sb.append("（下面的文字可能不完整，以图片为准）\n");
        sb.append(stemBlock(q));
        if (q.isFill()) {
            sb.append("【空的数量】").append(q.blanks <= 0 ? 1 : q.blanks).append('\n');
        }
        if (q.isMulti()) {
            sb.append("【题型】多选题\n");
        } else if (!q.isFill()) {
            sb.append("【题型】").append(q.isJudge() ? "判断题" : "单选题").append('\n');
        }
        sb.append("【输出要求】只输出答案本身，不要输出解析过程。\n");
        return sb.toString();
    }

    // ==================== 选疑问 & 请求模型 ====================

    /**
     * 选一道题：始终按页面上的题目顺序（extract.js 返回顺序）一题一题答。
     *   - 内容指纹已在 ANSWERED 里 → 已答过，不重复点；
     *   - 内容指纹在 SKIPPED 里 → 解析不出来过，不再死磕；
     *   - 连续模式下已答但本轮还没复查→一次复查（也按顺序）。
     * 单题同屏（一屏一题）行为与 1.4 一致。
     */
    private static Question chooseQuestion(List<Question> list, boolean continuousMode) {
        if (list == null) {
            return null;
        }
        for (Question q : list) {
            if (q == null || q.title == null || q.title.trim().isEmpty()) {
                continue;
            }
            if (q.hash == null || q.hash.isEmpty()) {
                q.hash = AnswerParser.contentHash(q);
            }
            if (SKIPPED.contains(q.hash)) {
                continue;
            }
            boolean fresh = !q.selected && !ANSWERED.contains(q.hash);
            if (fresh) {
                LAST_CHOSEN = q.hash;
                return q;
            }
        }
        if (continuousMode) {
            for (Question q : list) {
                if (q == null || q.title == null || q.title.trim().isEmpty() || q.hash == null) {
                    continue;
                }
                if (SKIPPED.contains(q.hash)) {
                    continue;
                }
                if (ANSWERED.contains(q.hash) && !RECHECKED.contains(q.hash)) {
                    LAST_CHOSEN = q.hash;
                    return q;
                }
            }
        }
        return null;
    }

    /** 跳过这道题（不点不填、不计已答），连续模式继续找下一题。 */
    private static void skipQuestion(final Activity activity, final boolean fromContinuous,
                                     final Question q, final String why) {
        if (q != null && q.hash != null) {
            SKIPPED.add(q.hash);
            if (SKIPPED.size() > 500) {
                SKIPPED.clear();
                SKIPPED.add(q.hash);
            }
        }
        HookLog.i("跳过这题：" + why + " hash=" + (q == null ? "" : q.hash));
        status(activity, "小白：" + why + "，跳过这题");
        if (fromContinuous && continuous) {
            MAIN.removeCallbacks(CONTINUOUS_RUNNABLE);
            MAIN.postDelayed(CONTINUOUS_RUNNABLE, CONTINUOUS_TICK_MS);
        }
    }

    private static void askAndApply(final Activity activity, final Config cfg, final boolean fromContinuous,
                                    final List<Question> questions, final Question q, final String prompt) {
        sleepQuietly(API_SETTLE_DELAY_MS);
        if (fromContinuous && !continuous) {
            MAIN.post(new Runnable() {
                public void run() {
                    busy = false;
                    DynamicIsland.endPersistent();
                }
            });
            return;
        }
        ApiClient.Result result;
        if (q.hasImages && visionEnabled) {
            String image = null;
            for (String url : q.imageUrls) {
                image = ScreenCapture.fetchImageDataUrl(url);
                if (image != null) {
                    break;
                }
            }
            if (image == null) {
                image = ScreenCapture.captureDataUrl(activity);
            }
            if (image != null) {
                Config vc = cfg.copy();
                vc.systemPrompt = VISION_SYSTEM_PROMPT;
                vc.timeoutSec = Math.max(vc.timeoutSec, VISION_MIN_TIMEOUT_SEC);
                result = ApiClient.askWithFallback(vc, buildVisionPrompt(q), image);
                if (!result.ok) {
                    HookLog.i("vision failed: " + ApiClient.abbreviate(
                            result.error == null ? "" : result.error.replace('\n', ' '), 400));
                    result = ApiClient.askWithFallback(cfg, prompt);
                }
            } else {
                HookLog.i("vision image unavailable, fall back to text");
                result = ApiClient.askWithFallback(cfg, prompt);
            }
        } else {
            result = askSamples(cfg, prompt);
        }
        final ApiClient.Result r = result;
        MAIN.post(new Runnable() {
            public void run() {
                onAnswer(activity, fromContinuous, q, r);
            }
        });
    }

    /**
     * 同一题问 n 次取多数（n 来自 Config.answerSamples，默认 1 → 只问一次，不会把请求次数翻倍）。
     * n>1 时对每次结果做归一化比较，取出现最多的那一个答案（平票取先出现的）。
     */
    private static ApiClient.Result askSamples(final Config cfg, final String prompt) {
        int n = cfg == null ? 1 : cfg.answerSamples;
        if (n < 1) {
            n = 1;
        }
        if (n > ANSWER_SAMPLES_MAX) {
            n = ANSWER_SAMPLES_MAX;
        }
        ApiClient.Result first = ApiClient.askWithFallback(cfg, prompt);
        if (n <= 1 || first == null || !first.ok) {
            return first;
        }
        List<String> answers = new ArrayList<String>();
        answers.add(first.answer == null ? "" : first.answer.trim());
        for (int i = 1; i < n; i++) {
            ApiClient.Result r = ApiClient.askWithFallback(cfg, prompt);
            if (r == null || !r.ok) {
                continue;
            }
            answers.add(r.answer == null ? "" : r.answer.trim());
        }
        String best = vote(answers);
        HookLog.i("samples n=" + n + " got=" + answers.size()
                + " vote=" + ApiClient.abbreviate(best == null ? "" : best, 60));
        if (best == null) {
            return first;
        }
        return ApiClient.withAnswer(first, best);
    }

    private static String vote(List<String> answers) {
        String best = null;
        int bestCount = 0;
        for (int i = 0; i < answers.size(); i++) {
            String a = answers.get(i);
            if (a == null || a.trim().isEmpty()) {
                continue;
            }
            int c = 0;
            for (int j = 0; j < answers.size(); j++) {
                if (AnswerParser.sameAnswer(a, answers.get(j))) {
                    c++;
                }
            }
            if (c > bestCount) {
                bestCount = c;
                best = a;
            }
        }
        return best;
    }

    // ==================== 落答案 ====================

    private static List<Question> lastQuestions = new ArrayList<Question>();

    private static void onAnswer(final Activity activity, final boolean fromContinuous,
                                 final Question q, final ApiClient.Result r) {
        if (r == null || !r.ok) {
            busy = false;
            DynamicIsland.endPersistent();
            String err = r == null || r.error == null ? "请求失败" : r.error;
            HookLog.i("api failed: " + ApiClient.abbreviate(err.replace('\n', ' '), 600));
            fail(activity, fromContinuous, "API：" + ApiClient.abbreviate(err, 240));
            return;
        }
        HookLog.i("api ok: " + ApiClient.abbreviate(r.answer, 120));
        final String answer = r.answer == null ? "" : r.answer.trim();
        // 来源描述（AI 线路 / 本地题库命中 / 在线题库命中），跟着这道题记进答题日志
        final String recordSource = r.source;
        if (q.isFill()) {
            int blanks = q.blanks <= 0 ? 1 : q.blanks;
            final List<String> answers = q.isEssay() ? parseEssayAnswer(answer)
                    : parseFillAnswers(answer, blanks);
            if (answers.size() < blanks) {
                busy = false;
                DynamicIsland.endPersistent();
                HookLog.i("fill answer parse failed raw=" + ApiClient.abbreviate(answer, 160));
                skipQuestion(activity, fromContinuous, q, "答案解析不出来");
                return;
            }
            if (q.selected && sameFillAnswers(q, answers)) {
                finishAnswer(activity, fromContinuous, q, "已检查：答案正确",
                        q.isEssay() ? "简答" : "填空", joinFillAnswers(answers), recordSource);
                return;
            }
            final boolean wasSelected = q.selected;
            final String recordType = q.isEssay() ? "简答" : "填空";
            fillQuestion(q, answers, new ActionCallback() {
                public void onResult(boolean ok, String detail) {
                    if (!ok) {
                        busy = false;
                        DynamicIsland.endPersistent();
                        HookLog.i("fill failed (" + detail + ")");
                        fail(activity, fromContinuous, "没有找到填空输入框");
                        return;
                    }
                    q.selected = true;
                    q.values.clear();
                    q.values.addAll(answers);
                    finishAnswer(activity, fromContinuous, q,
                            (wasSelected ? "已检查并修正为 " : "已自动填写 ") + joinFillAnswers(answers),
                            recordType, joinFillAnswers(answers), recordSource);
                }
            });
            return;
        }

        final String letters = parseLetters(answer, q);
        if (letters.isEmpty()) {
            busy = false;
            DynamicIsland.endPersistent();
            HookLog.i("choice answer parse failed raw=" + ApiClient.abbreviate(answer, 160));
            skipQuestion(activity, fromContinuous, q, "答案解析不出来");
            return;
        }
        String selected = q.selectedLetters();
        if (!selected.isEmpty() && sameLetters(selected, letters)) {
            finishAnswer(activity, fromContinuous, q, "已检查：选项正确",
                    "选择", displayLetters(q, letters), recordSource);
            return;
        }
        final boolean wasSelected = !selected.isEmpty();
        final ActionCallback doClick = new ActionCallback() {
            public void onResult(boolean ok, String detail) {
                if (!ok) {
                    busy = false;
                    DynamicIsland.endPersistent();
                    HookLog.i("click failed (" + detail + ")");
                    fail(activity, fromContinuous, "页面已变化，未点中选项（" + detail + "）");
                    return;
                }
                q.selected = true;
                for (Question.Option o : q.options) {
                    o.selected = letters.indexOf(o.letter.toUpperCase(Locale.ROOT)) >= 0;
                }
                finishAnswer(activity, fromContinuous, q,
                        wasSelected ? "已检查并修正为 " + letters : "已自动选择 " + letters,
                        "选择", displayLetters(q, letters), recordSource);
            }
        };
        // 每次作答前先清掉不在本题目标里的旧选中（上一题 / 上一次残留的选区），
        // 单选多选都清，清完再点目标项。
        final String stale = staleLetters(selected, letters);
        if (!stale.isEmpty()) {
            HookLog.i("clear stale selection " + stale + " before " + letters);
            clickLetters(q, stale, true, new ActionCallback() {
                public void onResult(boolean ok, String detail) {
                    MAIN.postDelayed(new Runnable() {
                        public void run() {
                            clickLetters(q, letters, false, doClick);
                        }
                    }, CLICK_STEP_DELAY_MS);
                }
            });
        } else {
            clickLetters(q, letters, false, doClick);
        }
    }

    /** 逐个字母点击；force=true 时无视「已选中」标记直接点（用于多选取消）。 */
    private static void clickLetters(final Question q, final String letters, final boolean force,
                                     final ActionCallback cb) {
        final List<Character> targets = new ArrayList<Character>();
        for (char c : letters.toUpperCase(Locale.ROOT).toCharArray()) {
            if (c >= 'A' && c <= 'H' && !targets.contains(c)) {
                targets.add(c);
            }
        }
        if (targets.isEmpty()) {
            cb.onResult(true, "nothing");
            return;
        }
        stepClick(q, targets, 0, force, cb);
    }

    private static void stepClick(final Question q, final List<Character> targets, final int index,
                                  final boolean force, final ActionCallback cb) {
        if (index >= targets.size()) {
            cb.onResult(true, "done");
            return;
        }
        final char c = targets.get(index);
        if (!force && isSelected(q, c)) {
            stepClick(q, targets, index + 1, force, cb);
            return;
        }
        clickOne(q, String.valueOf(c), new ActionCallback() {
            public void onResult(boolean ok, String detail) {
                if (!ok) {
                    cb.onResult(false, "选项 " + c + " 点击失败");
                    return;
                }
                if (force) {
                    for (Question.Option o : q.options) {
                        if (o.letter.equalsIgnoreCase(String.valueOf(c))) {
                            o.selected = false;
                        }
                    }
                }
                MAIN.postDelayed(new Runnable() {
                    public void run() {
                        stepClick(q, targets, index + 1, force, cb);
                    }
                }, CLICK_STEP_DELAY_MS);
            }
        });
    }

    /** 已选中但不在本次目标里的字母（需要先取消）。 */
    private static String staleLetters(String selected, String target) {
        StringBuilder sb = new StringBuilder();
        if (selected == null || target == null) {
            return "";
        }
        String up = selected.toUpperCase(Locale.ROOT);
        for (int i = 0; i < up.length(); i++) {
            char c = up.charAt(i);
            if (c >= 'A' && c <= 'H' && target.indexOf(c) < 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isSelected(Question q, char c) {
        for (Question.Option o : q.options) {
            if (o.letter.equalsIgnoreCase(String.valueOf(c)) && o.selected) {
                return true;
            }
        }
        return false;
    }

    /**
     * 点击三路径：
     *   1) OPTION_POINT_JS 取屏幕坐标 → MotionEvent DOWN / +TAP_GAP_MS UP → view.dispatchTouchEvent
     *   2) CLICK_JS 的 el.click()
     *   3) 原生控件：performClick / callOnClick / 向上 CLICKABLE_UP_LEVELS 层找有监听器的父节点
     */
    private static void clickOne(final Question q, final String letter, final ActionCallback cb) {
        final List<View> views = snapshotWebViews();
        final Context ctx = appContext;
        Activity a = currentActivity.get();
        if (views.isEmpty() || ctx == null) {
            boolean ok = NativeExtractor.clickOption(a, letter, q.optionText(letter));
            cb.onResult(ok, ok ? "native" : "none");
            return;
        }
        String pointJs = JsScripts.optionPoint(ctx)
                .replace("__QID_JSON__", JSONObject.quote(q.id))
                .replace("__LETTERS_JSON__", JSONObject.quote(letter));
        findPoint(views, 0, pointJs, letter, new PointCallback() {
            public void onResult(PointHit hit) {
                if (hit != null && tapHit(hit)) {
                    HookLog.i("click " + letter + " by tap " + (int) hit.x + "," + (int) hit.y);
                    cb.onResult(true, "tap");
                    return;
                }
                String clickJs = JsScripts.click(ctx)
                        .replace("__QID_JSON__", JSONObject.quote(q.id))
                        .replace("__LETTERS_JSON__", JSONObject.quote(letter));
                evalFirst(views, 0, clickJs, new JsCallback() {
                    public void onResult(String raw) {
                        String text = decodeJsValue(raw);
                        if (text != null && text.contains("\"found\":true")) {
                            HookLog.i("click " + letter + " by js");
                            cb.onResult(true, "js");
                            return;
                        }
                        Activity act = currentActivity.get();
                        boolean ok = NativeExtractor.clickOption(act, letter, q.optionText(letter));
                        HookLog.i("click " + letter + (ok ? " by native" : " failed"));
                        cb.onResult(ok, ok ? "native" : "none");
                    }
                });
            }
        });
    }

    /** CSS 像素 → View 像素后派发一次点击。 */
    private static boolean tapHit(PointHit hit) {
        if (hit == null || hit.view == null) {
            return false;
        }
        int w = hit.view.getWidth();
        int h = hit.view.getHeight();
        if (w <= 0 || h <= 0 || hit.vw <= 0 || hit.vh <= 0) {
            return false;
        }
        float sx = w / (float) hit.vw;
        float sy = h / (float) hit.vh;
        return NativeExtractor.tapAt(hit.view, hit.x * sx, hit.y * sy);
    }

    /** 填空：FILL_JS 优先，失败掉原生 EditText。 */
    private static void fillQuestion(final Question q, final List<String> answers, final ActionCallback cb) {
        final List<View> views = snapshotWebViews();
        final Context ctx = appContext;
        if (!views.isEmpty() && ctx != null) {
            JSONArray arr = new JSONArray();
            for (String s : answers) {
                arr.put(s == null ? "" : s);
            }
            String js = JsScripts.fill(ctx)
                    .replace("__QID_JSON__", JSONObject.quote(q.id))
                    .replace("__ANSWERS_JSON__", arr.toString());
            evalFirst(views, 0, js, new JsCallback() {
                public void onResult(String raw) {
                    String text = decodeJsValue(raw);
                    if (text != null && text.contains("\"found\":true")) {
                        cb.onResult(true, "js");
                        return;
                    }
                    boolean ok = NativeExtractor.fillFields(currentActivity.get(), answers);
                    cb.onResult(ok, ok ? "native" : "none");
                }
            });
            return;
        }
        boolean ok = NativeExtractor.fillFields(currentActivity.get(), answers);
        cb.onResult(ok, ok ? "native" : "none");
    }

    // ==================== 收尾 / 记录 / 下一题 ====================

    private static void finishAnswer(final Activity activity, final boolean fromContinuous, final Question q,
                                     final String toastText, final String recordType, final String recordAnswer,
                                     final String recordSource) {
        busy = false;
        DynamicIsland.endPersistent();
        if (q.hash != null) {
            ANSWERED.add(q.hash);
            if (fromContinuous) {
                RECHECKED.add(q.hash);
            }
        }
        q.selected = true;
        recordAnswer(activity, q, recordType, recordAnswer, recordSource);
        HookLog.i("finish: " + toastText);
        status(activity, "小白：已作答");
        if (fromContinuous) {
            afterConfirmedAnswer(activity, lastQuestions);
        }
    }

    /**
     * 记一条答题日志（所有作答成功路径都会走到这里：本地题库 / 在线题库源 / AI 线路）。
     *   time  = 现在（AnswerLog.now 的 yyyy-MM-dd HH:mm:ss）
     *   type  = 题干模型上的题型（单选 / 多选 / 判断 / 填空 / 简答），不依赖调用方传的旧标签
     *   stem  = q.title（长材料题在 AnswerLog 里截到 1200 字）
     *   answer= 最终点选 / 填入的内容
     *   src   = 来源（AI 模型 · 主线路 / 本地题库命中 · xxx · 级别 exact / 在线题库命中 · xxx）
     * 模块 App 侧 ConfigReceiver 收到后合并进 filesDir/answer_history.log，日志页读它显示。
     */
    private static void recordAnswer(Activity activity, Question q, String type, String answer,
                                     final String source) {
        final String line;
        final Context app;
        final String token;
        try {
            line = AnswerLog.formatRecord(typeOfQuestion(q, type), q.title, answer, source);
            app = activity.getApplicationContext() == null
                    ? activity : activity.getApplicationContext();
            token = ConfigBridge.token(activity);
        } catch (Throwable ignored) {
            reportAutoSave(activity, q, type, answer);
            return;
        }
        BANK_WRITE.execute(new Runnable() {
            public void run() {
                boolean sent = false;
                // ① provider insert：模块 App 在后台也会被系统拉起，当场写进 answer_history.log
                try {
                    Uri u = Uri.parse("content://" + BankProvider.AUTHORITY + "/"
                            + BankProvider.PATH_RECORD + "?" + BankProvider.PARAM_TOKEN + "="
                            + Uri.encode(token == null ? "" : token));
                    ContentValues cv = new ContentValues();
                    cv.put(BankProvider.COL_RECORD_IN, line);
                    sent = app.getContentResolver().insert(u, cv) != null;
                } catch (Throwable ignored) {
                }
                if (sent) {
                    return;
                }
                // ② 广播兜底（模块 App 回前台时落地）
                try {
                    Intent it = new Intent(ConfigBridge.ACTION_ANSWER_RECORD);
                    it.setPackage(ConfigBridge.PACKAGE);
                    it.setComponent(new ComponentName(ConfigBridge.PACKAGE, ConfigBridge.RECEIVER));
                    it.putExtra(ConfigBridge.EXTRA_TOKEN, token);
                    it.putExtra(ConfigBridge.EXTRA_ANSWER_RECORD, line);
                    app.sendBroadcast(it);
                } catch (Throwable ignored) {
                }
            }
        });
        // 答题自动入库：同一时刻再交一条「可入库的一道题」（模块 App 侧写进题库「自动收藏」）
        reportAutoSave(activity, q, type, answer);
    }

    /**
     * 把「已作答成功的一道题」发回模块 App：{stem, options[], answer, type}。
     * 开关（autoSaveBank，默认开）由 BankClient 从模块 App 的 sources.json 读过来；
     * 读不到题库配置时按「开」处理 —— 与 aiEnabled 一致的老行为约定。
     */
    private static void reportAutoSave(final Activity activity, Question q, String type, String answer) {
        try {
            if (activity == null || q == null) {
                return;
            }
            if (!BankClient.autoSaveBank(activity)) {
                return;
            }
            final String payload = BankAuto.payloadOf(q, type, answer);
            if (payload.isEmpty()) {
                return;
            }
            final Context app = activity.getApplicationContext() == null
                    ? activity : activity.getApplicationContext();
            final String token = ConfigBridge.token(activity);
            BANK_WRITE.execute(new Runnable() {
                public void run() {
                    boolean ok = insertAutoSave(app, token, payload);
                    if (ok) {
                        return;
                    }
                    // provider 不可用（未发布 / 被禁 / 换机）→ 退回广播（模块 App 回前台时落地）
                    try {
                        Intent it = new Intent(ConfigBridge.ACTION_ANSWER_AUTOSAVE);
                        it.setPackage(ConfigBridge.PACKAGE);
                        it.setComponent(new ComponentName(ConfigBridge.PACKAGE, ConfigBridge.RECEIVER));
                        it.putExtra(ConfigBridge.EXTRA_TOKEN, token);
                        it.putExtra(ConfigBridge.EXTRA_ANSWER_QUESTION, payload);
                        app.sendBroadcast(it);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * 题库写入通道 ①：provider insert（content://com.xiaobai.quiz.bank/autosave?token=…，列名 json）。
     * 系统会为这次调用直接把模块 App 的进程拉起来，所以 App 在后台也能当场写盘。
     * @return true = 已经交出去了（含「重复跳过」），false = 通道不可用，调用方走广播兜底
     */
    private static boolean insertAutoSave(Context app, String token, String payload) {
        try {
            Uri u = Uri.parse("content://" + BankProvider.AUTHORITY + "/" + BankProvider.PATH_AUTOSAVE
                    + "?" + BankProvider.PARAM_TOKEN + "=" + Uri.encode(token == null ? "" : token));
            ContentValues cv = new ContentValues();
            cv.put(BankProvider.COL_JSON_IN, payload);
            Uri out = app.getContentResolver().insert(u, cv);
            return out != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void afterConfirmedAnswer(final Activity activity, final List<Question> questions) {
        if (!continuous) {
            return;
        }
        MAIN.removeCallbacks(CONTINUOUS_RUNNABLE);
        if (autoNextEnabled && allQuestionsChecked(questions)) {
            scheduleAutoNext(activity);
        } else {
            MAIN.postDelayed(CONTINUOUS_RUNNABLE, CONTINUOUS_TICK_MS);
        }
    }

    private static boolean allQuestionsChecked(List<Question> list) {
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (Question q : list) {
            if (q == null || !q.selected || q.hash == null || !RECHECKED.contains(q.hash)) {
                return false;
            }
        }
        return true;
    }

    private static void scheduleAutoNext(final Activity activity) {
        if (!continuous || !autoNextEnabled || autoNextScheduled) {
            return;
        }
        autoNextScheduled = true;
        final Runnable r = new Runnable() {
            public void run() {
                autoNextScheduled = false;
                autoNextRunnable = null;
                if (!continuous || !autoNextEnabled) {
                    return;
                }
                navigateNext(activity, false, new ActionCallback() {
                    public void onResult(boolean ok, String detail) {
                        if (!ok) {
                            HookLog.i("next failed: " + detail);
                            if (continuous) {
                                MAIN.removeCallbacks(CONTINUOUS_RUNNABLE);
                                MAIN.postDelayed(CONTINUOUS_RUNNABLE, SINGLE_RETRY_DELAY_MS);
                            }
                            return;
                        }
                        long now = SystemClock.uptimeMillis();
                        nextLockUntil = now + NEXT_LOCK_MS;
                        pauseUntil = now + NEXT_PAUSE_MS;
                        graceUntil = now + NEXT_GRACE_MS;
                        HookLog.i("auto next clicked (" + detail + ")");
                        if (continuous) {
                            MAIN.removeCallbacks(CONTINUOUS_RUNNABLE);
                            MAIN.postDelayed(CONTINUOUS_RUNNABLE, NEXT_PAUSE_MS);
                        }
                    }
                });
            }
        };
        autoNextRunnable = r;
        MAIN.postDelayed(r, AUTO_NEXT_DELAY_MS);
    }

    /** 翻页：原生「下一题」优先，其次 NEXT_JS 找按钮中心坐标再点。 */
    private static void navigateNext(final Activity activity, final boolean force, final ActionCallback cb) {
        if (!continuous || activity == null) {
            cb.onResult(false, "not-continuous");
            return;
        }
        Activity cur = currentActivity.get();
        if (cur != null && cur != activity) {
            cb.onResult(false, "activity-changed");
            return;
        }
        if (!force && SystemClock.uptimeMillis() < nextLockUntil) {
            cb.onResult(false, "locked");
            return;
        }
        if (NativeExtractor.clickNext(activity)) {
            cb.onResult(true, "native");
            return;
        }
        final List<View> views = snapshotWebViews();
        final Context ctx = appContext;
        if (views.isEmpty() || ctx == null) {
            cb.onResult(false, "no-webview");
            return;
        }
        final String js = JsScripts.next(ctx);
        final boolean[] done = new boolean[]{false};
        final Runnable watchdog = new Runnable() {
            public void run() {
                if (!done[0]) {
                    done[0] = true;
                    cb.onResult(false, "next-timeout");
                }
            }
        };
        MAIN.postDelayed(watchdog, NEXT_FIND_TIMEOUT_MS);
        findNextPoint(views, 0, js, new PointCallback() {
            public void onResult(PointHit hit) {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                MAIN.removeCallbacks(watchdog);
                if (hit == null) {
                    cb.onResult(false, "next-not-found");
                    return;
                }
                boolean ok = tapHit(hit);
                cb.onResult(ok, ok ? "js-point" : "tap-failed");
            }
        });
    }

    private static void findNextPoint(final List<View> views, final int index, final String js,
                                      final PointCallback cb) {
        if (index >= views.size()) {
            cb.onResult(null);
            return;
        }
        final View v = views.get(index);
        evaluateJs(v, js, new JsCallback() {
            public void onResult(String raw) {
                String text = decodeJsValue(raw);
                if (text != null) {
                    try {
                        JSONObject o = new JSONObject(text);
                        if (o.optBoolean("found", false)) {
                            int vw = o.optInt("vw", 0);
                            int vh = o.optInt("vh", 0);
                            if (vw > 0 && vh > 0) {
                                cb.onResult(new PointHit(v, (float) o.optDouble("x", 0),
                                        (float) o.optDouble("y", 0), vw, vh));
                                return;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                findNextPoint(views, index + 1, js, cb);
            }
        });
    }

    // ==================== 答案解析 ====================

    /**
     * 从模型回答里抽选项字母（交给 AnswerParser）：
     *   - 多选：把全部字母 token 收全（ABD / A、B、D / A B D 都成 ABD）；
     *   - 单选：只取第一个；
     *   - 判断题：字母解不出来时走「正确/错误/对/错/√/×/True/False」词映射；
     *   - 都解不出来 → 返回空串（调用方跳过这题，不乱点）。
     */
    static String parseLetters(String answer, Question q) {
        if (answer == null || q == null) {
            return "";
        }
        List<String> letters = new ArrayList<String>();
        List<String> texts = new ArrayList<String>();
        for (Question.Option o : q.options) {
            if (o == null) {
                continue;
            }
            letters.add(o.letter);
            texts.add(o.text);
        }
        return AnswerParser.parseChoice(answer, letters, texts, q.isMulti(), q.isJudge());
    }

    /** 填空答案切分：优先按行，其次按 ①②③ / 1. 2. / 顿号，最后逗号分号；不足补空串。 */
    static List<String> parseFillAnswers(String answer, int blanks) {
        List<String> out = new ArrayList<String>();
        int need = blanks <= 0 ? 1 : blanks;
        String t = answer == null ? "" : answer.trim();
        if (t.isEmpty()) {
            return out;
        }
        t = stripFillPrefix(t);
        String[] lines = t.split("\\r?\\n");
        for (String line : lines) {
            String s = cleanFillValue(line);
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        if (out.size() < need) {
            String[] parts = t.split("(?=[①②③④⑤⑥⑦⑧⑨⑩])|(?=(?:^|\\s)\\d{1,2}[.、)])");
            List<String> byNum = new ArrayList<String>();
            for (String p : parts) {
                String s = cleanFillValue(p);
                if (!s.isEmpty()) {
                    byNum.add(s);
                }
            }
            if (byNum.size() > out.size()) {
                out = byNum;
            }
        }
        if (out.size() == 1 && need > 1) {
            String single = out.get(0);
            String[] parts = single.split("[,，;；|、]");
            if (parts.length > 1) {
                List<String> bySep = new ArrayList<String>();
                for (String p : parts) {
                    String s = cleanFillValue(p);
                    if (!s.isEmpty()) {
                        bySep.add(s);
                    }
                }
                if (bySep.size() > 1) {
                    out = bySep;
                }
            }
        }
        while (out.size() < need) {
            out.add("");
        }
        if (out.size() > need) {
            return new ArrayList<String>(out.subList(0, need));
        }
        return out;
    }

    static List<String> parseEssayAnswer(String answer) {
        List<String> out = new ArrayList<String>();
        out.add(answer == null ? "" : answer.trim());
        return out;
    }

    private static String stripFillPrefix(String t) {
        String s = t.trim();
        String[] prefixes = {"答案：", "答案:", "答案", "填空：", "填空:", "答："};
        for (String p : prefixes) {
            if (s.startsWith(p)) {
                s = s.substring(p.length()).trim();
            }
        }
        return s;
    }

    private static String cleanFillValue(String line) {
        if (line == null) {
            return "";
        }
        String s = line.trim();
        if (s.isEmpty()) {
            return "";
        }
        // 去掉行首编号：① 1. 1、 (1) 第1空：
        s = s.replaceFirst("^[（(]?\\s*\\d{1,2}\\s*[)）.、:：]\\s*", "");
        s = s.replaceFirst("^[①②③④⑤⑥⑦⑧⑨⑩]\\s*", "");
        s = s.replaceFirst("^第\\s*\\d{1,2}\\s*空\\s*[:：]\\s*", "");
        s = s.replaceFirst("^空\\s*\\d{1,2}\\s*[:：]\\s*", "");
        // 去掉整体包裹的引号与句末标点
        while (s.length() >= 2 && "\"'“”".indexOf(s.charAt(0)) >= 0
                && "\"'“”".indexOf(s.charAt(s.length() - 1)) >= 0) {
            s = s.substring(1, s.length() - 1).trim();
        }
        while (s.endsWith("。") || s.endsWith("；") || s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s;
    }

    static String joinFillAnswers(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(" | ");
            }
            sb.append(list.get(i) == null ? "" : list.get(i));
        }
        return sb.toString();
    }

    private static boolean sameLetters(String a, String b) {
        return normalizeLetters(a).equals(normalizeLetters(b));
    }

    private static String normalizeLetters(String s) {
        StringBuilder sb = new StringBuilder();
        if (s == null) {
            return "";
        }
        String up = s.toUpperCase(Locale.ROOT);
        for (char c = 'A'; c <= 'H'; c++) {
            if (up.indexOf(c) >= 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean sameFillAnswers(Question q, List<String> answers) {
        if (q.values.size() != answers.size()) {
            return false;
        }
        for (int i = 0; i < answers.size(); i++) {
            String a = q.values.get(i) == null ? "" : q.values.get(i).trim();
            String b = answers.get(i) == null ? "" : answers.get(i).trim();
            if (!a.equalsIgnoreCase(b)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 日志里的题型：以题干模型上的 type 为准（single/multi/judge/fill/essay），
     * 模型拿不到时才退回调用方给的旧标签（"选择" / "填空" / "简答"）。
     * AnswerLog.typeLabel 会把这两类都翻成界面上的 单选 / 多选 / 判断 / 填空 / 简答。
     */
    private static String typeOfQuestion(Question q, String fallback) {
        if (q == null) {
            return fallback == null ? "" : fallback;
        }
        if (q.isEssay()) {
            return "essay";
        }
        if (q.isFill()) {
            return "fill";
        }
        if (q.isJudge()) {
            return "judge";
        }
        if (q.isMulti()) {
            return "multi";
        }
        return "single";
    }

    private static String displayLetters(Question q, String letters) {
        StringBuilder sb = new StringBuilder(letters);
        String texts = "";
        for (Question.Option o : q.options) {
            if (letters.indexOf(o.letter.toUpperCase(Locale.ROOT)) >= 0) {
                if (texts.length() > 0) {
                    texts += " / ";
                }
                texts += o.text;
            }
        }
        if (!texts.isEmpty()) {
            sb.append("（").append(ApiClient.abbreviate(texts, 120)).append("）");
        }
        return sb.toString();
    }

    // ==================== 配置获取（镜像 → Service → Broadcast） ====================

    private static void requestConfig(final Activity activity, final ConfigCallback cb) {
        final Config mirror = ConfigMirror.read(activity);
        if (mirror != null && mirror.hasAnyApi()) {
            HookLog.i("config source=system-mirror");
            cb.onResult(mirror, null);
            return;
        }
        HookLog.i("config source=service/broadcast");
        requestConfigViaService(activity, new ConfigCallback() {
            public void onResult(final Config fromService, final String serviceError) {
                if (fromService != null) {
                    cb.onResult(fromService, null);
                    return;
                }
                requestConfigViaBroadcast(activity, new ConfigCallback() {
                    public void onResult(Config fromBroadcast, String broadcastError) {
                        if (fromBroadcast != null) {
                            cb.onResult(fromBroadcast, null);
                            return;
                        }
                        if (mirror != null) {
                            cb.onResult(mirror, null);
                            return;
                        }
                        String err = broadcastError != null ? broadcastError : serviceError;
                        cb.onResult(null, err != null ? err : "读取配置失败");
                    }
                });
            }
        });
    }

    private static void requestConfigViaService(final Activity activity, final ConfigCallback cb) {
        final boolean[] done = new boolean[]{false};
        final ServiceConnection[] connRef = new ServiceConnection[]{null};
        final Runnable timeout = new Runnable() {
            public void run() {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                ServiceConnection c = connRef[0];
                if (c != null) {
                    try {
                        activity.unbindService(c);
                    } catch (Throwable ignored) {
                    }
                }
                cb.onResult(null, "配置服务未响应");
            }
        };
        MAIN.postDelayed(timeout, CONFIG_WAIT_MS);

        Handler replyHandler = new Handler(Looper.getMainLooper()) {
            @Override
            public void handleMessage(Message msg) {
                if (done[0] || msg.what != ConfigBridge.WHAT_GET_CONFIG) {
                    return;
                }
                done[0] = true;
                MAIN.removeCallbacks(timeout);
                ServiceConnection c = connRef[0];
                if (c != null) {
                    try {
                        activity.unbindService(c);
                    } catch (Throwable ignored) {
                    }
                }
                Bundle b = msg.getData();
                String json = b == null ? null : b.getString(ConfigBridge.EXTRA_CONFIG);
                if (json == null) {
                    cb.onResult(null, "配置服务返回为空");
                    return;
                }
                try {
                    cb.onResult(Config.fromJson(new JSONObject(json)), null);
                } catch (Throwable t) {
                    cb.onResult(null, "配置解析失败");
                }
            }
        };
        final Messenger reply = new Messenger(replyHandler);
        final Context ctx = activity;
        ServiceConnection conn = new ServiceConnection() {
            public void onServiceConnected(ComponentName name, IBinder service) {
                try {
                    Messenger m = new Messenger(service);
                    Message msg = Message.obtain();
                    msg.what = ConfigBridge.WHAT_GET_CONFIG;
                    msg.replyTo = reply;
                    Bundle b = new Bundle();
                    b.putString(ConfigBridge.EXTRA_TOKEN, ConfigBridge.token(ctx));
                    msg.setData(b);
                    m.send(msg);
                } catch (Throwable t) {
                    if (done[0]) {
                        return;
                    }
                    done[0] = true;
                    MAIN.removeCallbacks(timeout);
                    cb.onResult(null, "配置服务握手失败");
                }
            }

            public void onServiceDisconnected(ComponentName name) {
            }
        };
        connRef[0] = conn;
        try {
            Intent it = new Intent();
            it.setClassName(ConfigBridge.PACKAGE, ConfigBridge.SERVICE);
            boolean bound = activity.bindService(it, conn, Context.BIND_AUTO_CREATE);
            if (!bound) {
                done[0] = true;
                MAIN.removeCallbacks(timeout);
                cb.onResult(null, "无法绑定配置服务");
            }
        } catch (Throwable t) {
            done[0] = true;
            MAIN.removeCallbacks(timeout);
            cb.onResult(null, "无法绑定配置服务");
        }
    }

    private static void requestConfigViaBroadcast(final Activity activity, final ConfigCallback cb) {
        final boolean[] done = new boolean[]{false};
        final Runnable timeout = new Runnable() {
            public void run() {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                cb.onResult(null, "配置广播未响应");
            }
        };
        MAIN.postDelayed(timeout, CONFIG_WAIT_MS);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            public void onReceive(Context context, Intent intent) {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                MAIN.removeCallbacks(timeout);
                Bundle b = getResultExtras(false);
                String json = b == null ? null : b.getString(ConfigBridge.EXTRA_CONFIG);
                if (json == null) {
                    cb.onResult(null, "配置广播返回为空");
                    return;
                }
                try {
                    cb.onResult(Config.fromJson(new JSONObject(json)), null);
                } catch (Throwable t) {
                    cb.onResult(null, "配置解析失败");
                }
            }
        };
        try {
            Intent it = new Intent(ConfigBridge.ACTION_GET_CONFIG);
            it.setPackage(ConfigBridge.PACKAGE);
            it.setComponent(new ComponentName(ConfigBridge.PACKAGE, ConfigBridge.RECEIVER));
            it.putExtra(ConfigBridge.EXTRA_TOKEN, ConfigBridge.token(activity));
            activity.sendOrderedBroadcast(it, null, receiver, null, 0, null, null);
        } catch (Throwable t) {
            done[0] = true;
            MAIN.removeCallbacks(timeout);
            cb.onResult(null, "配置广播发送失败");
        }
    }

    // ==================== 提示 / 工具 ====================

    private static void showBusy(Activity activity) {
        if (activity == null || !islandEnabled) {
            return;
        }
        DynamicIsland.showPersistent(activity, "小白：识别页面中…");
    }

    private static void fail(Activity activity, boolean fromContinuous, String message) {
        if (fromContinuous) {
            setContinuous(false, true);
        }
        HookLog.i("fail: " + (message == null ? "" : message.replace('\n', ' ')));
        status(activity, "小白：出错了");
    }

    /**
     * 原底部 Toast 入口，现为「只落日志」的空实现：不再弹任何系统提示，
     * 签名保持不变，调用点无需改动。
     */
    static void toast(Activity activity, String text) {
        if (text == null) {
            return;
        }
        HookLog.i("ui(quiet): " + text.replace('\n', ' '));
    }

    /**
     * 悬浮岛状态条：只在岛上显示一条通用状态（调用方保证文案不含选项/答案内容）。
     * 岛被关掉时仅落日志。
     */
    static void status(Activity activity, String text) {
        if (text == null) {
            return;
        }
        HookLog.i("island: " + text.replace('\n', ' '));
        if (islandEnabled && activity != null) {
            DynamicIsland.show(activity, text);
        }
    }

    static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
