package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 职责：本地题库的索引与四级匹配（纯 Java，可被 JVM 单测直接调用）。
 *
 *   匹配顺序（命中即返回，同时给出命中级别）：
 *     ① exact    —— 题干归一化完全相等
 *     ② contains —— 一方包含另一方，且长度差 ≤ 较长一方的 30%（双方归一化长度 ≥ 6）
 *     ③ options  —— 选项归一化集合的交集 ≥ 2 个，且 交集/较大集合 ≥ 0.60
 *     ④ bigram   —— 题干 bigram Dice 系数 ≥ 0.82
 *   同一级里出现多个候选且答案不一致 → 视为歧义，跳到下一级（宁可问 LLM，也不猜）。
 *
 *   命中后把「库里的答案」翻译成「当前页面的选项字母」：
 *     库答案是字母 → 先按选项文本把库里的第 N 个选项映射到页面上的同名选项，映射失败再直接按字母用；
 *     库答案是文本 / 判断题的对错 → 找页面里文本相同的选项，返回它的字母。
 */
final class BankIndex {

    /** 第 4 级 bigram 阈值。 */
    static final double BIGRAM_THRESHOLD = BankText.BIGRAM_THRESHOLD;

    private static final String[] JUDGE_POS_CN = {"对", "正确", "是", "√"};
    private static final String[] JUDGE_NEG_CN = {"错", "错误", "否", "×"};
    private static final String[] JUDGE_POS_EN = {"t", "true", "yes", "y"};
    private static final String[] JUDGE_NEG_EN = {"f", "false", "no", "n"};

    static final class Entry {
        final String bank;
        final BankQuestion q;
        final String normStem;
        final List<String> normOpts;

        Entry(String bank, BankQuestion q) {
            this.bank = bank == null ? "" : bank;
            this.q = q;
            this.normStem = q == null ? "" : q.normStem();
            this.normOpts = q == null ? new ArrayList<String>() : q.normOptions();
        }
    }

    static final class Match {
        public final String answer;
        public final String level;
        public final String bank;
        public final String stem;
        public final double score;

        Match(String answer, String level, String bank, String stem, double score) {
            this.answer = answer == null ? "" : answer;
            this.level = level == null ? "" : level;
            this.bank = bank == null ? "" : bank;
            this.stem = stem == null ? "" : stem;
            this.score = score;
        }
    }

    private final List<Entry> entries = new ArrayList<Entry>();
    private final Map<String, List<Entry>> exact = new HashMap<String, List<Entry>>();

    /**
     * 「AI 模型作答」开关（来源列表里那一项的勾选状态）。
     * 默认 true = 老行为（本地 / 在线都没命中就问模型）；用户取消勾选后为 false，答题链路一律跳过模型。
     */
    boolean aiEnabled = true;
    /** 「答题自动入库」开关（sources.json 的 autoSave.enabled，默认 true）。 */
    boolean autoSave = true;
    /** 配置里启用的在线题库源（OCS），按保存顺序；查题按这个顺序逐条 HTTP 查。 */
    final List<BankSource> ocs = new ArrayList<BankSource>();
    /** 这份索引里有几个库（合并 JSON 的 banks 数组长度）；本地 OCS 的 /health 用它报 banks。 */
    int bankCount = 0;

    void clear() {
        entries.clear();
        exact.clear();
        bankCount = 0;
    }

    int size() {
        return entries.size();
    }

    void add(String bank, BankQuestion q) {
        if (q == null || !q.valid()) {
            return;
        }
        Entry e = new Entry(bank, q);
        if (e.normStem.isEmpty()) {
            return;
        }
        entries.add(e);
        List<Entry> list = exact.get(e.normStem);
        if (list == null) {
            list = new ArrayList<Entry>();
            exact.put(e.normStem, list);
        }
        list.add(e);
    }

    void addAll(String bank, List<BankQuestion> list) {
        if (list == null) {
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            add(bank, list.get(i));
        }
    }

    // ==================== 查题 ====================

