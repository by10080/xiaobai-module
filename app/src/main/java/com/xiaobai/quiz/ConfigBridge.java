package com.xiaobai.quiz;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.util.UUID;

/**
 * 职责：模块进程 ⇄ 目标进程（学习通）之间的「约定」。
 *   - 组件名 / 广播 action / extra key / Messenger what 全部在这里
 *   - token：双轨制
 *       1) 有 root 时 publishToken() 把「随机 UUID token」发布进 Settings.Global.xiaobai_bridge_token，
 *          两侧都读这个已发布值（面板保存 / 测试连接时轮换）；
 *       2) 读不到已发布值（无 root / LSPatch）时两侧都回退到编译期常量 FIXED_TOKEN —— 同一个字符串，天然一致。
 *     校验点 match() 对「随机 token 或 FIXED_TOKEN」任一放行（纯代码级，组件不设 signature 权限）。
 *   - 为什么不用「只随机不固定」：目标进程（学习通）读不到模块私有 prefs，
 *     无 root 时又写不进系统设置，只靠随机值会把 Service / Broadcast 两条通道一起堵死。
 */
public final class ConfigBridge {

    public static final String PACKAGE = "com.xiaobai.quiz";
    public static final String SERVICE = "com.xiaobai.quiz.ConfigService";
    public static final String RECEIVER = "com.xiaobai.quiz.ConfigReceiver";

    public static final String ACTION_GET_CONFIG = "com.xiaobai.quiz.ACTION_GET_CONFIG";
    public static final String ACTION_SET_ISLAND = "com.xiaobai.quiz.ACTION_SET_ISLAND";
    public static final String ACTION_ANSWER_RECORD = "com.xiaobai.quiz.ACTION_ANSWER_RECORD";
    /** 作答成功后把「可入库的一道题」发回模块 App（自动收藏）：extra 是一段 {stem,options,answer,type} JSON。 */
    public static final String ACTION_ANSWER_AUTOSAVE = "com.xiaobai.quiz.ACTION_ANSWER_AUTOSAVE";
    public static final String ACTION_HOOK_ACTIVE = "com.xiaobai.quiz.ACTION_HOOK_ACTIVE";

    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_CONFIG = "config";
    public static final String EXTRA_SHOW_ISLAND = "show_island";
    public static final String EXTRA_ANSWER_RECORD = "answer_record";
    /** ACTION_ANSWER_AUTOSAVE 的载荷：{"stem":..,"options":["A. xx",..],"answer":"A","type":"single"}。 */
    public static final String EXTRA_ANSWER_QUESTION = "answer_question";

    public static final int WHAT_GET_CONFIG = 1;

    /** 模块 prefs（同时存 token）。 */
    public static final String PREFS = "xiaobai_bridge";
    public static final String KEY_TOKEN = "bridge_token";
    /** 系统设置里镜像 token 的 key。 */
    public static final String GLOBAL_TOKEN = "xiaobai_bridge_token";
    public static final String GLOBAL_CONFIG = "xiaobai_config_v2";

    /** prefs 里记录「随机 token 已成功写进系统设置」的标记（只有发布成功才置 true）。 */
    public static final String KEY_PUBLISHED = "bridge_token_published";

    /**
     * 编译期固定 token：无 root（LSPatch 一类的免 root 加载场景）时的握手凭据。
     * 两侧代码里的常量是同一个字符串，天然一致，所以不需要 root 也能校验 Service / Broadcast。
     * ⟵ 发布前请改成你自己的随机串（改这里即可，两侧编译同一份 APK）。
     */
    public static final String FIXED_TOKEN = "xiaobai-cfg-4c1d9e7a2b6f83d0";

    private static String cachedToken;

    private ConfigBridge() {
    }

    // ==================== token ====================

