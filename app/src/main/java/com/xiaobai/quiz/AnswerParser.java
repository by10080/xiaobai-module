package com.xiaobai.quiz;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 纯 Java（不依赖 Android）的答案解析器 —— 1.5 新增，可直接用 javac + java 跑单测。
 *
 * 职责：
 *   answerBody(raw)      模型回复 → 答案正文（有「答案：/最终答案：」行就取那一行的尾巴，否则全文）
 *   collectLetters(...)  把**全部** A-H 字母 token 收全（ABD / A、B、D / A B D 都要收成 ABD）
 *   matchByText(...)     按选项正文命中（模型直接抄了选项文字时）
 *   judgeLetter(...)     判断题词映射（正确/错误/对/错/√/×/True/False）
 *   parseChoice(...)     上面三步的合成入口（先字母、再选项文本、最后判断词）
 *   contentHash(q)       题目内容指纹（与 qid 序号无关），用于 ANSWERED / SKIPPED 去重
 *   sameAnswer(a, b)     两句答案是否等值（去空白、大小写、多选字母排序）
 *   clamp(s, cap)        文本上限（题干 12000 / 选项 4000 / 整页 40000）
 *
 * 注意：这里**不做**任何「复核 / 第二次提问」流程，只负责把一次模型回复解析干净。
 */
final class AnswerParser {

    /** 题干 / 整页文本上限（与 assets/js/extract.js 的 CAP_* 保持一致）。 */
    static final int CAP_TITLE = 12000;
    static final int CAP_OPTION = 4000;
    static final int CAP_PAGE_TEXT = 40000;

    /** 「最终答案：X」「答案：X」这种一整行；取最后一行的尾巴。 */
    private static final Pattern ANSWER_LINE = Pattern.compile(
            "(?im)^[ \\t>*\\-#\\d.、)）\\[\\]【】*]*"
                    + "(?:最终答案|最后答案|正确答案|标准答案|答案)\\s*\\*{0,2}\\s*[:：]\\s*(.*)$");

    /** 开头的引导词（含 最终答案：/ 答案：/ 选项 等），只在解析字母前剥一次。 */
    private static final Pattern ANSWER_PREFIX = Pattern.compile(
            "(?i)^[ \\t>*\\-#\\d.、)）\\[\\]【】*]*"
                    + "(?:最终答案|最后答案|正确答案|标准答案|答案|选项|选择|answer|ans)"
                    + "\\s*\\*{0,2}\\s*[:：]?\\s*");

    private AnswerParser() {
    }

    // ==================== 工具 ====================

    static String clamp(String s, int cap) {
        if (s == null) {
            return "";
        }
        return s.length() > cap ? s.substring(0, cap) : s;
    }

