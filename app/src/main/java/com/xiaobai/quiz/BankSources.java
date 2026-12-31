package com.xiaobai.quiz;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 职责：题库来源配置的落盘与读写（模块进程里用）。
 *
 *   filesDir/banks/sources.json：
 *     {"version":1,
 *      "ai":{"enabled":true},
 *      "autoSave":{"enabled":true},
 *      "ocs":[{"name":"xx","url":"http://...","method":"GET",
 *              "headers":"Key: V\nKey2: V2","body":"q=${title}","contentType":"json",
 *              "answerPath":"data.answer","enabled":true,"updatedAt":0}]}
 *
 *   读写的纯 Java 部分（aiEnabled(json) / listOcs(json) / build(ai, ocs)）可直接被 JVM 单测调用。
 *   每次写盘后都会重写 index.json 并同步镜像，目标进程下一题就能用上新配置。
 */
final class BankSources {

    static final String FILE = "sources.json";
    static final int VERSION = 1;
    /** OCS 源个数上限（列表太长没意义，也防写爆镜像）。 */
    static final int MAX_OCS = 32;
    /** 内置的「本地题库服务」那条 OCS 源的固定名字。 */
    static final String BUILTIN_NAME = "本地题库服务";

    /** localOcs 段的配置：本地 HTTP 服务开关 / 端口 / 本地未命中时是否问模型。 */
    static final class LocalCfg {
        public boolean enabled = false;
        public boolean useAi = false;
        public int port = LocalOcsServer.DEFAULT_PORT;
    }

    private BankSources() {
    }

    static int clampPort(int p) {
        if (p < 1024 || p > 65535) {
            return LocalOcsServer.DEFAULT_PORT;
        }
        return p;
    }

    static File fileOf(Context ctx) {
        return new File(BankStore.dir(ctx), FILE);
    }

    // ==================== 纯 Java：解析 / 序列化 ====================

    /** 从 sources.json 文本里取「AI 模型作答」开关；文件缺失 / 解析失败默认 true（老行为）。 */
    static boolean aiEnabled(String json) {
        if (json == null || json.trim().isEmpty()) {
            return true;
        }
        Object root = MiniJson.parse(json);
        Map<String, Object> m = MiniJson.asMap(root);
        if (m == null) {
            return true;
        }
        Map<String, Object> ai = MiniJson.asMap(m.get("ai"));
        if (ai == null) {
            return true;
        }
        return MiniJson.flag(ai.get("enabled"), true);
    }

    /** 从 sources.json 文本里取 localOcs 段（缺省：关 / 端口 32511 / 不问模型）。 */
    static LocalCfg localCfgOf(String json) {
        LocalCfg c = new LocalCfg();
        if (json == null || json.trim().isEmpty()) {
            return c;
        }
        Map<String, Object> m = MiniJson.asMap(MiniJson.parse(json));
        if (m == null) {
            return c;
        }
        Map<String, Object> lo = MiniJson.asMap(m.get("localOcs"));
        if (lo == null) {
            return c;
        }
        c.enabled = MiniJson.flag(lo.get("enabled"), false);
        c.useAi = MiniJson.flag(lo.get("useAi"), false);
        c.port = clampPort((int) MiniJson.number(lo.get("port"), LocalOcsServer.DEFAULT_PORT));
        return c;
    }

    /** 从 sources.json 文本里取「答题自动入库」开关；缺省 / 解析失败按 true（默认开）。 */
    static boolean autoSaveEnabled(String json) {
        if (json == null || json.trim().isEmpty()) {
            return true;
        }
        Map<String, Object> m = MiniJson.asMap(MiniJson.parse(json));
        if (m == null) {
            return true;
        }
        Map<String, Object> as = MiniJson.asMap(m.get("autoSave"));
        if (as == null) {
            return true;
        }
        return MiniJson.flag(as.get("enabled"), true);
    }

    /** 从 sources.json 文本里取 OCS 源列表（含未启用的），保持保存顺序。 */
    static List<BankSource> listOcs(String json) {
        List<BankSource> out = new ArrayList<BankSource>();
        if (json == null || json.trim().isEmpty()) {
            return out;
        }
        Object root = MiniJson.parse(json);
        Map<String, Object> m = MiniJson.asMap(root);
        if (m == null) {
            return out;
        }
        List<BankSource> l = BankSource.listFromJson(m.get("ocs"));
        for (int i = 0; i < l.size(); i++) {
            BankSource s = l.get(i);
            // ocs 数组里的就是在线源：文件里漏写 type 的也按 ocs 处理（容错老文件 / 手写配置）
            s.type = BankSource.TYPE_OCS;
            if (!s.name.isEmpty() && !s.url.isEmpty()) {
                out.add(s);
                if (out.size() >= MAX_OCS) {
                    break;
                }
            }
        }
        return out;
    }

