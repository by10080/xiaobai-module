package com.xiaobai.quiz;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 职责：在线题库源（OCS AnswererWrapper 语义）的 HTTP 查询。
 *
 *   配置字段（BankSource）：name / url / method(GET|POST) / headers / body / contentType / answerPath
 *   占位符：${title} 题干、${type} 题型、${options} 选项文本（"A. xx\nB. yy"）
 *           在 URL 里会被 URLEncode；在 POST 的 JSON / 文本体里原样替换；
 *           在 GET 的参数模板与 form 体里按 URL 编码替换。
 *   超时：连接 5s，读取 5s；响应体上限 512KB。
 *   解析：contentType=text → 整个响应体当答案；否则按 JSON 解析，用 answerPath 取答案，
 *          answerPath 留空时按 BankSource.DEFAULT_ANSWER_PATHS 逐个试。
 *   命中判据：取到的字符串非空，且不是「无答案 / undefined / null」这类占位。
 *
 *   url / body 的几个纯函数（fill / buildUrl / appendQuery / extractAnswer / pick）都被 JVM 单测覆盖。
 */
final class OcsClient {

    static final int CONNECT_TIMEOUT_MS = 5000;
    static final int READ_TIMEOUT_MS = 5000;
    static final int MAX_RESPONSE_BYTES = 512 * 1024;
    static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{(.+?)\\}");
    /** OCS 约定里表示「没查到」的字符串。 */
    private static final String[] MISS_WORDS = {
            "无答案", "未找到", "没有找到", "未匹配", "undefined", "null", "none", "notfound"
    };
    /** JSON 对象里常见的答案键，answerPath 留空时按这个顺序找。 */
    private static final String[] ANSWER_KEYS = {
            "answer", "result", "答案", "answer_text", "answerText", "content", "text", "value", "data"
    };

    private OcsClient() {
    }

    // ==================== 查询 ====================

