package com.xiaobai.quiz;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;

/**
 * 职责：答题进程（学习通）里读本地题库。
 *   通道顺序：
 *     ① ContentProvider（com.xiaobai.quiz.bank，uri 带 token）——先问 meta 的 stamp，变了才拉合并 JSON；
 *     ② Settings.Global 分片镜像（BankMirror）——provider 读不到（被禁 / 无 root 未发布 / 换机）时兜底；
 *     ③ 都不行 → 返回 null，调用方直接走 LLM（绝不让题库问题影响正常答题）。
 *   进程内按 stamp 缓存解析好的索引，命中不重复解析。
 */
final class BankClient {

    private static volatile BankIndex cache;
    private static volatile String cacheStamp = "";
    private static volatile long cacheAt = 0L;
    /** 连续失败时短暂退避，避免每答一题都去撞一个不可用的 provider。 */
    private static final long FAIL_BACKOFF_MS = 5000L;
    private static volatile long lastFailAt = 0L;

    private BankClient() {
    }

    static void invalidate() {
        cache = null;
        cacheStamp = "";
        cacheAt = 0L;
    }

    /** 取题库索引；拿不到返回 null。 */
    static BankIndex load(Context ctx) {
        if (ctx == null) {
            return cache;
        }
        long now = System.currentTimeMillis();
        if (cache == null && lastFailAt > 0L && now - lastFailAt < FAIL_BACKOFF_MS) {
            return null;
        }
        BankIndex idx = fromProvider(ctx);
        if (idx == null) {
            idx = fromMirror(ctx);
        }
        if (idx != null) {
            lastFailAt = 0L;
            return idx;
        }
        if (cache == null) {
            lastFailAt = now;
        }
        return cache;
    }

    /**
     * 「AI 模型作答」是否启用（题库来源列表里那一项的勾选状态）。
     * 读不到任何题库配置（provider / 镜像都不可用）时按 true 处理，即老行为；配置里显式取消勾选则返回 false。
     */
    static boolean aiEnabled(Context ctx) {
        try {
            BankIndex idx = load(ctx);
            return idx == null || idx.aiEnabled;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 「答题自动入库」开关（sources.json 的 autoSave.enabled，默认开）。
     * 读不到任何题库配置（provider / 镜像都不可用）时按 true 处理；配置里显式关掉则返回 false。
     */
    static boolean autoSaveBank(Context ctx) {
        try {
            BankIndex idx = load(ctx);
            return idx == null || idx.autoSave;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 启用的在线题库源（OCS），按保存顺序；读不到返回空表。 */
    static List<BankSource> ocsSources(Context ctx) {
        try {
            BankIndex idx = load(ctx);
            return idx == null ? new ArrayList<BankSource>() : idx.ocs;
        } catch (Throwable t) {
            return new ArrayList<BankSource>();
        }
    }

    static BankIndex.Match lookup(Context ctx, String stem, List<String> optionTexts) {
        try {
            BankIndex idx = load(ctx);
            if (idx == null || idx.size() == 0) {
                return null;
            }
            return idx.lookup(stem, optionTexts);
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 通道 1：ContentProvider ====================

    private static BankIndex fromProvider(Context ctx) {
        Cursor c = null;
        try {
            String token = ConfigBridge.token(ctx);
            if (token == null) {
                token = "";
            }
            Uri meta = BankProvider.BASE_URI.buildUpon()
                    .appendPath(BankProvider.PATH_META)
                    .appendQueryParameter(BankProvider.PARAM_TOKEN, token)
                    .build();
            c = ctx.getContentResolver().query(meta, null, null, null, null);
            if (c == null || !c.moveToFirst()) {
                return null;
            }
            String err = str(c, BankProvider.COL_ERROR);
            if (!err.isEmpty()) {
                return null;
            }
            String stamp = str(c, BankProvider.COL_STAMP);
            if (stamp.isEmpty()) {
                return null;
            }
            if (cache != null && cacheStamp.equals(stamp)) {
                cacheAt = System.currentTimeMillis();
                return cache;
            }
            close(c);
            c = null;
            Uri all = BankProvider.BASE_URI.buildUpon()
                    .appendPath(BankProvider.PATH_ALL)
                    .appendQueryParameter(BankProvider.PARAM_TOKEN, token)
                    .build();
            c = ctx.getContentResolver().query(all, null, null, null, null);
            if (c == null || !c.moveToFirst()) {
                return null;
            }
            String json = str(c, BankProvider.COL_JSON);
            if (json.isEmpty()) {
                return null;
            }
            BankIndex idx = BankIndex.fromJson(json);
            if (idx == null) {
                return null;
            }
            cache = idx;
            cacheStamp = stamp;
            cacheAt = System.currentTimeMillis();
            return idx;
        } catch (Throwable t) {
            return null;
        } finally {
            close(c);
        }
    }

    // ==================== 通道 2：Settings.Global 分片镜像 ====================

    private static BankIndex fromMirror(Context ctx) {
        try {
            String json = BankMirror.read(ctx);
            if (json == null || json.trim().isEmpty()) {
                return null;
            }
            String stamp = "m" + Integer.toHexString(json.hashCode());
            if (cache != null && cacheStamp.equals(stamp)) {
                return cache;
            }
            BankIndex idx = BankIndex.fromJson(json);
            if (idx == null) {
                return null;
            }
            cache = idx;
            cacheStamp = stamp;
            cacheAt = System.currentTimeMillis();
            return idx;
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 游标取值 ====================

    private static String str(Cursor c, String col) {
        try {
            int i = c.getColumnIndex(col);
            if (i < 0) {
                return "";
            }
            String v = c.getString(i);
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    private static long num(Cursor c, String col) {
        try {
            int i = c.getColumnIndex(col);
            if (i < 0) {
                return 0L;
            }
            return c.getLong(i);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void close(Cursor c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
