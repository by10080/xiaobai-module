package com.xiaobai.quiz;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 职责：本地题库的落盘存储（只在模块进程里用）。
 *   布局：
 *     filesDir/banks/index.json          所有库的元数据：{"banks":[{name,enabled,count,updatedAt}]}
 *     filesDir/banks/&lt;库名&gt;.json         单个库：{"name":..,"updatedAt":..,"items":[...]}
 *   上限：单库 32MB（MAX_BANK_BYTES），全部 64MB（MAX_TOTAL_BYTES）。
 *   写盘后同步一份到 Settings.Global 分片镜像（BankMirror），供读不到 provider 的目标进程兜底。
 */
final class BankStore {

    /** 单个题库文件上限 32MB。 */
    static final long MAX_BANK_BYTES = 32L * 1024 * 1024;
    /** 全部题库总上限 64MB。 */
    static final long MAX_TOTAL_BYTES = 64L * 1024 * 1024;
    static final String DIR = "banks";
    /** 答题自动入库的目标库名（每次作答成功后追加，按题干归一化去重）。 */
    static final String AUTO_BANK = "自动收藏";
    /** 「从答题历史生成题库」生成 / 合并的库名。 */
    static final String HISTORY_BANK = "答题历史";
    static final String INDEX_FILE = "index.json";

    /** 题库元数据。 */
    static final class BankMeta {
        public String name = "";
        public boolean enabled = true;
        public int count = 0;
        public long updatedAt = 0L;
    }

    private BankStore() {
    }

    // ==================== 路径 ====================

