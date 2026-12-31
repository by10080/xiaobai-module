package com.xiaobai.quiz;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 职责：题库的文本归一化 / 相似度 / 题型判定（纯 Java，供 JVM 单测直接调用）。
 *   归一化规则（四级匹配的公共前置）：
 *     全角→半角（含 ４１００ → 4100）、去题号（1. / 1、 / (1) / （1） / 第1题 / ①）、
 *     去空白、去标点、小写。
 *   选项归一化额外去掉选项标签（A. / A、 / A) / (A) / A：）。
 */
final class BankText {

    /** bigram 相似度阈值（第 4 级匹配）。 */
    static final double BIGRAM_THRESHOLD = 0.82;
    /** 第 3 级选项集合的最小交集元素个数。 */
    static final int OPTION_MIN_SHARED = 2;
    /** 第 3 级选项集合的重合度下限（交集 / 较大集合）。 */
    static final double OPTION_MIN_OVERLAP = 0.60;
    /** 第 2 级包含匹配：双方归一化长度下限。 */
    static final int CONTAINS_MIN_LEN = 6;
    /** 第 2 级包含匹配：长度差上限（相对较长一方）。 */
    static final double CONTAINS_MAX_LEN_DIFF = 0.30;

    private static final String[] TYPE_WORDS = {
            "single", "multi", "judge", "fill", "essay"
    };

    private BankText() {
    }

    // ==================== 归一化 ====================

