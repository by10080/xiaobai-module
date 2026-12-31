package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 职责：极简 JSON 解析 / 序列化（纯 Java，不依赖 org.json）。
 *   题库的解析、匹配与单元测试都要能在没有 Android 运行时的普通 JVM 上跑，
 *   所以核心链路只用本类；带 org.json 的实现一律留在 BankStore / AutoAnswer 里。
 * 支持：object / array / string（含 Unicode 转义）/ number / true / false / null。
 * 解析失败返回 null（调用方自己决定报错或跳过）。
 */
final class MiniJson {

    private final String s;
    private int i;

    private MiniJson(String s) {
        this.s = s;
    }

    // ==================== 解析 ====================

    static Object parse(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim();
        if (t.length() > 0 && t.charAt(0) == '\uFEFF') {
            t = t.substring(1);
        }
        MiniJson p = new MiniJson(t);
        try {
            p.skipWs();
            if (p.i >= p.s.length()) {
                return null;
            }
            return p.readValue();
        } catch (Throwable e) {
            return null;
        }
    }

    private void skipWs() {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                i++;
            } else {
                break;
            }
        }
    }

    private Object readValue() {
        skipWs();
        if (i >= s.length()) {
            return null;
        }
        char c = s.charAt(i);
        if (c == '{') {
            return readObject();
        }
        if (c == '[') {
            return readArray();
        }
        if (c == '"') {
            return readString();
        }
        if (c == 't' && s.startsWith("true", i)) {
            i += 4;
            return Boolean.TRUE;
        }
        if (c == 'f' && s.startsWith("false", i)) {
            i += 5;
            return Boolean.FALSE;
        }
        if (c == 'n' && s.startsWith("null", i)) {
            i += 4;
            return null;
        }
        return readNumber();
    }

    private Map<String, Object> readObject() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        i++; // {
        while (i < s.length()) {
            skipWs();
            if (i >= s.length()) {
                break;
            }
            char c = s.charAt(i);
            if (c == '}') {
                i++;
                break;
            }
            if (c == ',') {
                i++;
                continue;
            }
            if (c != '"') {
                break;
            }
            String key = readString();
            skipWs();
            if (i < s.length() && s.charAt(i) == ':') {
                i++;
            }
            Object v = readValue();
            m.put(key, v);
            skipWs();
            if (i < s.length() && s.charAt(i) == ',') {
                i++;
            }
        }
        return m;
    }

    private List<Object> readArray() {
        List<Object> list = new ArrayList<Object>();
        i++; // [
        while (i < s.length()) {
            skipWs();
            if (i >= s.length()) {
                break;
            }
            char c = s.charAt(i);
            if (c == ']') {
                i++;
                break;
            }
            if (c == ',') {
                i++;
                continue;
            }
            list.add(readValue());
            skipWs();
            if (i < s.length() && s.charAt(i) == ',') {
                i++;
            }
        }
        return list;
    }

    private String readString() {
        StringBuilder sb = new StringBuilder();
        i++; // opening quote
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') {
                break;
            }
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (i >= s.length()) {
                break;
            }
            char e = s.charAt(i++);
            switch (e) {
                case 'n':
                    sb.append('\n');
                    break;
                case 'r':
                    sb.append('\r');
                    break;
                case 't':
                    sb.append('\t');
                    break;
                case 'b':
                    sb.append('\b');
                    break;
                case 'f':
                    sb.append('\f');
                    break;
                case 'u':
                    if (i + 4 <= s.length()) {
                        String hex = s.substring(i, i + 4);
                        i += 4;
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                        } catch (Throwable ignored) {
                        }
                    }
                    break;
                case '"':
                case '\\':
                case '/':
                default:
                    sb.append(e);
                    break;
            }
        }
        return sb.toString();
    }

    private Object readNumber() {
        int start = i;
        while (i < s.length()) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                i++;
            } else {
                break;
            }
            if (i - start > 64) {
                break;
            }
        }
        String num = s.substring(start, i);
        if (num.isEmpty()) {
            i++; // 不认识的首字符，跳过避免死循环
            return null;
        }
        try {
            return Double.valueOf(Double.parseDouble(num));
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 取值助手 ====================

    @SuppressWarnings("unchecked")
    static Map<String, Object> asMap(Object o) {
        return (o instanceof Map) ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    static List<Object> asList(Object o) {
        return (o instanceof List) ? (List<Object>) o : null;
    }

    /** 标量转字符串；null → ""；整数值的 Double 去掉 .0。 */
    static String text(Object o) {
        if (o == null) {
            return "";
        }
        if (o instanceof String) {
            return (String) o;
        }
        if (o instanceof Double) {
            double d = ((Double) o).doubleValue();
            if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
                return String.valueOf((long) d);
            }
            return String.valueOf(d);
        }
        if (o instanceof Boolean) {
            return ((Boolean) o).booleanValue() ? "true" : "false";
        }
        return String.valueOf(o);
    }

    /** 依次尝试多个 key，取第一个非空的字符串值。 */
    static String pick(Map<String, Object> m, String... keys) {
        if (m == null) {
            return "";
        }
        for (int k = 0; k < keys.length; k++) {
            String v = text(m.get(keys[k]));
            if (v != null && !v.trim().isEmpty()) {
                return v;
            }
        }
        return "";
    }

    static boolean flag(Object o, boolean fallback) {
        if (o == null) {
            return fallback;
        }
        if (o instanceof Boolean) {
            return ((Boolean) o).booleanValue();
        }
        String t = text(o).trim().toLowerCase();
        if (t.isEmpty()) {
            return fallback;
        }
        return "true".equals(t) || "1".equals(t) || "yes".equals(t) || "是".equals(t);
    }

    static long number(Object o, long fallback) {
        if (o instanceof Double) {
            return (long) ((Double) o).doubleValue();
        }
        try {
            return Long.parseLong(text(o).trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ==================== 序列化 ====================

    static String quote(String v) {
        if (v == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(v.length() + 2);
        sb.append('"');
        for (int k = 0; k < v.length(); k++) {
            char c = v.charAt(k);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u");
                        String h = Integer.toHexString(c);
                        for (int z = h.length(); z < 4; z++) {
                            sb.append('0');
                        }
                        sb.append(h);
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    static String toJsonArray(List<String> list) {
        StringBuilder sb = new StringBuilder("[");
        if (list != null) {
            for (int k = 0; k < list.size(); k++) {
                if (k > 0) {
                    sb.append(',');
                }
                sb.append(quote(list.get(k)));
            }
        }
        sb.append(']');
        return sb.toString();
    }
}
