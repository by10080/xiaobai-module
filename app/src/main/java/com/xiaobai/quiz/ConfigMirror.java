package com.xiaobai.quiz;

import android.content.Context;
import android.provider.Settings;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 职责：把整份配置镜像进 Settings.Global（key = xiaobai_config_v2），
 *   这是模块进程 → 目标进程最稳的一条通道：目标进程只需 Settings.Global.getString，
 *   不需要 token、不需要 bindService、不需要广播接收。
 *
 *   值格式：  v1:<Base64(json 的 UTF-8 字节)>
 *   写入需要 root（settings put），走 RootShell。
 */
final class ConfigMirror {

    static final String KEY = ConfigBridge.GLOBAL_CONFIG;
    static final String PREFIX = "v1:";

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xiaobai-config-mirror");
            t.setDaemon(true);
            return t;
        }
    });

    private ConfigMirror() {
    }

    static void write(final Context context, final Config config) {
        if (context == null || config == null) {
            return;
        }
        final Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        EXEC.execute(new Runnable() {
            public void run() {
                writeSync(app, config);
            }
        });
    }

    /**
     * 把任务排进镜像写入的同一个单线程队列（保证「镜像写 → publishToken → 再写镜像」这种顺序）。
     */
    static void runSerial(Runnable r) {
        if (r != null) {
            EXEC.execute(r);
        }
    }

    static boolean writeSync(Context context, Config config) {
        if (context == null || config == null) {
            return false;
        }
        String payload = PREFIX + Base64.encodeToString(
                config.toJson().toString().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        RootShell.Result r = RootShell.run("/system/bin/settings put global " + KEY + " " + payload, 20L);
        AppLog.i(context, r.ok ? "配置镜像已写入系统设置" : "配置镜像写入失败 (exit=" + r.exitCode + ")");
        return r.ok;
    }

    /** 目标进程读取镜像配置；没有镜像 / 解析失败返回 null。 */
    static Config read(Context context) {
        try {
            String s = Settings.Global.getString(context.getContentResolver(), KEY);
            if (s == null || s.trim().isEmpty()) {
                return null;
            }
            if (s.startsWith(PREFIX)) {
                s = s.substring(PREFIX.length());
            }
            byte[] raw = Base64.decode(s, Base64.DEFAULT);
            return Config.fromJson(new JSONObject(new String(raw, StandardCharsets.UTF_8)));
        } catch (Throwable t) {
            return null;
        }
    }
}