    /**
     * 查一条在线源。命中返回答案字符串，未命中 / 超时 / 异常一律返回 null（调用方接着下一条）。
     */
    static String query(BankSource s, String title, String type, String options) {
        if (s == null) {
            return null;
        }
        s.normalize();
        if (s.url.isEmpty()) {
            return null;
        }
        HttpURLConnection c = null;
        try {
            boolean post = "POST".equals(s.method);
            String url = buildUrl(s, title, type, options);
            String ct = s.contentType == null ? BankSource.DEFAULT_CONTENT_TYPE : s.contentType;
            String body = null;
            if (post) {
                if ("form".equals(ct)) {
                    body = fill(s.body, title, type, options, true);
                } else {
                    body = fill(s.body, title, type, options, false);
                }
            }
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setRequestMethod(post ? "POST" : "GET");
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("Accept", "application/json, text/plain, */*");
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setRequestProperty("User-Agent", UA);
            applyHeaders(c, s.headers);
            if (post) {
                c.setDoOutput(true);
                byte[] raw = (body == null ? "" : body).getBytes("UTF-8");
                if ("form".equals(ct)) {
                    c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
                } else if ("text".equals(ct)) {
                    c.setRequestProperty("Content-Type", "text/plain;charset=UTF-8");
                } else {
                    c.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
                }
                c.setFixedLengthStreamingMode(raw.length);
                OutputStream out = c.getOutputStream();
                try {
                    out.write(raw);
                    out.flush();
                } finally {
                    closeQuietly(out);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String resp = in == null ? "" : readBody(in);
            closeQuietly(in);
            if (code >= 400) {
                return null;
            }
            return extractAnswer(resp, s.answerPath, ct);
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                if (c != null) {
                    c.disconnect();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyHeaders(HttpURLConnection c, String headers) {
        if (headers == null || headers.trim().isEmpty()) {
            return;
        }
        String[] lines = headers.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            int p = line.indexOf(':');
            if (p <= 0) {
                continue;
            }
            String k = line.substring(0, p).trim();
            String v = line.substring(p + 1).trim();
            if (k.isEmpty()) {
                continue;
            }
            try {
                c.setRequestProperty(k, v);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String readBody(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > MAX_RESPONSE_BYTES) {
                break;
            }
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ==================== URL / 模板 ====================

    /** 拼出最终 URL：占位符替换（URL 编码）+ GET 时把 body 模板当查询串接上。 */
    static String buildUrl(BankSource s, String title, String type, String options) {
        String url = fill(s == null ? "" : s.url, title, type, options, true);
        if (s != null && !"POST".equals(s.method)) {
            String q = fill(s.body, title, type, options, true);
            url = appendQuery(url, q);
        }
        return url;
    }

    /** 把 ${title} ${type} ${options} 换成实际值；urlEncode=true 时对值做 URL 编码。 */
    static String fill(String template, String title, String type, String options,
                       boolean urlEncode) {
        if (template == null || template.isEmpty()) {
            return "";
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String key = m.group(1).trim().toLowerCase(Locale.ROOT);
            String value = "";
            if ("title".equals(key) || "question".equals(key) || "stem".equals(key)) {
                value = title == null ? "" : title;
            } else if ("type".equals(key)) {
                value = type == null ? "" : type;
            } else if ("options".equals(key)) {
                value = options == null ? "" : options;
            }
            if (urlEncode) {
                value = enc(value);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public static String enc(String v) {
        try {
            return URLEncoder.encode(v == null ? "" : v, "UTF-8").replace("+", "%20");
        } catch (Throwable t) {
            return v == null ? "" : v;
        }
    }

    /** 把 "a=1&b=2" 接到 URL 上（已有 ? 就用 &）。 */
    static String appendQuery(String url, String params) {
        String u = url == null ? "" : url;
        String p = params == null ? "" : params.trim();
        if (p.startsWith("?")) {
            p = p.substring(1);
        }
        if (p.isEmpty()) {
            return u;
        }
        return u + (u.indexOf('?') >= 0 ? "&" : "?") + p;
    }

    // ==================== 响应解析 ====================

    /**
     * @param body        响应体
     * @param answerPath  答案路径（留空走默认候选）
     * @param contentType "text" → 整段响应体就是答案；其余按 JSON 解析
     */
    static String extractAnswer(String body, String answerPath, String contentType) {
        if (body == null) {
            return null;
        }
        if ("text".equals(contentType)) {
            return clean(body);
        }
        Object root = MiniJson.parse(body);
        if (root == null) {
            return null;
        }
        String path = answerPath == null ? "" : answerPath.trim();
        if (!path.isEmpty()) {
            // 配了 answerPath 就以它为准：取不到就是未命中，不再拿默认候选去猜别的字段
            return flatten(pick(root, path));
        }
        for (int i = 0; i < BankSource.DEFAULT_ANSWER_PATHS.length; i++) {
            Object v = pick(root, BankSource.DEFAULT_ANSWER_PATHS[i]);
            String got = flatten(v);
            if (got != null) {
                return got;
            }
        }
        // 默认候选都没命中 → 看响应里是否有常见的答案键
        Map<String, Object> m = MiniJson.asMap(root);
        if (m != null) {
            for (int i = 0; i < ANSWER_KEYS.length; i++) {
                Object v = m.get(ANSWER_KEYS[i]);
                String got = flatten(v);
                if (got != null) {
                    return got;
                }
            }
        }
        return null;
    }

    /** 按 a.b[0].c 取 JSON 值；取不到返回 null。 */
    static Object pick(Object root, String path) {
        if (root == null || path == null || path.trim().isEmpty()) {
            return null;
        }
        String p = path.trim();
        Object cur = root;
        int i = p.startsWith("$") ? 1 : 0;
        while (i < p.length()) {
            char ch = p.charAt(i);
            if (ch == '.') {
                i++;
                continue;
            }
            if (ch == '[') {
                int end = p.indexOf(']', i);
                if (end < 0) {
                    return null;
                }
                String token = p.substring(i + 1, end).trim();
                String unwrapped = unquote(token);
                String next = unwrapped != null ? unwrapped : token;
                // 带引号的 ['key'] 按对象键取；不带引号的 [0] 按数组下标取
                Object nv = step(cur, next, unwrapped != null);
                if (nv == null) {
                    return null;
                }
                cur = nv;
                i = end + 1;
                continue;
            }
            int start = i;
            while (i < p.length() && p.charAt(i) != '.' && p.charAt(i) != '[') {
                i++;
            }
            Object nv = step(cur, p.substring(start, i), false);
            if (nv == null) {
                return null;
            }
            cur = nv;
        }
        return cur;
    }

    private static String unquote(String token) {
        if (token == null || token.length() < 2) {
            return null;
        }
        char a = token.charAt(0);
        char b = token.charAt(token.length() - 1);
        if ((a == '"' && b == '"') || (a == '\'' && b == '\'')) {
            return token.substring(1, token.length() - 1);
        }
        return null;
    }

    private static Object step(Object cur, String key, boolean asKey) {
        if (cur == null || key == null || key.isEmpty()) {
            return null;
        }
        if (cur instanceof Map) {
            return ((Map<?, ?>) cur).get(key);
        }
        if (cur instanceof List) {
            List<?> l = (List<?>) cur;
            if (asKey) {
                return null;
            }
            try {
                int idx = Integer.parseInt(key);
                return idx >= 0 && idx < l.size() ? l.get(idx) : null;
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** 把一个 JSON 值压成答案字符串：字符串原样、数组取最后一个非空的、对象按常见键找。 */
    static String flatten(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof String) {
            return clean((String) v);
        }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d)
                    && Math.abs(d) < 1e15d) {
                return clean(String.valueOf((long) d));
            }
            return clean(String.valueOf(d));
        }
        if (v instanceof Boolean) {
            return clean(String.valueOf(v));
        }
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            String best = null;
            for (int i = 0; i < l.size(); i++) {
                String s = flatten(l.get(i));
                if (s != null) {
                    best = s;
                }
            }
            return best;
        }
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            for (int i = 0; i < ANSWER_KEYS.length; i++) {
                String s = flatten(m.get(ANSWER_KEYS[i]));
                if (s != null) {
                    return s;
                }
            }
            String only = null;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!(e.getValue() instanceof String)) {
                    continue;
                }
                String s = flatten(e.getValue());
                if (s == null) {
                    continue;
                }
                if (only != null) {
                    return null;
                }
                only = s;
            }
            return only;
        }
        return null;
    }

    /** 清理并判空：空白、"无答案"、undefined 之类一律视为未命中。 */
    static String clean(String v) {
        if (v == null) {
            return null;
        }
        String s = v.trim();
        if (s.isEmpty()) {
            return null;
        }
        String low = s.toLowerCase(Locale.ROOT);
        for (int i = 0; i < MISS_WORDS.length; i++) {
            if (low.equals(MISS_WORDS[i])) {
                return null;
            }
        }
        return s;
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