    /**
     * 取 bridge token（进程内缓存）。取值顺序：
     *   1) 系统设置里「已发布的随机 token」 xiaobai_bridge_token（模块有 root 时由 publishToken 写入，两侧都读得到）
     *   2) 模块进程且发布标记为真时，用自己 prefs 里的随机 token（个别 ROM 读不到 Settings 时兜底）
     *   3) 上面都拿不到 → FIXED_TOKEN（编译期常量）
     * 关键：拿不到「已发布」的随机 token 时，两侧都落到 FIXED_TOKEN，
     * 不会出现「一侧空串、另一侧随机值」这种必挂的组合。
     */
    public static synchronized String token(Context context) {
        if (cachedToken != null && cachedToken.length() > 0) {
            return cachedToken;
        }
        String t = readPublishedToken(context);
        if (empty(t)) {
            // 无 root / 未发布 / 读不到系统设置 → 固定 token，两侧一致
            t = FIXED_TOKEN;
        }
        cachedToken = t;
        return t;
    }

    /**
     * 清掉进程内 token 缓存（看门狗走 Service / Broadcast 通道前调用）：
     * 面板侧 publishToken 可能刚把随机 token 写进系统设置，目标进程缓存里还是旧的 → 握手会失败。
     * 清一次缓存后 token() 重新读 Settings.Global，拿到最新值。
     */
    public static synchronized void invalidateTokenCache() {
        cachedToken = null;
    }

    /** 当前「已发布」的随机 token；未发布返回 null（调用方回退 FIXED_TOKEN）。 */
    private static String readPublishedToken(Context context) {
        if (context == null) {
            return null;
        }
        String g = readGlobal(context, GLOBAL_TOKEN);
        if (!empty(g)) {
            return g;
        }
        if (PACKAGE.equals(context.getPackageName())) {
            try {
                Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
                SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                if (sp.getBoolean(KEY_PUBLISHED, false)) {
                    String p = sp.getString(KEY_TOKEN, null);
                    if (!empty(p)) {
                        return p;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 模块进程调用（后台线程，别在 UI 线程等）：生成 / 轮换随机 token 并发布到系统设置。
     *   - 有 root：写 Settings.Global.xiaobai_bridge_token + 置发布标记 → 两侧都用这个随机 token；
     *   - 无 root：返回 false、不置标记 → 两侧自动回退 FIXED_TOKEN，配置通道照常可用。
     */
    public static boolean publishToken(Context context) {
        if (context == null) {
            return false;
        }
        String t;
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            t = sp.getString(KEY_TOKEN, null);
            if (empty(t)) {
                t = UUID.randomUUID().toString().replace("-", "");
                sp.edit().putString(KEY_TOKEN, t).commit();
            }
        } catch (Throwable e) {
            t = FIXED_TOKEN;
        }
        RootShell.Result r = RootShell.run(
                "/system/bin/settings put global " + GLOBAL_TOKEN + " " + t, 10L);
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_PUBLISHED, r.ok).commit();
        } catch (Throwable ignored) {
        }
        if (r.ok) {
            // 下一次 token() 重新读系统设置，拿到刚发布的随机值
            cachedToken = null;
        }
        return r.ok;
    }

    /**
     * token 校验（ConfigService / ConfigReceiver 共用的唯一判定点）：纯代码级，组件不设 signature 权限。
     * 候选串等于「当前随机 token」或「FIXED_TOKEN」任一个就放行 —— 所以无 root 时用 FIXED_TOKEN 也能握手，
     * 有 root 且已轮换时随机 token 也能过，旧固定串同样不误杀。
     */
    public static boolean match(Context context, String candidate) {
        if (candidate == null) {
            return false;
        }
        String c = candidate.trim();
        if (c.isEmpty()) {
            return false;
        }
        if (FIXED_TOKEN.equals(c)) {
            return true;
        }
        String t = token(context);
        return t != null && t.length() > 0 && t.equals(c);
    }

    private static boolean empty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String readGlobal(Context context, String key) {
        try {
            String v = Settings.Global.getString(context.getContentResolver(), key);
            return v == null ? null : v.trim();
        } catch (Throwable t) {
            return null;
        }
    }
}