    static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), DIR);
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    static File indexFile(Context ctx) {
        return new File(dir(ctx), INDEX_FILE);
    }

    static File fileOf(Context ctx, String name) {
        return new File(dir(ctx), safeName(name) + ".json");
    }

    /** 库名 → 文件名：只留汉字/字母/数字/_/-，其余转下划线，长度 ≤ 40。 */
    static String safeName(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.toLowerCase(Locale.ROOT).endsWith(".json")) {
            t = t.substring(0, t.length() - 5);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < t.length() && sb.length() < 40; i++) {
            char c = t.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '_' || c == '-') {
                sb.append(c);
            } else if (c == ' ' || c == '.') {
                sb.append('_');
            }
        }
        String s = sb.toString();
        if (s.isEmpty() || "..".equals(s)) {
            s = "题库_" + System.currentTimeMillis();
        }
        return s;
    }

    // ==================== 索引 ====================

    static List<BankMeta> listBanks(Context ctx) {
        List<BankMeta> out = new ArrayList<BankMeta>();
        String json = readText(indexFile(ctx));
        if (json != null && !json.trim().isEmpty()) {
            Object root = MiniJson.parse(json);
            Map<String, Object> m = MiniJson.asMap(root);
            if (m != null) {
                List<Object> arr = MiniJson.asList(m.get("banks"));
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) {
                        Map<String, Object> b = MiniJson.asMap(arr.get(i));
                        if (b == null) {
                            continue;
                        }
                        BankMeta meta = new BankMeta();
                        meta.name = MiniJson.pick(b, "name");
                        meta.enabled = MiniJson.flag(b.get("enabled"), true);
                        meta.count = (int) MiniJson.number(b.get("count"), 0L);
                        meta.updatedAt = MiniJson.number(b.get("updatedAt"), 0L);
                        if (!meta.name.isEmpty()) {
                            out.add(meta);
                        }
                    }
                }
            }
        }
        if (out.isEmpty()) {
            // 索引丢了但库文件还在 → 按目录重建
            File[] files = dir(ctx).listFiles();
            if (files != null) {
                for (int i = 0; i < files.length; i++) {
                    String n = files[i].getName();
                    if (!n.endsWith(".json") || INDEX_FILE.equals(n)
                            || BankSources.FILE.equals(n)) {
                        continue;
                    }
                    BankMeta meta = new BankMeta();
                    meta.name = n.substring(0, n.length() - 5);
                    List<BankQuestion> qs = loadBankFile(files[i]);
                    meta.count = qs.size();
                    meta.updatedAt = files[i].lastModified();
                    meta.enabled = true;
                    if (meta.count > 0) {
                        out.add(meta);
                    }
                }
            }
            if (!out.isEmpty()) {
                writeIndex(ctx, out);
            }
        }
        return out;
    }

    static void writeIndex(Context ctx, List<BankMeta> metas) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"banks\":[");
        for (int i = 0; i < metas.size(); i++) {
            BankMeta m = metas.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":").append(MiniJson.quote(m.name))
                    .append(",\"type\":").append(MiniJson.quote(BankSource.TYPE_LOCAL))
                    .append(",\"enabled\":").append(m.enabled)
                    .append(",\"count\":").append(m.count)
                    .append(",\"updatedAt\":").append(m.updatedAt)
                    .append('}');
        }
        sb.append("],\"sources\":").append(sourcesIndexJson(ctx)).append('}');
        writeText(indexFile(ctx), sb.toString());
    }

    /**
     * index.json 里那份「全部来源」列表（带 type 标记）：
     *   AI 模型作答 + 在线题库源（本地库在 banks 数组里，type=local）。
     */
    private static String sourcesIndexJson(Context ctx) {
        List<BankSource> all = new ArrayList<BankSource>();
        all.add(BankSource.ai(BankSources.aiEnabled(ctx)));
        List<BankSource> ocs = BankSources.listOcs(ctx);
        for (int i = 0; i < ocs.size(); i++) {
            all.add(ocs.get(i));
        }
        return BankSource.jsonArray(all);
    }

    static BankMeta metaOf(List<BankMeta> list, String name) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).name.equals(name)) {
                return list.get(i);
            }
        }
        return null;
    }

    // ==================== 单个库 ====================

    static List<BankQuestion> loadBank(Context ctx, String name) {
        File f = fileOf(ctx, name);
        if (!f.exists()) {
            return new ArrayList<BankQuestion>();
        }
        return loadBankFile(f);
    }

    private static List<BankQuestion> loadBankFile(File f) {
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        String json = readText(f);
        if (json == null || json.trim().isEmpty()) {
            return out;
        }
        Object root = MiniJson.parse(json);
        Map<String, Object> m = MiniJson.asMap(root);
        if (m == null) {
            // 兼容「直接是一个数组」的文件
            out.addAll(BankQuestion.fromJsonList(root));
            return out;
        }
        out.addAll(BankQuestion.fromJsonList(m.get("items")));
        return out;
    }

    /**
     * 导入 / 新建：把 questions 写进名为 bankName 的库。
     * @param merge true = 与已有内容合并（按题干归一化去重）；false = 覆盖
     * @return 实际新增的条数（合并时已存在的会被跳过）
     */
    static int upsert(Context ctx, String bankName, List<BankQuestion> questions, boolean merge)
            throws Exception {
        String name = safeName(bankName);
        List<BankQuestion> incoming = BankParser.dedup(questions);
        if (incoming.isEmpty()) {
            throw new IllegalArgumentException("没有解析出任何题目（检查文件格式 / 表头）");
        }
        List<BankQuestion> existing = merge ? loadBank(ctx, name) : new ArrayList<BankQuestion>();
        List<BankQuestion> added = BankParser.onlyNew(existing, incoming);
        List<BankQuestion> all = new ArrayList<BankQuestion>(existing);
        all.addAll(added);

        long bytes = payloadBytes(all);
        long otherBytes = totalBytesExcept(ctx, name);
        if (bytes > MAX_BANK_BYTES) {
            throw new IllegalArgumentException("题库「" + name + "」超过 32MB 上限（"
                    + (bytes / 1048576) + "MB）");
        }
        if (bytes + otherBytes > MAX_TOTAL_BYTES) {
            throw new IllegalArgumentException("全部题库累计超过 64MB 上限，先删掉一些库再导入");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":").append(MiniJson.quote(name))
                .append(",\"updatedAt\":").append(System.currentTimeMillis())
                .append(",\"items\":").append(BankQuestion.toJsonList(all)).append('}');
        writeText(fileOf(ctx, name), sb.toString());

        List<BankMeta> metas = listBanks(ctx);
        BankMeta meta = metaOf(metas, name);
        if (meta == null) {
            meta = new BankMeta();
            meta.name = name;
            meta.enabled = true;
            metas.add(meta);
        }
        meta.count = all.size();
        meta.updatedAt = System.currentTimeMillis();
        writeIndex(ctx, metas);
        syncMirror(ctx);
        return added.size();
    }

    /** 单条新增（「新建一条」用）：返回 true = 真的加进去了，false = 同题干已存在。 */
    static boolean addOne(Context ctx, String bankName, BankQuestion q) throws Exception {
        if (q == null || !q.valid()) {
            throw new IllegalArgumentException("题干不能为空");
        }
        int added = upsert(ctx, bankName, java.util.Collections.singletonList(q), true);
        return added > 0;
    }

    /**
     * 合并追加（「自动收藏」/「答题历史」用，不抛异常、不因空输入报错）：
     *   先按题干归一化对 incoming 自身去重，再剔除 existing 里已有的（BankParser.onlyNew）。
     * @return int[]{added, skipped, total} 新增条数 / 跳过条数（归一化后重复的）/ 写后库内总数
     */
    static int[] appendMerged(Context ctx, String bankName, List<BankQuestion> incoming)
            throws Exception {
        String name = safeName(bankName);
        List<BankQuestion> deduped = BankParser.dedup(incoming);
        int skipped = incoming == null ? 0 : incoming.size() - deduped.size();
        if (deduped.isEmpty()) {
            return new int[]{0, skipped, loadBank(ctx, name).size()};
        }
        List<BankQuestion> existing = loadBank(ctx, name);
        List<BankQuestion> added = BankParser.onlyNew(existing, deduped);
        skipped += deduped.size() - added.size();
        if (added.isEmpty()) {
            return new int[]{0, skipped, existing.size()};
        }
        List<BankQuestion> all = new ArrayList<BankQuestion>(existing);
        all.addAll(added);

        long bytes = payloadBytes(all);
        long otherBytes = totalBytesExcept(ctx, name);
        if (bytes <= MAX_BANK_BYTES && bytes + otherBytes <= MAX_TOTAL_BYTES) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"name\":").append(MiniJson.quote(name))
                    .append(",\"updatedAt\":").append(System.currentTimeMillis())
                    .append(",\"items\":").append(BankQuestion.toJsonList(all)).append('}');
            writeText(fileOf(ctx, name), sb.toString());

            List<BankMeta> metas = listBanks(ctx);
            BankMeta meta = metaOf(metas, name);
            if (meta == null) {
                meta = new BankMeta();
                meta.name = name;
                meta.enabled = true;
                metas.add(meta);
            }
            meta.count = all.size();
            meta.updatedAt = System.currentTimeMillis();
            writeIndex(ctx, metas);
            syncMirror(ctx);
        }
        return new int[]{added.size(), skipped, all.size()};
    }

    /** 单条追加（自动收藏）：返回 true = 真的加进去了（同题干已存在返回 false）。 */
    static boolean appendOne(Context ctx, String bankName, BankQuestion q) {
        if (ctx == null || q == null || !q.valid()) {
            return false;
        }
        try {
            int[] r = appendMerged(ctx, bankName, java.util.Collections.singletonList(q));
            return r[0] > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    static void setEnabled(Context ctx, String name, boolean on) {
        List<BankMeta> metas = listBanks(ctx);
        BankMeta m = metaOf(metas, name);
        if (m == null) {
            return;
        }
        m.enabled = on;
        m.updatedAt = System.currentTimeMillis();
        writeIndex(ctx, metas);
        syncMirror(ctx);
    }

    static void deleteBank(Context ctx, String name) {
        List<BankMeta> metas = listBanks(ctx);
        BankMeta m = metaOf(metas, name);
        if (m != null) {
            metas.remove(m);
        }
        File f = fileOf(ctx, name);
        if (f.exists()) {
            f.delete();
        }
        writeIndex(ctx, metas);
        syncMirror(ctx);
    }

    static void clearAll(Context ctx) {
        List<BankMeta> metas = listBanks(ctx);
        for (int i = 0; i < metas.size(); i++) {
            File f = fileOf(ctx, metas.get(i).name);
            if (f.exists()) {
                f.delete();
            }
        }
        writeIndex(ctx, new ArrayList<BankMeta>());
        syncMirror(ctx);
    }

    // ==================== 体积统计 ====================

    static long totalBytes(Context ctx) {
        return totalBytesExcept(ctx, null);
    }

    private static long totalBytesExcept(Context ctx, String exceptName) {
        long sum = 0L;
        File[] files = dir(ctx).listFiles();
        if (files == null) {
            return 0L;
        }
        for (int i = 0; i < files.length; i++) {
            String n = files[i].getName();
            if (!n.endsWith(".json") || INDEX_FILE.equals(n)
                    || BankSources.FILE.equals(n)) {
                continue;
            }
            if (exceptName != null && n.equals(safeName(exceptName) + ".json")) {
                continue;
            }
            sum += files[i].length();
        }
        return sum;
    }

    private static long payloadBytes(List<BankQuestion> list) {
        return BankQuestion.toJsonList(list).getBytes(StandardCharsets.UTF_8).length;
    }

    // ==================== 导出 / 合并 JSON ====================

    /** 把选中的库拼成一份 JSON（provider 与镜像都用这一份）。 */
    static String mergedJson(Context ctx, boolean onlyEnabled) {
        List<BankMeta> metas = listBanks(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"stamp\":").append(MiniJson.quote(stamp(ctx)));
        boolean aiOn = BankSources.aiEnabled(ctx);
        sb.append(",\"ai\":{\"enabled\":").append(aiOn).append('}');
        sb.append(",\"autoSave\":{\"enabled\":").append(BankSources.autoSaveEnabled(ctx)).append('}');
        List<BankSource> ocs = BankSources.listOcs(ctx);
        List<BankSource> ocsOn = new ArrayList<BankSource>();
        for (int i = 0; i < ocs.size(); i++) {
            if (ocs.get(i).enabled) {
                ocsOn.add(ocs.get(i));
            }
        }
        sb.append(",\"ocs\":").append(BankSource.jsonArray(ocsOn));
        sb.append(",\"banks\":[");
        int wrote = 0;
        for (int i = 0; i < metas.size(); i++) {
            BankMeta m = metas.get(i);
            if (onlyEnabled && !m.enabled) {
                continue;
            }
            List<BankQuestion> qs = loadBank(ctx, m.name);
            if (qs.isEmpty()) {
                continue;
            }
            if (wrote > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":").append(MiniJson.quote(m.name))
                    .append(",\"items\":").append(BankQuestion.toJsonList(qs));
            sb.append('}');
            wrote++;
        }
        sb.append("]}");
        return sb.toString();
    }

    /** 版本戳：启用状态 + 条数 + 更新时间拼出来的指纹，变了就要重新加载。 */
    static String stamp(Context ctx) {
        List<BankMeta> metas = listBanks(ctx);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < metas.size(); i++) {
            BankMeta m = metas.get(i);
            sb.append(m.name).append(':').append(m.enabled ? '1' : '0')
                    .append(':').append(m.count).append(':').append(m.updatedAt).append(';');
        }
        sb.append("ai:").append(BankSources.aiEnabled(ctx) ? '1' : '0').append(';');
        // 「答题自动入库」开关也算进指纹：改了开关目标进程必须重拉配置（BankClient 按 stamp 缓存）
        sb.append("as:").append(BankSources.autoSaveEnabled(ctx) ? '1' : '0').append(';');
        List<BankSource> ocs = BankSources.listOcs(ctx);
        for (int i = 0; i < ocs.size(); i++) {
            BankSource o = ocs.get(i);
            sb.append("ocs:").append(o.name).append(':').append(o.enabled ? '1' : '0')
                    .append(':').append(o.url).append(':').append(o.method).append(':')
                    .append(o.headers).append(':').append(o.body).append(':')
                    .append(o.contentType).append(':').append(o.answerPath).append(';');
        }
        return Integer.toHexString(sb.toString().hashCode()) + "-" + metas.size()
                + "-" + (2 + ocs.size());
    }

    /** 导出全部（含未启用）供用户备份。 */
    static String exportAll(Context ctx) {
        return mergedJson(ctx, false);
    }

    // ==================== 镜像 ====================

    static void syncMirror(Context ctx) {
        try {
            BankMirror.write(ctx, mergedJson(ctx, true));
        } catch (Throwable ignored) {
        }
    }

    // ==================== 文件 IO ====================

    static String readText(File f) {
        if (f == null || !f.exists()) {
            return null;
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            long total = 0;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                total += n;
                if (total > MAX_TOTAL_BYTES * 2) {
                    break;
                }
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    static boolean writeText(File f, String text) {
        FileOutputStream out = null;
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            out = new FileOutputStream(f);
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            closeQuietly(out);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
