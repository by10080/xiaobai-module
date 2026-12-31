package com.xiaobai.quiz;

import android.content.Context;
import android.provider.Settings;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 职责：把「已启用题库」的合并 JSON 镜像进 Settings.Global（分片），
 *   这是目标进程读不到 ContentProvider 时的兜底通道（读侧不需要 root，只要有读 Settings 的权限）。
 *
 *   写入（需要 root，走 RootShell）：
 *     xiaobai_bank_meta        = "v1:<分片数>:<总长度>"
 *     xiaobai_bank_0..N-1      = Base64(UTF-8 json) 的第 i 片（每片 CHUNK 个字符）
 *   分片大小 12000：`settings put` 是命令行参数，太大容易被 exec 参数上限卡住。
 *   载荷超过 MAX_MIRROR_CHARS 时放弃镜像（只留 provider 通道），并把旧的分片清掉，避免读到半份数据。
 */
final class BankMirror {

    static final String KEY_META = "xiaobai_bank_meta";
    static final String KEY_CHUNK = "xiaobai_bank_";
    static final String PREFIX = "v1:";
    /** 每片字符数。 */
    static final int CHUNK = 12000;
    /** 镜像载荷上限（Base64 字符数）；超过就不镜像。 */
    static final int MAX_MIRROR_CHARS = 400000;
    /** 最多允许多少片（读侧的安全上限）。 */
    static final int MAX_CHUNKS = 64;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "xiaobai-bank-mirror");
            t.setDaemon(true);
            return t;
        }
    });

    private BankMirror() {
    }

    /** 异步写入镜像（调用方不用等 su）。 */
    static void write(final Context ctx, final String json) {
        if (ctx == null) {
            return;
        }
        try {
            EXEC.execute(new Runnable() {
                public void run() {
                    try {
                        writeSync(ctx.getApplicationContext(), json);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    static boolean writeSync(Context ctx, String json) {
        if (ctx == null) {
            return false;
        }
        String payload = "";
        if (json != null && !json.isEmpty()) {
            payload = Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        }
        if (payload.length() > MAX_MIRROR_CHARS) {
            AppLog.i(ctx, "题库镜像超过 " + MAX_MIRROR_CHARS + " 字符，改用 ContentProvider 通道");
            clearSync(ctx);
            return false;
        }
        int chunks = payload.isEmpty() ? 0 : (payload.length() + CHUNK - 1) / CHUNK;
        if (chunks > MAX_CHUNKS) {
            clearSync(ctx);
            return false;
        }
        boolean ok = true;
        for (int i = 0; i < chunks; i++) {
            int from = i * CHUNK;
            int to = Math.min(payload.length(), from + CHUNK);
            String piece = payload.substring(from, to);
            RootShell.Result r = RootShell.run(
                    "/system/bin/settings put global " + KEY_CHUNK + i + " " + piece, 20L);
            if (!r.ok) {
                ok = false;
                break;
            }
        }
        if (!ok) {
            AppLog.i(ctx, "题库镜像分片写入失败");
            clearSync(ctx);
            return false;
        }
        // 清掉上一版多出来的分片
        for (int i = chunks; i < MAX_CHUNKS; i++) {
            if (!chunkExists(ctx, i)) {
                break;
            }
            RootShell.run("/system/bin/settings delete global " + KEY_CHUNK + i, 10L);
        }
        RootShell.Result r = RootShell.run("/system/bin/settings put global " + KEY_META
                + " " + PREFIX + chunks + ":" + payload.length(), 10L);
        return r.ok;
    }

    private static boolean chunkExists(Context ctx, int index) {
        try {
            String v = Settings.Global.getString(ctx.getContentResolver(), KEY_CHUNK + index);
            return v != null && !v.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    static void clearSync(Context ctx) {
        if (ctx == null) {
            return;
        }
        RootShell.run("/system/bin/settings put global " + KEY_META + " " + PREFIX + "0:0", 10L);
        for (int i = 0; i < MAX_CHUNKS; i++) {
            if (!chunkExists(ctx, i)) {
                break;
            }
            RootShell.run("/system/bin/settings delete global " + KEY_CHUNK + i, 10L);
        }
    }

    /**
     * 目标进程读取镜像题库 JSON；没有镜像 / 分片缺失 / 解码失败都返回 null（调用方自己决定回退）。
     */
    static String read(Context ctx) {
        if (ctx == null) {
            return null;
        }
        try {
            String meta = Settings.Global.getString(ctx.getContentResolver(), KEY_META);
            if (meta == null || meta.trim().isEmpty()) {
                return null;
            }
            String m = meta.trim();
            if (m.startsWith(PREFIX)) {
                m = m.substring(PREFIX.length());
            }
            int sep = m.indexOf(':');
            if (sep <= 0) {
                return null;
            }
            int chunks = Integer.parseInt(m.substring(0, sep).trim());
            if (chunks <= 0) {
                return null;
            }
            if (chunks > MAX_CHUNKS) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < chunks; i++) {
                String piece = Settings.Global.getString(ctx.getContentResolver(), KEY_CHUNK + i);
                if (piece == null) {
                    return null;
                }
                sb.append(piece.trim());
            }
            byte[] raw = Base64.decode(sb.toString(), Base64.DEFAULT);
            return new String(raw, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        }
    }
}
