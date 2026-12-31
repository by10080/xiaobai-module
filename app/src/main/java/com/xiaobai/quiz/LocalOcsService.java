package com.xiaobai.quiz;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * 职责：把 LocalOcsServer 挂在 Android 前台服务上，App 在后台时 127.0.0.1:32511 也能连。
 *
 *   常驻通知「小白本地题库服务运行中 · 端口 32511」（Android 8+ 要 NotificationChannel）；
 *   端口被占用时顺延 +1（最多 3 次），实际端口写回 sources.json 的 localOcs.port，
 *   并把内置 OCS 源（name=本地题库服务, builtin=true）的 URL 同步成实际端口。
 *   不做保活：App 进程被杀 / 服务被停，服务随之结束（onDestroy 里把 localOcs.enabled 置 false、
 *   内置源 enabled 置 false —— 条目留着，用户自己建的 OCS 源一律不动）。
 */
public class LocalOcsService extends Service {

    static final String CHANNEL_ID = "xiaobai_local_ocs";
    static final String CHANNEL_NAME = "本地题库服务";
    static final int NOTIF_ID = 32611;
    static final String ACTION_STOP = "com.xiaobai.quiz.action.LOCAL_OCS_STOP";

    /** 进程内共享状态（UI 读它决定开关与状态文字）。 */
    private static volatile LocalOcsServer server;
    private static volatile boolean running;
    private static volatile int runningPort;
    private static volatile String lastError = "";

    /** 本地索引缓存：stamp 没变就不重新解析（题库可能几十 MB）。 */
    private static volatile BankIndex cacheIndex;
    private static volatile String cacheStamp = "";

    // ==================== UI 用的静态入口 ====================

    public static boolean isRunning() {
        LocalOcsServer s = server;
        return running && s != null && s.isRunning();
    }

    public static int runningPort() {
        return runningPort;
    }

    public static String lastError() {
        return lastError == null ? "" : lastError;
    }

    /** 开服务（等价于点开关）。 */
    static void startNow(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            Intent i = new Intent(ctx, LocalOcsService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            lastError = String.valueOf(t);
        }
    }

    /** 关服务。 */
    static void stopNow(Context ctx) {
        if (ctx == null) {
            return;
        }
        try {
            ctx.stopService(new Intent(ctx, LocalOcsService.class));
        } catch (Throwable t) {
            lastError = String.valueOf(t);
        }
    }

    /** 清掉索引缓存（题库变了 / 用户手动刷新时调）。 */
    static void invalidateIndex() {
        cacheIndex = null;
        cacheStamp = "";
    }

    // ==================== 生命周期 ====================

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        final int preferred = BankSources.localCfg(this).port;
        // 必须在 5s 内 startForeground；实际端口要等 bind 成功才知道，先挂「启动中」
        startForeground(NOTIF_ID, buildNotification(preferred));
        Thread t = new Thread(new Runnable() {
            public void run() {
                boot(preferred);
            }
        }, "xiaobai-local-ocs-boot");
        t.setDaemon(true);
        t.start();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        int wasPort = runningPort;
        running = false;
        runningPort = 0;
        LocalOcsServer s = server;
        server = null;
        if (s != null) {
            try {
                s.stop();
            } catch (Throwable ignored) {
            }
        }
        try {
            // 关掉：本地服务开关 false，内置源只停用（不删除用户自己建的源）
            BankSources.ensureBuiltin(this, wasPort, false);
        } catch (Throwable ignored) {
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ==================== 起服务 ====================

    private void boot(int preferred) {
        try {
            LocalOcsServer s = new LocalOcsServer(
                    new LocalOcsServer.IndexProvider() {
                        public BankIndex index() {
                            return cachedIndex(LocalOcsService.this);
                        }
                    },
                    new LocalOcsServer.AiAnswerer() {
                        public String answer(String title, String type, String options) {
                            return askAi(LocalOcsService.this, title, options);
                        }
                    });
            s.setUseAi(BankSources.localCfg(this).useAi);
            int p = s.start(preferred);
            if (p <= 0) {
                lastError = s.lastError();
                running = false;
                runningPort = 0;
                notifyPort(preferred, "启动失败：" + abbreviate(lastError));
                return;
            }
            server = s;
            running = true;
            runningPort = p;
            lastError = "";
            // 端口可能顺延：把实际端口写回 sources.json，并让内置源指向它
            BankSources.ensureBuiltin(this, p, true);
            notifyPort(p, null);
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            running = false;
            runningPort = 0;
        }
    }

    /** 题库索引：按 BankStore.stamp 做缓存（题库没变就直接复用上一份）。 */
    private static BankIndex cachedIndex(Context ctx) {
        if (ctx == null) {
            return null;
        }
        String stamp = BankStore.stamp(ctx);
        BankIndex idx = cacheIndex;
        if (idx != null && stamp != null && stamp.equals(cacheStamp)) {
            return idx;
        }
        String json = BankStore.mergedJson(ctx, true);
        idx = BankIndex.fromJson(json);
        if (idx != null) {
            cacheIndex = idx;
            cacheStamp = stamp;
        }
        return idx;
    }

    /**
     * 本地没命中时的 AI 兜底（只有 sources.json 的 localOcs.useAi=true 才会走到这里）。
     * 三条线路按 主 → 备用 → DeepSeek 的顺序，用哪条看它的 signature 是否已通过测试。
     */
    private static String askAi(Context ctx, String title, String options) {
        if (ctx == null) {
            return null;
        }
        try {
            Config c = Config.load(ctx);
            if (!c.hasAnyApi()) {
                return null;
            }
            String q = (title == null ? "" : title)
                    + (options == null || options.trim().isEmpty() ? "" : "\n" + options);
            Config[] routes = {c, c.forBackup(), c.forDeepseek()};
            boolean[] ready = {c.isPrimaryComplete(), c.isBackupComplete(), c.isDeepseekComplete()};
            for (int i = 0; i < routes.length; i++) {
                if (!ready[i]) {
                    continue;
                }
                ApiClient.Result r = ApiClient.ask(routes[i], q);
                if (r != null && r.ok && r.answer != null && !r.answer.trim().isEmpty()) {
                    return r.answer;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ==================== 通知 ====================

    private void ensureChannel() {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(int port) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID);
        b.setSmallIcon(R.mipmap.ic_launcher);
        b.setContentTitle("小白本地题库服务运行中");
        b.setContentText("端口 " + port + " · 127.0.0.1:" + port + " /query");
        b.setOngoing(true);
        b.setShowWhen(false);
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setContentIntent(pi);
        } catch (Throwable ignored) {
        }
        return b.build();
    }

    private void notifyPort(int port, String extra) {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b = new Notification.Builder(this, CHANNEL_ID);
            b.setSmallIcon(R.mipmap.ic_launcher);
            b.setContentTitle(extra == null ? "小白本地题库服务运行中" : "小白本地题库服务未启动");
            b.setContentText(extra == null
                    ? "端口 " + port + " · 127.0.0.1:" + port + " /query"
                    : extra);
            b.setOngoing(extra == null);
            b.setShowWhen(false);
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    private static String abbreviate(String s) {
        String t = s == null ? "" : s.trim();
        if (t.length() > 80) {
            return t.substring(0, 80) + "…";
        }
        return t;
    }
}
