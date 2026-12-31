package com.xiaobai.quiz;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 职责：答题记录的一行文本格式（目标进程写、模块进程读）。
 *   格式： 答题记录|<时间>|<类型>|<题目>|<答案>|<解析>
 *   竖线被替换为全角｜，换行替换为空格，保证一行一条、可切分。
 */
final class AnswerLog {

    static final String PREFIX = "答题记录|";

    static final class Entry {
        final String time;
        final String type;
        final String question;
        final String answer;
        final String explanation;

        Entry(String time, String type, String question, String answer, String explanation) {
            this.time = time == null ? "" : time;
            this.type = type == null ? "" : type;
            this.question = question == null ? "" : question;
            this.answer = answer == null ? "" : answer;
            this.explanation = explanation == null ? "" : explanation;
        }

        String key() {
            return time + "\u0001" + type + "\u0001" + question + "\u0001" + answer;
        }

        String raw() {
            return formatEntry(time, type, question, answer, explanation);
        }
    }

    private AnswerLog() {
    }

    /** 各字段的字符上限（切分靠 | ，全角化后单行安全）。题干放到 1200 是为了长材料题在日志里还能看出是哪道。 */
    static final int MAX_TIME_CHARS = 32;
    static final int MAX_TYPE_CHARS = 16;
    static final int MAX_QUESTION_CHARS = 1200;
    static final int MAX_ANSWER_CHARS = 600;
    static final int MAX_EXPLANATION_CHARS = 1400;

    static String formatEntry(String time, String type, String question, String answer, String explanation) {
        return PREFIX + safe(time, MAX_TIME_CHARS) + "|" + safe(type, MAX_TYPE_CHARS)
                + "|" + safe(question, MAX_QUESTION_CHARS)
                + "|" + safe(answer, MAX_ANSWER_CHARS) + "|" + safe(explanation, MAX_EXPLANATION_CHARS);
    }

    /** 题型展示名：运行期类型（single/multi/fill/essay/judge）与旧中文写法统一成界面上的短标签。 */
    static String typeLabel(String raw) {
        String t = raw == null ? "" : raw.trim();
        String low = t.toLowerCase(Locale.ROOT);
        if (low.equals("single") || low.equals("单选") || low.equals("单选题")) {
            return "单选";
        }
        if (low.equals("multi") || low.equals("多选") || low.equals("多选题")) {
            return "多选";
        }
        if (low.equals("judge") || low.equals("判断") || low.equals("判断题")) {
            return "判断";
        }
        if (low.equals("fill") || low.equals("填空") || low.equals("填空题")) {
            return "填空";
        }
        if (low.equals("essay") || low.equals("简答") || low.equals("简答题")) {
            return "简答";
        }
        if (low.equals("choice") || low.equals("选择")) {
            return "选择";
        }
        return t.isEmpty() ? "未知" : t;
    }

    /** 列表里的时间短标签：yyyy-MM-dd HH:mm:ss → MM-dd HH:mm。 */
    static String shortTime(String time) {
        String t = time == null ? "" : time.trim();
        if (t.length() >= 16 && t.charAt(4) == '-' && t.charAt(7) == '-' && t.charAt(10) == ' ') {
            return t.substring(5, 16);
        }
        return t;
    }

    /** 卡片底部的来源小字：AI 线路 / 本地题库命中 / 在线题库命中，存在 explanation 里。 */
    static String sourceText(String explanation) {
        String e = explanation == null ? "" : explanation.trim();
        return e.isEmpty() ? "来源：AI 模型" : e;
    }

    static String formatRecord(String type, String question, String answer, String explanation) {
        return formatEntry(now(), type, question, answer, explanation);
    }

    static List<Entry> parse(String text) {
        List<Entry> out = new ArrayList<Entry>();
        if (text == null) {
            return out;
        }
        for (String line : text.split("\\r?\\n")) {
            Entry e = decodeLine(line);
            if (e != null) {
                out.add(e);
            }
        }
        return out;
    }

    static Entry decodeLine(String line) {
        if (line == null) {
            return null;
        }
        int i = line.indexOf(PREFIX);
        if (i < 0) {
            return null;
        }
        String body = line.substring(i + PREFIX.length());
        String[] parts = body.split("\\|", 5);
        if (parts.length < 4) {
            return null;
        }
        return new Entry(parts[0], parts[1], parts[2], parts[3], parts.length > 4 ? parts[4] : "");
    }

    static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static String safe(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\r', ' ').replace('\n', ' ').replace('|', '\uFF5C').trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