    /** 全角 → 半角（U+FF01..U+FF5E 平移 0xFEE0，U+3000 空格）。 */
    static String toHalfWidth(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0xFF01 && c <= 0xFF5E) {
                sb.append((char) (c - 0xFEE0));
            } else if (c == 0x3000) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 去掉开头的题号：1. / 1、 / 1) / (1) / （1） / 第1题 / ① 等，可连续剥多层。原文（含全角标点）保持不变。 */
    static String stripNumbering(String s) {
        if (s == null) {
            return "";
        }
        String orig = s.trim();
        String half = toHalfWidth(orig); // 逐字符 1:1 映射，索引与 orig 对齐
        int cut = 0;
        for (int guard = 0; guard < 8; guard++) {
            int n = prefixLength(half.substring(cut));
            if (n <= 0) {
                break;
            }
            cut += n;
        }
        if (cut >= orig.length()) {
            return "";
        }
        return orig.substring(cut);
    }

    /** 半角文本里「开头题号 + 其后的空白」占多少字符；没有题号就返回前导空白数。 */
    private static int prefixLength(String t) {
        int i = 0;
        while (i < t.length() && t.charAt(i) == ' ') {
            i++;
        }
        if (i >= t.length()) {
            return i; // 全是空白
        }
        char first = t.charAt(i);
        // 圈码 ①..⑳ / ⑴..⒇ 等
        if (isCircled(first)) {
            return i + 1;
        }
        // 第 N 题 / 第 N 问
        if (first == '第') {
            int p = i + 1;
            while (p < t.length() && (Character.isDigit(t.charAt(p)) || t.charAt(p) == '.')) {
                p++;
            }
            if (p > i + 1) {
                int q = p;
                while (q < t.length() && t.charAt(q) == ' ') {
                    q++;
                }
                if (q < t.length() && (t.charAt(q) == '题' || t.charAt(q) == '问' || t.charAt(q) == '、')) {
                    return q + 1;
                }
            }
            return i;
        }
        // (1) / （1） / [1] / 【1】
        if (first == '(' || first == '[' || first == '【') {
            int p = i + 1;
            while (p < t.length() && (Character.isDigit(t.charAt(p)) || t.charAt(p) == '.')) {
                p++;
            }
            if (p > i + 1 && p < t.length()
                    && (t.charAt(p) == ')' || t.charAt(p) == ']' || t.charAt(p) == '】')
                    && p + 1 < t.length()) {
                return p + 1;
            }
            return i;
        }
        // 1. / 1、 / 1) / 1． / 1：
        int p = i;
        while (p < t.length() && Character.isDigit(t.charAt(p))) {
            p++;
        }
        if (p > i && p + 1 < t.length()) {
            char sep = t.charAt(p);
            if (sep == '.' || sep == '、' || sep == ')' || sep == ',' || sep == ':' || sep == '。') {
                // 1.5 这种小数不当作题号：后面紧跟数字就放过
                boolean decimal = sep == '.' && Character.isDigit(t.charAt(p + 1));
                if (!decimal) {
                    return p + 1;
                }
            }
        }
        return i;
    }

    private static boolean isCircled(char c) {
        return (c >= 0x2460 && c <= 0x2473) || (c >= 0x2474 && c <= 0x2487)
                || (c >= 0x3251 && c <= 0x325F) || (c >= 0x32B1 && c <= 0x32BF);
    }

    /** 题干归一化：去题号 + 去空白 + 去标点 + 小写（只留字母/数字/汉字）。 */
    static String normalize(String s) {
        if (s == null) {
            return "";
        }
        String t = toHalfWidth(stripNumbering(s)); // 题号按半角认，产物也统一成半角
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
            // 空白与标点一律丢弃
        }
        return sb.toString();
    }

    /** 选项归一化：先剥掉 A. / A、 / A) / (A) / A： 这类标签，再走题干归一化。 */
    static String canonicalOption(String s) {
        if (s == null) {
            return "";
        }
        String t = toHalfWidth(s).trim();
        // 去掉前缀标签：允许 (A) / （A） / A. / A、 / A) / A: / A．
        int p = 0;
        if (p < t.length() && (t.charAt(p) == '(' || t.charAt(p) == '[' || t.charAt(p) == '【')) {
            p++;
        }
        if (p < t.length() && isOptionLetter(t.charAt(p))) {
            int q = p + 1;
            if (q < t.length() && isOptionSeparator(t.charAt(q))) {
                int r = q + 1;
                if (q + 1 < t.length() && (t.charAt(q) == ')' || t.charAt(q) == ']' || t.charAt(q) == '】')) {
                    r = q + 1;
                }
                return normalize(t.substring(r));
            }
            // "A xx" 空格分隔的写法（仅当后面确实有内容）
            if (q < t.length() && t.charAt(q) == ' ') {
                String rest = t.substring(q + 1).trim();
                if (!rest.isEmpty()) {
                    return normalize(rest);
                }
            }
        }
        return normalize(t);
    }

    private static boolean isOptionLetter(char c) {
        return (c >= 'A' && c <= 'H') || (c >= 'a' && c <= 'h');
    }

    private static boolean isOptionSeparator(char c) {
        return c == '.' || c == '、' || c == ')' || c == ':' || c == '．' || c == '）' || c == ']' || c == '】';
    }

    // ==================== 相似度 ====================

    static Set<String> bigrams(String s) {
        Set<String> set = new HashSet<String>();
        if (s == null) {
            return set;
        }
        for (int i = 0; i + 1 < s.length(); i++) {
            set.add(s.substring(i, i + 2));
        }
        return set;
    }

    /** Dice 系数：2 * |A ∩ B| / (|A| + |B|)，输入应是已归一化的文本。 */
    static double bigramSimilarity(String a, String b) {
        if (a == null || b == null) {
            return 0.0d;
        }
        if (a.equals(b)) {
            return a.length() == 0 ? 0.0d : 1.0d;
        }
        if (a.length() < 2 || b.length() < 2) {
            return 0.0d;
        }
        Set<String> sa = bigrams(a);
        Set<String> sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) {
            return 0.0d;
        }
        int shared = 0;
        for (String g : sa) {
            if (sb.contains(g)) {
                shared++;
            }
        }
        return (2.0d * shared) / (sa.size() + sb.size());
    }

    // ==================== 题型 ====================

    /** 把输入里的题型词归一成 single / multi / judge / fill / essay；认不出返回 ""。 */
    static String normalizeType(String raw) {
        if (raw == null) {
            return "";
        }
        String t = normalize(raw);
        if (t.isEmpty()) {
            return "";
        }
        if (t.contains("多选") || t.contains("多项") || t.contains("不定项") || t.contains("multi")) {
            return "multi";
        }
        if (t.contains("单选") || t.contains("单项") || t.contains("single") || t.equals("choice")) {
            return "single";
        }
        if (t.contains("判断") || t.contains("对错") || t.equals("judge") || t.equals("tf")
                || t.equals("truefalse")) {
            return "judge";
        }
        if (t.contains("填空") || t.equals("fill") || t.equals("blank") || t.equals("blankfill")) {
            return "fill";
        }
        if (t.contains("简答") || t.contains("问答") || t.contains("论述") || t.contains("名词解释")
                || t.equals("essay") || t.equals("answer")) {
            return "essay";
        }
        for (int i = 0; i < TYPE_WORDS.length; i++) {
            if (t.equals(TYPE_WORDS[i])) {
                return TYPE_WORDS[i];
            }
        }
        return "";
    }

    private static final String[] JUDGE_TRUE = {"对", "正确", "是", "√", "t", "true", "yes", "y"};
    private static final String[] JUDGE_FALSE = {"错", "错误", "否", "×", "x", "false", "no", "n"};

    /** 判断题答案归一成 "对" / "错"；认不出返回 ""。√ × 这类符号在归一化时会被当标点丢掉，所以先按原文判。 */
    static String judgeValue(String answer) {
        if (answer == null) {
            return "";
        }
        String raw = toHalfWidth(answer).trim();
        if (raw.isEmpty()) {
            return "";
        }
        if (raw.indexOf('√') >= 0 || raw.indexOf('✓') >= 0 || raw.indexOf('✔') >= 0) {
            return "对";
        }
        if (raw.indexOf('×') >= 0 || raw.indexOf('✗') >= 0 || raw.indexOf('✘') >= 0) {
            return "错";
        }
        String t = BankText.normalize(answer);
        if (t.isEmpty()) {
            return "";
        }
        for (int i = 0; i < JUDGE_TRUE.length; i++) {
            if (t.equals(JUDGE_TRUE[i])) {
                return "对";
            }
            if (t.equals(JUDGE_FALSE[i])) {
                return "错";
            }
        }
        return "";
    }

    /** 根据「显式题型 / 选项数 / 答案形态」推断题型。 */
    static String inferType(String rawType, List<String> options, String answer) {
        String t = normalizeType(rawType);
        if (!t.isEmpty()) {
            return t;
        }
        String ans = answer == null ? "" : answer.trim();
        String letters = BankText.lettersOf(ans);
        int optCount = options == null ? 0 : options.size();
        if (optCount == 0) {
            return letters.isEmpty() ? "fill" : "single";
        }
        if (letters.length() > 1) {
            return "multi";
        }
        if (!judgeValue(ans).isEmpty() && optCount == 2) {
            return "judge";
        }
        return "single";
    }

    /**
     * 答案里的选项字母：支持 "A" / "AB" / "A B" / "A,B" / "A、B"；
     * 不符合「纯字母组合」的返回 ""。
     */
    static String lettersOf(String answer) {
        if (answer == null) {
            return "";
        }
        String up = toHalfWidth(answer).trim().toUpperCase(Locale.ROOT);
        if (up.isEmpty() || up.length() > 32) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        boolean any = false;
        for (int i = 0; i < up.length(); i++) {
            char c = up.charAt(i);
            if (c >= 'A' && c <= 'H') {
                if (sb.indexOf(String.valueOf(c)) < 0) {
                    sb.append(c);
                }
                any = true;
            } else if (c == ' ' || c == ',' || c == '、' || c == '/' || c == ';' || c == '-' || c == '|') {
                // 分隔符跳过
            } else {
                return "";
            }
        }
        if (!any) {
            return "";
        }
        char[] cs = sb.toString().toCharArray();
        java.util.Arrays.sort(cs);
        return new String(cs);
    }
}
