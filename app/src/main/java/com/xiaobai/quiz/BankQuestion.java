package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 职责：本地题库里「一条题目」的数据模型（纯 Java，可被 JVM 单测直接使用）。
 *   { id, 题干(stem), 题型(type: single/multi/judge/fill/essay), 选项[](带或不带 A. 标签均可),
 *     答案(answer), 来源(source), 备注(note) }
 * 落盘 / 跨进程都以 JSON 对象形式，key 名与 README 里的题库格式表一致。
 */
final class BankQuestion {

    String id = "";
    String stem = "";
    /** single | multi | judge | fill | essay */
    String type = "single";
    List<String> options = new ArrayList<String>();
    String answer = "";
    String source = "";
    String note = "";

    boolean valid() {
        return stem != null && !stem.trim().isEmpty();
    }

    String normStem() {
        return BankText.normalize(stem);
    }

    List<String> normOptions() {
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < options.size(); i++) {
            String c = BankText.canonicalOption(options.get(i));
            if (!c.isEmpty()) {
                out.add(c);
            }
        }
        return out;
    }

    /** 归一化后的去重 key = 题干归一化 + 题型。 */
    String dedupKey() {
        return normStem();
    }

    // ==================== JSON ====================

    static BankQuestion fromMap(Map<String, Object> m) {
        if (m == null) {
            return null;
        }
        BankQuestion q = new BankQuestion();
        q.id = MiniJson.pick(m, "id", "qid");
        q.stem = MiniJson.pick(m, "stem", "title", "question", "题干", "题目", "问题");
        q.answer = MiniJson.pick(m, "answer", "correct", "key", "答案", "正确答案");
        q.source = MiniJson.pick(m, "source", "来源", "出处");
        q.note = MiniJson.pick(m, "note", "explanation", "analysis", "备注", "解析");
        Object opts = m.get("options");
        if (opts == null) {
            opts = m.get("选项");
        }
        List<Object> list = MiniJson.asList(opts);
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                Object o = list.get(i);
                if (o instanceof Map) {
                    Map<String, Object> om = MiniJson.asMap(o);
                    String letter = MiniJson.pick(om, "label", "letter", "key");
                    String text = MiniJson.pick(om, "text", "value", "content", "内容");
                    if (letter.isEmpty()) {
                        q.options.add(text);
                    } else if (text.isEmpty()) {
                        q.options.add(letter);
                    } else {
                        q.options.add(letter + ". " + text);
                    }
                } else {
                    String t = MiniJson.text(o).trim();
                    if (!t.isEmpty()) {
                        q.options.add(t);
                    }
                }
            }
        } else {
            Object raw = m.get("options");
            String s = MiniJson.text(raw).trim();
            if (!s.isEmpty()) {
                q.options.addAll(BankParser.splitOptions(s));
            }
        }
        String rawType = MiniJson.pick(m, "type", "题型", "类型");
        q.type = BankText.inferType(rawType, q.options, q.answer);
        if (q.id == null || q.id.trim().isEmpty()) {
            q.id = "q" + Integer.toHexString(q.dedupKey().hashCode());
        }
        return q.valid() ? q : null;
    }

    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id);
        m.put("stem", stem);
        m.put("type", type);
        m.put("options", new ArrayList<Object>(options));
        m.put("answer", answer);
        m.put("source", source);
        m.put("note", note);
        return m;
    }

    String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"id\":").append(MiniJson.quote(nz(id))).append(',');
        sb.append("\"stem\":").append(MiniJson.quote(nz(stem))).append(',');
        sb.append("\"type\":").append(MiniJson.quote(nz(type))).append(',');
        sb.append("\"options\":").append(MiniJson.toJsonArray(options)).append(',');
        sb.append("\"answer\":").append(MiniJson.quote(nz(answer))).append(',');
        sb.append("\"source\":").append(MiniJson.quote(nz(source))).append(',');
        sb.append("\"note\":").append(MiniJson.quote(nz(note)));
        sb.append('}');
        return sb.toString();
    }

    static String toJsonList(List<BankQuestion> list) {
        StringBuilder sb = new StringBuilder("[");
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(list.get(i).toJson());
            }
        }
        sb.append(']');
        return sb.toString();
    }

    static List<BankQuestion> fromJsonList(Object arr) {
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        List<Object> list = MiniJson.asList(arr);
        if (list == null) {
            return out;
        }
        for (int i = 0; i < list.size(); i++) {
            BankQuestion q = fromMap(MiniJson.asMap(list.get(i)));
            if (q != null) {
                out.add(q);
            }
        }
        return out;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