    /** 生成 sources.json 文本（不带 localOcs 段的历史签名，默认值）。 */
    static String build(boolean aiEnabled, List<BankSource> ocs) {
        return build(aiEnabled, ocs, new LocalCfg());
    }

    /** 生成 sources.json 文本（含 localOcs 段，autoSave 默认 true）。 */
    static String build(boolean aiEnabled, List<BankSource> ocs, LocalCfg local) {
        return build(aiEnabled, ocs, local, true);
    }

    /** 生成 sources.json 文本（含 localOcs 段 + autoSave 段）。 */
    static String build(boolean aiEnabled, List<BankSource> ocs, LocalCfg local, boolean autoSave) {
        int lp = local == null ? LocalOcsServer.DEFAULT_PORT : clampPort(local.port);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"version\":").append(VERSION)
                .append(",\"ai\":{\"enabled\":").append(aiEnabled)
                .append("},\"autoSave\":{\"enabled\":").append(autoSave)
                .append("},\"localOcs\":{\"enabled\":").append(local != null && local.enabled)
                .append(",\"useAi\":").append(local != null && local.useAi)
                .append(",\"port\":").append(lp)
                .append("},\"ocs\":[");
        int wrote = 0;
        if (ocs != null) {
            for (int i = 0; i < ocs.size(); i++) {
                BankSource s = ocs.get(i);
                if (s == null || !s.isOcs()) {
                    continue;
                }
                s.normalize();
                if (s.name.isEmpty() || s.url.isEmpty()) {
                    continue;
                }
                if (wrote > 0) {
                    sb.append(',');
                }
                sb.append(s.toJson());
                wrote++;
                if (wrote >= MAX_OCS) {
                    break;
                }
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    // ==================== Context 包装 ====================

    static String readRaw(Context ctx) {
        if (ctx == null) {
            return null;
        }
        return BankStore.readText(fileOf(ctx));
    }

    static boolean aiEnabled(Context ctx) {
        return aiEnabled(readRaw(ctx));
    }

    static List<BankSource> listOcs(Context ctx) {
        return listOcs(readRaw(ctx));
    }

    static LocalCfg localCfg(Context ctx) {
        return localCfgOf(readRaw(ctx));
    }

    static boolean autoSaveEnabled(Context ctx) {
        return autoSaveEnabled(readRaw(ctx));
    }

    /** 只改 autoSave 段；ai / ocs / localOcs 原样保留。写盘后重写 index.json 并同步镜像（stamp 跟着变）。 */
    static void setAutoSaveEnabled(Context ctx, boolean on) {
        if (ctx == null) {
            return;
        }
        persistWith(ctx, aiEnabled(ctx), listOcs(ctx), localCfg(ctx), on);
    }

    /** 只改 localOcs 段（开关 / 端口 / useAi），ai 与 ocs 原样保留。 */
    static void setLocal(Context ctx, LocalCfg cfg) {
        if (ctx == null || cfg == null) {
            return;
        }
        persistWith(ctx, aiEnabled(ctx), listOcs(ctx), cfg);
    }

    static void setLocalEnabled(Context ctx, boolean enabled, int port) {
        LocalCfg c = localCfg(ctx);
        c.enabled = enabled;
        if (port > 0) {
            c.port = clampPort(port);
        }
        setLocal(ctx, c);
    }

    /** 内置 OCS 源的 URL 模板：GET 查询串里带 title / type / options 三个占位符。 */
    static String builtinUrl(int port) {
        int p = clampPort(port <= 0 ? LocalOcsServer.DEFAULT_PORT : port);
        return "http://" + LocalOcsServer.HOST + ":" + p
                + "/query?title=${title}&type=${type}&options=${options}";
    }

    /** 生成内置的「本地题库服务」OCS 源（answerPath=data.answer，GET，builtin=true）。 */
    static BankSource builtinSource(int port, boolean enabled) {
        BankSource s = new BankSource();
        s.type = BankSource.TYPE_OCS;
        s.name = BUILTIN_NAME;
        s.url = builtinUrl(port);
        s.method = "GET";
        s.headers = "";
        s.body = "";
        s.contentType = BankSource.DEFAULT_CONTENT_TYPE;
        s.answerPath = "data.answer";
        s.enabled = enabled;
        s.builtin = true;
        s.updatedAt = System.currentTimeMillis();
        s.normalize();
        return s;
    }

    /**
     * 加 / 更新内置的「本地题库服务」那条 OCS 源。
     *   开：enabled=true，URL 里的端口跟着实际端口走，放在 ocs[] 最前面（本地先查）；
     *   关：只把它 enabled=false，条目留着（用户自己建的源一律不动）。
     */
    static void ensureBuiltin(Context ctx, int port, boolean enabled) {
        if (ctx == null) {
            return;
        }
        List<BankSource> ocs = listOcs(ctx);
        int found = -1;
        for (int i = 0; i < ocs.size(); i++) {
            BankSource s = ocs.get(i);
            if (s.builtin || BUILTIN_NAME.equals(s.name)) {
                found = i;
                break;
            }
        }
        LocalCfg lc = localCfg(ctx);
        // port <= 0 表示「沿用当前端口」（关服务时不必知道实际端口）
        int usePort = clampPort(port > 0 ? port : lc.port);
        BankSource src = builtinSource(usePort, enabled);
        if (found >= 0) {
            ocs.set(found, src);
        } else {
            ocs.add(0, src);
        }
        lc.enabled = enabled;
        lc.port = usePort;
        persistWith(ctx, aiEnabled(ctx), ocs, lc);
    }

    /** 该条 OCS 源是不是内置的本地服务（按 builtin 标记或固定名字认）。 */
    static boolean isBuiltin(BankSource s) {
        return s != null && s.isOcs() && (s.builtin || BUILTIN_NAME.equals(s.name));
    }

    static void setAiEnabled(Context ctx, boolean on) {
        if (ctx == null) {
            return;
        }
        List<BankSource> ocs = listOcs(ctx);
        persist(ctx, on, ocs);
    }

    static void setOcsEnabled(Context ctx, String name, boolean on) {
        if (ctx == null) {
            return;
        }
        List<BankSource> ocs = listOcs(ctx);
        for (int i = 0; i < ocs.size(); i++) {
            if (ocs.get(i).name.equals(name)) {
                ocs.get(i).enabled = on;
                ocs.get(i).updatedAt = System.currentTimeMillis();
                persist(ctx, aiEnabled(ctx), ocs);
                return;
            }
        }
    }

    static void deleteOcs(Context ctx, String name) {
        if (ctx == null) {
            return;
        }
        List<BankSource> ocs = listOcs(ctx);
        List<BankSource> keep = new ArrayList<BankSource>();
        for (int i = 0; i < ocs.size(); i++) {
            if (!ocs.get(i).name.equals(name)) {
                keep.add(ocs.get(i));
            }
        }
        persist(ctx, aiEnabled(ctx), keep);
    }

    /** 新增 / 覆盖同名的一条 OCS 源。 */
    static void addOcs(Context ctx, BankSource src) {
        if (ctx == null || src == null) {
            return;
        }
        src.type = BankSource.TYPE_OCS;
        src.normalize();
        if (src.name.isEmpty() || src.url.isEmpty()) {
            return;
        }
        src.updatedAt = System.currentTimeMillis();
        List<BankSource> ocs = listOcs(ctx);
        boolean replaced = false;
        for (int i = 0; i < ocs.size(); i++) {
            if (ocs.get(i).name.equals(src.name)) {
                ocs.set(i, src);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            ocs.add(src);
        }
        persist(ctx, aiEnabled(ctx), ocs);
    }

    /** 调整 OCS 源的顺序（-1 上移 / +1 下移）。查询就是按这个顺序进行的。 */
    static void moveOcs(Context ctx, String name, int delta) {
        if (ctx == null || delta == 0) {
            return;
        }
        List<BankSource> ocs = listOcs(ctx);
        for (int i = 0; i < ocs.size(); i++) {
            if (!ocs.get(i).name.equals(name)) {
                continue;
            }
            int j = i + (delta < 0 ? -1 : 1);
            if (j < 0 || j >= ocs.size()) {
                return;
            }
            BankSource tmp = ocs.get(i);
            ocs.set(i, ocs.get(j));
            ocs.set(j, tmp);
            persist(ctx, aiEnabled(ctx), ocs);
            return;
        }
    }

    /** 按 id（name）找一条 OCS 源。 */
    static BankSource findOcs(Context ctx, String name) {
        List<BankSource> ocs = listOcs(ctx);
        for (int i = 0; i < ocs.size(); i++) {
            if (ocs.get(i).name.equals(name)) {
                return ocs.get(i);
            }
        }
        return null;
    }

    private static void persist(Context ctx, boolean ai, List<BankSource> ocs) {
        // localOcs 段（开关 / 端口 / useAi）不参与这些写操作，原样保留
        persistWith(ctx, ai, ocs, localCfg(ctx));
    }

    private static void persistWith(Context ctx, boolean ai, List<BankSource> ocs, LocalCfg local) {
        // autoSave 段不参与这些写操作，原样保留（改开关走 setAutoSaveEnabled）
        persistWith(ctx, ai, ocs, local, autoSaveEnabled(ctx));
    }

    private static void persistWith(Context ctx, boolean ai, List<BankSource> ocs, LocalCfg local,
                                    boolean autoSave) {
        BankStore.writeText(fileOf(ctx), build(ai, ocs, local, autoSave));
        // index.json 里那份带 type 的列表跟着一起刷
        BankStore.writeIndex(ctx, BankStore.listBanks(ctx));
        BankStore.syncMirror(ctx);
    }
}