    /**
     * @param pageStem    页面上的题干（原始文本，内部自己归一化）
     * @param pageOptions 页面上的选项文本（按页面顺序，0=A；没有选项传 null / 空表）
     */
    Match lookup(String pageStem, List<String> pageOptions) {
        String ns = BankText.normalize(pageStem);
        if (ns.isEmpty()) {
            return null;
        }
        List<String> pageCanon = new ArrayList<String>();
        if (pageOptions != null) {
            for (int i = 0; i < pageOptions.size(); i++) {
                String c = BankText.canonicalOption(pageOptions.get(i));
                if (!c.isEmpty()) {
                    pageCanon.add(c);
                }
            }
        }

        // ① 精确
        List<Entry> hits = exact.get(ns);
        if (hits != null && !hits.isEmpty()) {
            Match m = pick(hits, "exact", pageCanon, 1.0d);
            if (m != null) {
                return m;
            }
        }

        // ② 包含（长度差 ≤ 30%）
        List<Entry> contains = new ArrayList<Entry>();
        int bestDiff = Integer.MAX_VALUE;
        if (ns.length() >= BankText.CONTAINS_MIN_LEN) {
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.normStem.length() < BankText.CONTAINS_MIN_LEN) {
                    continue;
                }
                if (!containsWithin(ns, e.normStem)) {
                    continue;
                }
                int diff = Math.abs(ns.length() - e.normStem.length());
                int longer = Math.max(ns.length(), e.normStem.length());
                if (longer <= 0 || (diff / (double) longer) > BankText.CONTAINS_MAX_LEN_DIFF) {
                    continue;
                }
                if (diff < bestDiff) {
                    bestDiff = diff;
                    contains.clear();
                    contains.add(e);
                } else if (diff == bestDiff) {
                    contains.add(e);
                }
            }
        }
        if (!contains.isEmpty()) {
            double score = 1.0d - (bestDiff / (double) Math.max(ns.length(), 1));
            Match m = pick(contains, "contains", pageCanon, score);
            if (m != null) {
                return m;
            }
        }

        // ③ 选项集合交集
        if (pageCanon.size() >= BankText.OPTION_MIN_SHARED) {
            Set<String> ps = new HashSet<String>(pageCanon);
            List<Entry> best = new ArrayList<Entry>();
            double bestOverlap = 0.0d;
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.normOpts.size() < BankText.OPTION_MIN_SHARED) {
                    continue;
                }
                Set<String> es = new HashSet<String>(e.normOpts);
                int shared = 0;
                for (String s : es) {
                    if (ps.contains(s)) {
                        shared++;
                    }
                }
                if (shared < BankText.OPTION_MIN_SHARED) {
                    continue;
                }
                double overlap = shared / (double) Math.max(ps.size(), es.size());
                if (overlap < BankText.OPTION_MIN_OVERLAP) {
                    continue;
                }
                if (overlap > bestOverlap) {
                    bestOverlap = overlap;
                    best.clear();
                    best.add(e);
                } else if (overlap == bestOverlap) {
                    best.add(e);
                }
            }
            if (!best.isEmpty()) {
                Match m = pick(best, "options", pageCanon, bestOverlap);
                if (m != null) {
                    return m;
                }
            }
        }

        // ④ bigram
        List<Entry> fuzzy = new ArrayList<Entry>();
        double bestSim = 0.0d;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (e.normStem.length() < 4) {
                continue;
            }
            double sim = BankText.bigramSimilarity(ns, e.normStem);
            if (sim < BIGRAM_THRESHOLD) {
                continue;
            }
            if (sim > bestSim) {
                bestSim = sim;
                fuzzy.clear();
                fuzzy.add(e);
            } else if (sim == bestSim) {
                fuzzy.add(e);
            }
        }
        if (!fuzzy.isEmpty()) {
            Match m = pick(fuzzy, "bigram", pageCanon, bestSim);
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    private static boolean containsWithin(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        return a.contains(b) || b.contains(a);
    }

    /** 同一级候选里挑答案：全部一致才返回，出现分歧返回 null（交给下一级）。 */
    private Match pick(List<Entry> cands, String level, List<String> pageCanon, double score) {
        String answer = null;
        Entry chosen = null;
        for (int i = 0; i < cands.size(); i++) {
            Entry e = cands.get(i);
            String a = resolve(e, pageCanon);
            if (a == null || a.isEmpty()) {
                continue;
            }
            if (answer == null) {
                answer = a;
                chosen = e;
            } else if (!answer.equals(a)) {
                return null;
            }
        }
        if (answer == null || chosen == null) {
            return null;
        }
        return new Match(answer, level, chosen.bank, chosen.q.stem, score);
    }

    // ==================== 答案落地（库答案 → 页面字母） ====================

    static String resolve(Entry e, List<String> pageCanon) {
        String ans = e.q == null || e.q.answer == null ? "" : e.q.answer.trim();
        if (ans.isEmpty()) {
            return "";
        }
        if (pageCanon == null || pageCanon.isEmpty()) {
            // 填空 / 简答 / 页面上没有选项 → 原样交回去
            return ans;
        }
        // 判断题：先按「对 / 错」映射到页面上的正确 / 错误选项
        String jv = BankText.judgeValue(ans);
        if (jv.isEmpty() && "judge".equals(e.q.type)) {
            jv = judgeFromTF(ans);
        }
        if (!jv.isEmpty() && "judge".equals(e.q.type)) {
            String l = judgeLetter(jv, pageCanon);
            if (!l.isEmpty()) {
                return l;
            }
        }
        if (!jv.isEmpty() && !isLetterAnswer(ans)) {
            String l = judgeLetter(jv, pageCanon);
            if (!l.isEmpty()) {
                return l;
            }
        }
        String letters = isLetterAnswer(ans) ? BankText.lettersOf(ans) : "";
        if (!letters.isEmpty()) {
            // 按选项文本把库里的第 N 个选项映射到页面上同名选项
            StringBuilder sb = new StringBuilder();
            boolean mapped = true;
            for (int i = 0; i < letters.length(); i++) {
                char c = letters.charAt(i);
                int idx = c - 'A';
                String text = idx >= 0 && idx < e.normOpts.size() ? e.normOpts.get(idx) : "";
                String pl = text.isEmpty() ? "" : findLetter(text, pageCanon);
                if (pl.isEmpty()) {
                    mapped = false;
                    break;
                }
                if (sb.indexOf(pl) < 0) {
                    sb.append(pl);
                }
            }
            if (mapped && sb.length() > 0) {
                return sortLetters(sb.toString());
            }
            // 库里没写选项内容 → 直接按字母用（页面选项够多才敢用）
            boolean inRange = true;
            for (int i = 0; i < letters.length(); i++) {
                if (letters.charAt(i) - 'A' >= pageCanon.size()) {
                    inRange = false;
                }
            }
            return inRange ? letters : "";
        }
        // 非字母答案：按文本找页面选项
        if (!jv.isEmpty()) {
            String l = judgeLetter(jv, pageCanon);
            if (!l.isEmpty()) {
                return l;
            }
        }
        String ca = BankText.canonicalOption(ans);
        if (!ca.isEmpty()) {
            String l = findLetter(ca, pageCanon);
            if (!l.isEmpty()) {
                return l;
            }
        }
        return ans;
    }

    /** 判断题答案写成 T / F（或 true / false）时也认。 */
    private static String judgeFromTF(String ans) {
        String t = BankText.normalize(ans);
        if (t.isEmpty()) {
            return "";
        }
        if ("t".equals(t) || "true".equals(t) || "yes".equals(t) || "y".equals(t)) {
            return "对";
        }
        if ("f".equals(t) || "false".equals(t) || "no".equals(t) || "n".equals(t)) {
            return "错";
        }
        return "";
    }

    private static boolean isLetterAnswer(String ans) {
        String t = BankText.toHalfWidth(ans).trim().toUpperCase(java.util.Locale.ROOT);
        if (t.isEmpty()) {
            return false;
        }
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= 'A' && c <= 'H') || c == ' ' || c == ',' || c == '、' || c == '/'
                    || c == ';' || c == '-' || c == '|';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String findLetter(String canonText, List<String> pageCanon) {
        if (canonText == null || canonText.isEmpty()) {
            return "";
        }
        int bestIdx = -1;
        double bestScore = 0.0d;
        for (int i = 0; i < pageCanon.size(); i++) {
            String p = pageCanon.get(i);
            if (p.isEmpty()) {
                continue;
            }
            if (p.equals(canonText)) {
                return letterOf(i);
            }
            if (p.contains(canonText) || canonText.contains(p)) {
                double score = Math.min(p.length(), canonText.length())
                        / (double) Math.max(p.length(), canonText.length());
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = i;
                }
            }
        }
        if (bestIdx >= 0 && bestScore >= 0.6d) {
            return letterOf(bestIdx);
        }
        return "";
    }

    private static String judgeLetter(String jv, List<String> pageCanon) {
        boolean wantTrue = "对".equals(jv);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < pageCanon.size(); i++) {
                String p = pageCanon.get(i);
                boolean pos = judgeHit(p, true);
                boolean neg = judgeHit(p, false);
                if (pass == 0) {
                    if (wantTrue && pos && !neg) {
                        return letterOf(i);
                    }
                    if (!wantTrue && neg && !pos) {
                        return letterOf(i);
                    }
                } else {
                    if (wantTrue ? pos : neg) {
                        return letterOf(i);
                    }
                }
            }
        }
        return "";
    }

    /** 选项文本是否表达了「对」或「错」。英文词要求全等，中文词允许包含。 */
    private static boolean judgeHit(String canonOption, boolean wantTrue) {
        String[] cn = wantTrue ? JUDGE_POS_CN : JUDGE_NEG_CN;
        String[] en = wantTrue ? JUDGE_POS_EN : JUDGE_NEG_EN;
        for (int i = 0; i < cn.length; i++) {
            if (canonOption.contains(cn[i])) {
                return true;
            }
        }
        for (int i = 0; i < en.length; i++) {
            if (canonOption.equals(en[i])) {
                return true;
            }
        }
        return false;
    }

    private static String letterOf(int index) {
        return index >= 0 && index < 26 ? String.valueOf((char) ('A' + index)) : "";
    }

    private static String sortLetters(String s) {
        char[] cs = s.toCharArray();
        java.util.Arrays.sort(cs);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cs.length; i++) {
            if (sb.indexOf(String.valueOf(cs[i])) < 0) {
                sb.append(cs[i]);
            }
        }
        return sb.toString();
    }

    // ==================== 合并题库 JSON ====================

    /**
     * 解析「合并题库」JSON（provider / 镜像里那份）：
     *   {"stamp":"...","banks":[{"name":"xxx","items":[{...},{...}]}]}
     */
    static BankIndex fromJson(String json) {
        Object root = MiniJson.parse(json);
        if (root == null) {
            return null;
        }
        Map<String, Object> m = MiniJson.asMap(root);
        if (m == null) {
            return null;
        }
        List<Object> banks = MiniJson.asList(m.get("banks"));
        if (banks == null) {
            return null;
        }
        BankIndex idx = new BankIndex();
        for (int i = 0; i < banks.size(); i++) {
            Map<String, Object> b = MiniJson.asMap(banks.get(i));
            if (b == null) {
                continue;
            }
            String name = MiniJson.pick(b, "name", "bank");
            List<BankQuestion> qs = BankQuestion.fromJsonList(b.get("items"));
            idx.addAll(name, qs);
            idx.bankCount++;
        }
        // 「AI 模型作答」开关 + 启用的在线题库源（OCS）
        Map<String, Object> ai = MiniJson.asMap(m.get("ai"));
        if (ai != null) {
            idx.aiEnabled = MiniJson.flag(ai.get("enabled"), true);
        }
        Map<String, Object> as = MiniJson.asMap(m.get("autoSave"));
        if (as != null) {
            idx.autoSave = MiniJson.flag(as.get("enabled"), true);
        }
        List<BankSource> oc = BankSource.listFromJson(m.get("ocs"));
        for (int i = 0; i < oc.size(); i++) {
            BankSource o = oc.get(i);
            if (o.isOcs() && o.enabled && !o.url.isEmpty()) {
                idx.ocs.add(o);
            }
        }
        return idx;
    }
}
