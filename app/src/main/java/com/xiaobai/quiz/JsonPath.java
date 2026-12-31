package com.xiaobai.quiz;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 职责：按路径从 JSON 里取值，支持 a.b[0].c 与 a['b']。
 *   默认 responsePath = choices[0].message.content。
 */
public final class JsonPath {

    private JsonPath() {
    }

    public static Object get(Object root, String path) throws Exception {
        if (path == null) {
            throw new IllegalArgumentException("empty path");
        }
        String p = path.trim();
        if (p.isEmpty()) {
            return root;
        }
        Object cur = root;
        int i = 0;
        if (p.startsWith("$")) {
            i = 1;
        }
        while (i < p.length()) {
            char ch = p.charAt(i);
            if (ch == '.') {
                i++;
                continue;
            }
            if (ch == '[') {
                int end = p.indexOf(']', i);
                if (end < 0) {
                    throw new IllegalArgumentException("bad path");
                }
                String token = p.substring(i + 1, end).trim();
                if ((token.startsWith("\"") && token.endsWith("\""))
                        || (token.startsWith("'") && token.endsWith("'"))) {
                    cur = key(cur, token.substring(1, token.length() - 1));
                } else {
                    if (!(cur instanceof JSONArray)) {
                        throw new IllegalArgumentException("not an array");
                    }
                    cur = ((JSONArray) cur).get(Integer.parseInt(token));
                }
                i = end + 1;
                continue;
            }
            int start = i;
            while (i < p.length() && p.charAt(i) != '.' && p.charAt(i) != '[') {
                i++;
            }
            cur = key(cur, p.substring(start, i));
        }
        return cur;
    }

    private static Object key(Object cur, String name) throws Exception {
        if (cur instanceof JSONObject) {
            JSONObject o = (JSONObject) cur;
            if (!o.has(name)) {
                throw new IllegalArgumentException("no key: " + name);
            }
            return o.get(name);
        }
        if (cur instanceof JSONArray) {
            return ((JSONArray) cur).get(Integer.parseInt(name));
        }
        throw new IllegalArgumentException("cannot descend into " + cur);
    }
}
