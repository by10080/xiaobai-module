package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 职责：题库来源的统一数据模型（纯 Java，JVM 单测可直接调用）。
 *
 *   type = local —— 本地题库文件（filesDir/banks/&lt;库名&gt;.json）
 *   type = ocs   —— 在线题库源（OCS AnswererWrapper 语义：name / method / url / headers / body /
 *                   contentType / answerPath）
 *   type = ai    —— 「AI 模型作答」（内置、只有启用开关、不能删除）
 *
 *   列表里一行 = 一个 BankSource；勾选 = enabled。
 */
final class BankSource {

    static final String TYPE_LOCAL = "local";
    static final String TYPE_OCS = "ocs";
    static final String TYPE_AI = "ai";

    static final String AI_NAME = "AI 模型作答";
    /** OCS 默认请求方法。 */
    static final String DEFAULT_METHOD = "GET";
    /** OCS 响应默认按 JSON 解析；填 text 则把整个响应体当答案。 */
    static final String DEFAULT_CONTENT_TYPE = "json";
    /** OCS 缺省答案路径候选（按顺序试，先命中先用）。 */
    static final String[] DEFAULT_ANSWER_PATHS = {
            "data.answer", "answer", "data.result", "result", "data.data.answer",
            "data", "result.answer", "answer.answer"
    };

    public String type = TYPE_LOCAL;
    public String name = "";
    public boolean enabled = true;
    public int count = 0;
    public long updatedAt = 0L;

    // ---------- 只有 type=ocs 用得到 ----------
    public String url = "";
    public String method = DEFAULT_METHOD;
    /** 每行一个 "Key: Value"。 */
    public String headers = "";
    /** 参数/请求体模板，占位符 ${title} ${type} ${options}；GET 走查询串，POST 走请求体。 */
    public String body = "";
    public String contentType = DEFAULT_CONTENT_TYPE;
    /** 答案在响应 JSON 里的路径，如 data.answer / data[0].answer；留空则按默认候选找。 */
    public String answerPath = "";
    /** 内置标记：true = 这是 App 自己建的「本地题库服务」那条源（开关一开自动加、关掉只停用不删）。 */
    public boolean builtin = false;

    BankSource() {
    }

    /** 内置的「AI 模型作答」条目。 */
    static BankSource ai(boolean enabled) {
        BankSource s = new BankSource();
        s.type = TYPE_AI;
        s.name = AI_NAME;
        s.enabled = enabled;
        return s;
    }

    static BankSource local(String name, boolean enabled, int count, long updatedAt) {
        BankSource s = new BankSource();
        s.type = TYPE_LOCAL;
        s.name = name == null ? "" : name;
        s.enabled = enabled;
        s.count = count;
        s.updatedAt = updatedAt;
        return s;
    }

    static BankSource ocs(String name, String url) {
        BankSource s = new BankSource();
        s.type = TYPE_OCS;
        s.name = name == null ? "" : name;
        s.url = url == null ? "" : url;
        return s;
    }

    boolean isAi() {
        return TYPE_AI.equals(type);
    }

    boolean isOcs() {
        return TYPE_OCS.equals(type);
    }

    boolean isLocal() {
        return TYPE_LOCAL.equals(type);
    }

    /** 列表右侧的类型标签：本地 / 在线 / 在线·本地 / AI。 */
    String typeLabel() {
        if (isAi()) {
            return "AI";
        }
        if (isOcs()) {
            return builtin ? "在线·本地" : "在线";
        }
        return "本地";
    }

    /** 列表第二行的说明文字。 */
    String detail() {
        if (isAi()) {
            return enabled ? "本地 / 在线都没命中时，调模型作答" : "已取消勾选：模型请求全部停用";
        }
        if (isOcs()) {
            String m = method == null || method.trim().isEmpty() ? DEFAULT_METHOD : method.trim();
            String u = url == null ? "" : url.trim();
            if (u.length() > 46) {
                u = u.substring(0, 46) + "…";
            }
            return m.toUpperCase(Locale.ROOT) + " " + u
                    + (answerPath == null || answerPath.trim().isEmpty() ? "" : " · " + answerPath.trim());
        }
        return count + " 条";
    }