    /** 全角 Ａ-Ｚ / ａ-ｚ 转半角，避免模型写「ＡＢＤ」解析不出来。 */
    static String fullWidthToAscii(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\uFF01' && c <= '\uFF5E') {
                sb.append((char) (c - 0xFEE0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ==================== 答案正文 ====================

    /**
     * 模型回复 → 答案正文。
     *   1) 去掉 ``` 围栏；
     *   2) 有「答案：」/「最终答案：」行 → 取最后一条的尾巴（再为空就退回全文）；
     *   3) 没有这种行 → 返回去掉围栏后的全文（保留多行：填空按行、简答原文都要用）。
     */
    static String answerBody(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (s.isEmpty()) {
            return "";
        }
        s = s.replaceAll("(?s)^```[a-zA-Z]*\\s*", "");
        s = s.replaceAll("(?s)```\\s*$", "").trim();
        Matcher m = ANSWER_LINE.matcher(s);
        String tail = null;
        while (m.find()) {
            tail = m.group(1);
        }
        if (tail != null) {
            String t = tail == null ? "" : tail.trim().replaceAll("^\\*{2}|\\*{2}$", "").trim();
            if (!t.isEmpty()) {
                return t;
            }
        }
        return s;
    }

    // ==================== 选项字母 ====================

    /**
     * 收集全部选项字母 token（多选必须收全，不能拿到第一个就 return）。
     *   "ABD" / "A、B、D" / "A B D" / "A,B,D" / "答案：A、B、D" 全部 → ABD。
     * 只保留 validLetters 里出现的字母（选项里没有的字母直接丢掉，防止把「A」以外的噪声当答案）。
     */
    static String collectLetters(String body, boolean multi, List<String> validLetters) {
        if (body == null) {
            return "";
        }
        String s = fullWidthToAscii(body).toUpperCase(Locale.ROOT);
        s = ANSWER_PREFIX.matcher(s).replaceFirst("");
        LinkedHashSet<Character> out = new LinkedHashSet<Character>();
        Matcher m = Pattern.compile("[A-Za-z]+").matcher(s);
        while (m.find()) {
            String tok = m.group().toUpperCase(Locale.ROOT);
            if (tok.length() > 8) {
                continue;
            }
            // 整词必须是 A-H 组成的（ABOUT / Apple 这类英文单词直接丢掉，别误判成选项）
            boolean allAH = true;
            for (int i = 0; i < tok.length(); i++) {
                char c = tok.charAt(i);
                if (c < 'A' || c > 'H') {
                    allAH = false;
                    break;
                }
            }
            if (!allAH) {
                continue;
            }
            // 选项里没有的字母逐个丢掉（ABF 而选项只有 A-E → AB）
            for (int i = 0; i < tok.length(); i++) {
                char c = tok.charAt(i);
                if (validLetters != null && !validLetters.isEmpty()
                        && !containsLetter(validLetters, c)) {
                    continue;
                }
                out.add(Character.valueOf(c));
            }
        }
        if (out.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Character c : out) {
            sb.append(c.charValue());
        }
        if (!multi) {
            return String.valueOf(sb.charAt(0));
        }
        return sb.toString();
    }

    private static boolean containsLetter(List<String> letters, char c) {
        String one = String.valueOf(c);
        for (int i = 0; i < letters.size(); i++) {
            String l = letters.get(i);
            if (l != null && l.trim().equalsIgnoreCase(one)) {
                return true;
            }
        }
        return false;
    }

    /** 模型把选项正文抄回来了（比如直接答「正确」或整段选项文字）→ 反查字母。 */
    static String matchByText(String body, List<String> letters, List<String> texts, boolean multi) {
        if (body == null || letters == null || texts == null) {
            return "";
        }
        String norm = fullWidthToAscii(body).toUpperCase(Locale.ROOT).replaceAll("\\s+", "");
        if (norm.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < texts.size() && i < letters.size(); i++) {
            String t = texts.get(i);
            if (t == null) {
                continue;
            }
            String nt = fullWidthToAscii(t).toUpperCase(Locale.ROOT).replaceAll("\\s+", "");
            // 选项文字去掉行首字母前缀再比对
            nt = nt.replaceFirst("^[A-H][\\.、:：\\．]?", "");
            if (nt.isEmpty()) {
                continue;
            }
            // 单字选项（如「对」「错」「乙」）只在整句正好等于它时命中，避免长句里误命中
            boolean hit = nt.length() < 2 ? norm.equals(nt) : norm.contains(nt);
            if (hit && sb.indexOf(letters.get(i)) < 0) {
                sb.append(letters.get(i));
            }
        }
        if (sb.length() == 0) {
            return "";
        }
        return multi ? sb.toString() : String.valueOf(sb.charAt(0));
    }

    // ==================== 判断题词映射 ====================

    private static int findOptionByWords(List<String> texts, String[] words) {
        if (texts == null) {
            return -1;
        }
        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i);
            if (t == null) {
                continue;
            }
            String up = fullWidthToAscii(t).toUpperCase(Locale.ROOT).replaceAll("\\s+", "");
            up = up.replaceFirst("^[A-H][\\.、:：\\．]?", "");
            if (up.length() > 8) {
                continue;
            }
            for (int w = 0; w < words.length; w++) {
                if (up.contains(words[w])) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 正确/错误/对/错/√/×/True/False → 该选项的字母。 */
    static String judgeLetter(String body, List<String> letters, List<String> texts) {
        if (body == null || letters == null || texts == null) {
            return "";
        }
        String s = fullWidthToAscii(body).toUpperCase(Locale.ROOT).replaceAll("\\s+", "");
        s = ANSWER_PREFIX.matcher(s).replaceFirst("");
        int yesIdx = findOptionByWords(texts, new String[]{"正确", "对", "√", "TRUE", "是"});
        int noIdx = findOptionByWords(texts, new String[]{"错误", "错", "×", "FALSE", "否"});
        boolean negative = s.contains("不正确") || s.contains("不对") || s.contains("错误")
                || s.contains("错") || s.contains("×") || s.contains("FALSE")
                || s.contains("否") || s.equals("F") || s.equals("0");
        boolean positive = s.contains("正确") || s.contains("对") || s.contains("√")
                || s.contains("TRUE") || s.equals("T") || s.equals("1") || s.equals("是");
        if (negative && noIdx >= 0 && noIdx < letters.size()) {
            return letters.get(noIdx);
        }
        if (positive && yesIdx >= 0 && yesIdx < letters.size()) {
            return letters.get(yesIdx);
        }
        return "";
    }

    // ==================== 合成入口 ====================

    /**
     * 选择题答案解析：先按字母 token（收全），再按选项文本，最后判断题词映射。
     * 返回 "" 表示这次回复里读不出答案（调用方应跳过该题，不乱点）。
     */
    static String parseChoice(String raw, List<String> letters, List<String> texts,
                              boolean multi, boolean judge) {
        String body = answerBody(raw);
        String got = collectLetters(body, multi, letters);
        if (!got.isEmpty()) {
            return got;
        }
        // 判断题先走词映射（「不正确」不能被「正确」这个选项文字抢先命中）
        if (judge) {
            got = judgeLetter(body, letters, texts);
            if (!got.isEmpty()) {
                return got;
            }
        }
        got = matchByText(body, letters, texts, multi);
        if (!got.isEmpty()) {
            return got;
        }
        return "";
    }

    // ==================== 去重指纹 / 等值比较 ====================

    /**
     * 题目内容指纹：只跟「题干 + 选项」有关，与 qid 里的题序号无关。
     * 同一页重复抽取到同一道题 → 指纹相同 → ANSWERED / SKIPPED 能命中，不会重复答。
     */
    static String contentHash(Question q) {
        if (q == null) {
            return "";
        }
        String title = q.title == null ? "" : q.title.replaceAll("\\s+", "");
        StringBuilder opts = new StringBuilder();
        if (q.options != null) {
            for (int i = 0; i < q.options.size(); i++) {
                Question.Option o = q.options.get(i);
                if (o == null) {
                    continue;
                }
                opts.append('|').append(o.letter == null ? "" : o.letter)
                        .append('=')
                        .append(o.text == null ? "" : o.text.replaceAll("\\s+", ""));
            }
        }
        return Integer.toHexString(title.hashCode()) + "-" + Integer.toHexString(opts.toString().hashCode());
    }

    /** 两句答案是否等值（去空白、大小写；都是字母时按字母排序比较）。 */
    static boolean sameAnswer(String a, String b) {
        String x = norm(a);
        String y = norm(b);
        if (x.isEmpty() || y.isEmpty()) {
            return false;
        }
        if (x.equals(y)) {
            return true;
        }
        String lx = letterSet(x);
        String ly = letterSet(y);
        if (lx != null && ly != null) {
            return lx.equals(ly);
        }
        return false;
    }

    /** 只保留 A-H 字母后排序返回；含有 A-H 以外的字符（把分隔符去掉后）就返回 null。 */
    private static String letterSet(String x) {
        String stripped = x.replaceAll("[,，、;；/|.。+和与及]", "");
        if (stripped.isEmpty() || !isLetters(stripped)) {
            return null;
        }
        return sortLetters(stripped);
    }

    private static String norm(String s) {
        return s == null ? "" : fullWidthToAscii(s).replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    private static boolean isLetters(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'A' || c > 'H') {
                return false;
            }
        }
        return true;
    }

    private static String sortLetters(String s) {
        char[] cs = s.toCharArray();
        java.util.Arrays.sort(cs);
        return new String(cs);
    }
}