    /** 规范化：方法大写、 contentType 小写、空字段补默认值。 */
    void normalize() {
        if (type == null || type.trim().isEmpty()) {
            type = TYPE_LOCAL;
        }
        type = type.trim().toLowerCase(Locale.ROOT);
        if (name == null) {
            name = "";
        }
        name = name.trim();
        if (method == null || method.trim().isEmpty()) {
            method = DEFAULT_METHOD;
        }
        method = method.trim().toUpperCase(Locale.ROOT);
        if (!"POST".equals(method)) {
            method = DEFAULT_METHOD;
        }
        if (contentType == null || contentType.trim().isEmpty()) {
            contentType = DEFAULT_CONTENT_TYPE;
        }
        contentType = contentType.trim().toLowerCase(Locale.ROOT);
        if (url == null) {
            url = "";
        }
        url = url.trim();
        if (headers == null) {
            headers = "";
        }
        if (body == null) {
            body = "";
        }
        if (answerPath == null) {
            answerPath = "";
        }
        answerPath = answerPath.trim();
    }

    /** 落盘用的 Map（键名与 sources.json / index.json 一致）。 */
    Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", type);
        m.put("name", name);
        m.put("enabled", Boolean.valueOf(enabled));
        m.put("count", Integer.valueOf(count));
        m.put("updatedAt", Long.valueOf(updatedAt));
        if (isOcs()) {
            m.put("url", url);
            m.put("method", method);
            m.put("headers", headers);
            m.put("body", body);
            m.put("contentType", contentType);
            m.put("answerPath", answerPath);
            if (builtin) {
                m.put("builtin", Boolean.TRUE);
            }
        }
        return m;
    }

    static BankSource fromMap(Map<String, Object> m) {
        BankSource s = new BankSource();
        if (m == null) {
            return s;
        }
        String t = MiniJson.pick(m, "type");
        s.type = t;
        s.name = MiniJson.pick(m, "name");
        s.enabled = MiniJson.flag(m.get("enabled"), true);
        s.count = (int) MiniJson.number(m.get("count"), 0L);
        s.updatedAt = MiniJson.number(m.get("updatedAt"), 0L);
        s.url = MiniJson.pick(m, "url");
        s.method = MiniJson.pick(m, "method");
        s.headers = MiniJson.pick(m, "headers");
        s.body = MiniJson.pick(m, "body");
        s.contentType = MiniJson.pick(m, "contentType");
        s.answerPath = MiniJson.pick(m, "answerPath");
        s.builtin = MiniJson.flag(m.get("builtin"), false);
        s.normalize();
        if (s.isAi()) {
            s.name = AI_NAME;
        }
        return s;
    }

    /** 序列化成一行 JSON 对象。 */
    String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":").append(MiniJson.quote(type))
                .append(",\"name\":").append(MiniJson.quote(name))
                .append(",\"enabled\":").append(enabled)
                .append(",\"count\":").append(count)
                .append(",\"updatedAt\":").append(updatedAt);
        if (isOcs()) {
            sb.append(",\"url\":").append(MiniJson.quote(url))
                    .append(",\"method\":").append(MiniJson.quote(method))
                    .append(",\"headers\":").append(MiniJson.quote(headers))
                    .append(",\"body\":").append(MiniJson.quote(body))
                    .append(",\"contentType\":").append(MiniJson.quote(contentType))
                    .append(",\"answerPath\":").append(MiniJson.quote(answerPath));
            if (builtin) {
                sb.append(",\"builtin\":true");
            }
        }
        sb.append('}');
        return sb.toString();
    }

    static String jsonArray(List<BankSource> list) {
        StringBuilder sb = new StringBuilder("[");
        if (list != null) {
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                BankSource s = list.get(i);
                sb.append(s == null ? "{}" : s.toJson());
            }
        }
        sb.append(']');
        return sb.toString();
    }

    static List<BankSource> listFromJson(Object arr) {
        List<BankSource> out = new ArrayList<BankSource>();
        List<Object> l = MiniJson.asList(arr);
        if (l == null) {
            return out;
        }
        for (int i = 0; i < l.size(); i++) {
            Map<String, Object> m = MiniJson.asMap(l.get(i));
            if (m == null) {
                continue;
            }
            BankSource s = fromMap(m);
            if (!s.name.isEmpty() || s.isAi()) {
                out.add(s);
            }
        }
        return out;
    }
}
