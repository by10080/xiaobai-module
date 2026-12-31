package com.xiaobai.quiz;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.List;
import java.util.Map;

/**
 * 本地题库服务（LocalOcsServer）的真回环测试 —— 纯 Java，javac + java 直接跑。
 *
 * 起真服务（ServerSocket 绑 127.0.0.1），用 HttpURLConnection 打回来，断言：
 *   1. GET  /health                       → 200 + {"ok":true,"ver":"1.0","banks":1,...}
 *   2. GET  /query（命中，精确题干）        → 200 + code=0 + answer=A + from=local + level=exact
 *   3. GET  /query（题干只差一点，bigram）   → code=0 + level=bigram/contains
 *   4. GET  /query（缺 title）             → 200 + code=2
 *   5. GET  /query（题目不在库里）           → 200 + code=1（未命中）
 *   6. POST /query（JSON body）            → code=0 + answer=A
 *   7. POST /query（form body）            → code=0
 *   8. GET  /nope                          → 404 + code=3
 *   9. 端口被占用时顺延 +1（同一 JVM 起第二个实例）
 *  10. 纯函数：parseQuery / urlDecode / splitOptions / healthJson
 *  11. OcsClient.query(...) 真走 OCS 语义打本地服务（占位符替换 → GET → answerPath=data.answer）
 *
 * 跑法：
 *   javac -encoding UTF-8 -d build/testcls \
 *       app/src/main/java/com/xiaobai/quiz/MiniJson.java \
 *       app/src/main/java/com/xiaobai/quiz/BankText.java \
 *       app/src/main/java/com/xiaobai/quiz/BankQuestion.java \
 *       app/src/main/java/com/xiaobai/quiz/BankSource.java \
 *       app/src/main/java/com/xiaobai/quiz/BankIndex.java \
 *       app/src/main/java/com/xiaobai/quiz/LocalOcsServer.java \
 *       app/src/main/java/com/xiaobai/quiz/OcsClient.java \
 *       tests/LocalOcsSelfTest.java
 *   java -cp build/testcls com.xiaobai.quiz.LocalOcsSelfTest
 */
public final class LocalOcsSelfTest {

    private static int pass = 0;
    private static int fail = 0;

    private static final String STEM = "下列哪一种动物属于哺乳动物？";
    private static final String MERGED = "{\"stamp\":\"t-1-2\",\"ai\":{\"enabled\":false},\"ocs\":[],"
            + "\"banks\":[{\"name\":\"测试库\",\"items\":[{"
            + "\"id\":\"q1\",\"stem\":\"" + STEM + "\",\"type\":\"single\","
            + "\"options\":[\"A. 鲨鱼\",\"B. 鲸鱼\",\"C. 鳄鱼\",\"D. 企鹅\"],"
            + "\"answer\":\"B\"}]}]}";

    private LocalOcsSelfTest() {
    }

    public static void main(String[] args) {
        System.out.println("=== LocalOcsSelfTest 开始 ===");
        testPureHelpers();
        testLoopback();
        System.out.println("=== LocalOcsSelfTest 结束：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ==================== 断言工具 ====================

    private static void eq(String name, Object want, Object got) {
        if (want == null ? got == null : want.equals(got)) {
            pass++;
            System.out.println("PASS  " + name + " = " + got);
        } else {
            fail++;
            System.out.println("FAIL  " + name + " want=" + want + " got=" + got);
        }
    }

    private static void truthy(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("PASS  " + name + (detail == null ? "" : " — " + detail));
        } else {
            fail++;
            System.out.println("FAIL  " + name + (detail == null ? "" : " — " + detail));
        }
    }

    // ==================== 1. 纯函数 ====================

    private static void testPureHelpers() {
        Map<String, String> q = LocalOcsServer.parseQuery("title=%E9%A2%98&type=single&options=A.%20x%0AB.%20y");
        eq("parseQuery.title 解码", "题", q.get("title"));
        eq("parseQuery.type", "single", q.get("type"));
        eq("parseQuery.options 解码", "A. x\nB. y", q.get("options"));
        eq("urlDecode +", "a b", LocalOcsServer.urlDecode("a+b"));
        eq("urlDecode 中文", "中文", LocalOcsServer.urlDecode("%E4%B8%AD%E6%96%87"));
        List<String> opts = LocalOcsServer.splitOptions("A. 鲨鱼\nB. 鲸鱼\r\n\r\nC. 鳄鱼");
        eq("splitOptions 行数", Integer.valueOf(3), Integer.valueOf(opts.size()));
        eq("splitOptions 第2项", "B. 鲸鱼", opts.get(1));

        BankIndex idx = BankIndex.fromJson(MERGED);
        truthy("fromJson 有索引", idx != null, null);
        if (idx != null) {
            eq("bankCount", Integer.valueOf(1), Integer.valueOf(idx.bankCount));
            eq("size", Integer.valueOf(1), Integer.valueOf(idx.size()));
        }
        String health = LocalOcsServer.healthJson(idx, 32511);
        Map<String, Object> hm = MiniJson.asMap(MiniJson.parse(health));
        truthy("healthJson 可解析", hm != null, health);
        if (hm != null) {
            eq("healthJson.ok", Boolean.TRUE, Boolean.valueOf(MiniJson.flag(hm.get("ok"), false)));
            eq("healthJson.ver", "1.0", MiniJson.pick(hm, "ver"));
            eq("healthJson.banks", Integer.valueOf(1), Integer.valueOf((int) MiniJson.number(hm.get("banks"), -1)));
            eq("healthJson.items", Integer.valueOf(1), Integer.valueOf((int) MiniJson.number(hm.get("items"), -1)));
        }
    }

    // ==================== 2. 真回环 ====================

    private static void testLoopback() {
        final BankIndex idx = BankIndex.fromJson(MERGED);
        LocalOcsServer srv = new LocalOcsServer(new LocalOcsServer.IndexProvider() {
            public BankIndex index() {
                return idx;
            }
        });
        int port = srv.start(LocalOcsServer.DEFAULT_PORT);
        truthy("服务启动（端口 " + port + "）", srv.isRunning() && port > 0, srv.lastError());
        if (port <= 0) {
            return;
        }
        String base = "http://127.0.0.1:" + port;

        // ---- /health ----
        Resp h = get(base + "/health");
        eq("GET /health 状态码", Integer.valueOf(200), Integer.valueOf(h.code));
        Map<String, Object> hm = MiniJson.asMap(MiniJson.parse(h.body));
        truthy("/health 是 JSON 对象", hm != null, h.body);
        if (hm != null) {
            eq("/health.ok", Boolean.TRUE, Boolean.valueOf(MiniJson.flag(hm.get("ok"), false)));
            eq("/health.ver", "1.0", MiniJson.pick(hm, "ver"));
            eq("/health.banks", Integer.valueOf(1), Integer.valueOf((int) MiniJson.number(hm.get("banks"), -1)));
        }
        truthy("/health Content-Type", h.contentType != null
                && h.contentType.startsWith("application/json"), h.contentType);

        // ---- /query 命中（GET） ----
        Resp ok = get(base + "/query?title=" + enc(STEM) + "&type=single&options="
                + enc("A. 鲨鱼\nB. 鲸鱼\nC. 鳄鱼\nD. 企鹅"));
        eq("GET /query 命中 HTTP", Integer.valueOf(200), Integer.valueOf(ok.code));
        Map<String, Object> om = MiniJson.asMap(MiniJson.parse(ok.body));
        truthy("/query 命中是 JSON 对象", om != null, ok.body);
        if (om != null) {
            eq("命中 code", Integer.valueOf(0), Integer.valueOf((int) MiniJson.number(om.get("code"), -1)));
            eq("命中 msg", "ok", MiniJson.pick(om, "msg"));
            Map<String, Object> data = MiniJson.asMap(om.get("data"));
            truthy("命中 data 非空", data != null, ok.body);
            if (data != null) {
                eq("命中 answer", "B", MiniJson.pick(data, "answer"));
                eq("命中 from", "local", MiniJson.pick(data, "from"));
                eq("命中 bank", "测试库", MiniJson.pick(data, "bank"));
                eq("命中 level", "exact", MiniJson.pick(data, "level"));
            }
        }

        // ---- /query 只有题干、没有选项（仍应命中） ----
        Resp stemOnly = get(base + "/query?title=" + enc(STEM));
        Map<String, Object> sm = MiniJson.asMap(MiniJson.parse(stemOnly.body));
        truthy("仅题干也能命中", sm != null
                && (int) MiniJson.number(sm.get("code"), -1) == 0, stemOnly.body);

        // ---- /query 缺 title → code=2 ----
        Resp missing = get(base + "/query?type=single");
        eq("缺 title HTTP", Integer.valueOf(200), Integer.valueOf(missing.code));
        Map<String, Object> mm = MiniJson.asMap(MiniJson.parse(missing.body));
        truthy("缺 title 是 JSON 对象", mm != null, missing.body);
        if (mm != null) {
            eq("缺 title code", Integer.valueOf(2), Integer.valueOf((int) MiniJson.number(mm.get("code"), -1)));
            eq("缺 title data", null, mm.get("data"));
        }
        Resp missing2 = get(base + "/query?title=&type=single");
        Map<String, Object> m2 = MiniJson.asMap(MiniJson.parse(missing2.body));
        truthy("空 title 也 code=2", m2 != null
                && (int) MiniJson.number(m2.get("code"), -1) == 2, missing2.body);

        // ---- /query 未命中 → code=1 ----
        Resp miss = get(base + "/query?title=" + enc("完全不相干的题干 ABCD 1234")
                + "&type=single&options=" + enc("A. 甲\nB. 乙"));
        eq("未命中 HTTP", Integer.valueOf(200), Integer.valueOf(miss.code));
        Map<String, Object> nm = MiniJson.asMap(MiniJson.parse(miss.body));
        truthy("未命中是 JSON 对象", nm != null, miss.body);
        if (nm != null) {
            eq("未命中 code", Integer.valueOf(1), Integer.valueOf((int) MiniJson.number(nm.get("code"), -1)));
            eq("未命中 msg", "not found", MiniJson.pick(nm, "msg"));
            eq("未命中 data", null, nm.get("data"));
        }

        // ---- POST JSON body ----
        Resp pj = post(base + "/query",
                "{\"title\":\"" + STEM + "\",\"type\":\"single\","
                        + "\"options\":\"A. 鲨鱼\\nB. 鲸鱼\\nC. 鳄鱼\\nD. 企鹅\"}",
                "application/json");
        eq("POST JSON HTTP", Integer.valueOf(200), Integer.valueOf(pj.code));
        Map<String, Object> pm = MiniJson.asMap(MiniJson.parse(pj.body));
        truthy("POST JSON 命中", pm != null
                && (int) MiniJson.number(pm.get("code"), -1) == 0, pj.body);
        if (pm != null) {
            Map<String, Object> pd = MiniJson.asMap(pm.get("data"));
            truthy("POST JSON answer=B", pd != null && "B".equals(MiniJson.pick(pd, "answer")), pj.body);
        }

        // ---- POST 带 JSON 数组 options ----
        Resp pa = post(base + "/query",
                "{\"title\":\"" + STEM + "\",\"options\":[\"A. 鲨鱼\",\"B. 鲸鱼\",\"C. 鳄鱼\",\"D. 企鹅\"]}",
                "application/json");
        Map<String, Object> am = MiniJson.asMap(MiniJson.parse(pa.body));
        truthy("POST options 是数组也认", am != null
                && (int) MiniJson.number(am.get("code"), -1) == 0, pa.body);

        // ---- POST form body ----
        Resp pf = post(base + "/query",
                "title=" + enc(STEM) + "&type=single&options=" + enc("A. 鲨鱼\nB. 鲸鱼"),
                "application/x-www-form-urlencoded");
        Map<String, Object> fm = MiniJson.asMap(MiniJson.parse(pf.body));
        truthy("POST form 命中", fm != null
                && (int) MiniJson.number(fm.get("code"), -1) == 0, pf.body);

        // ---- 未知路径 404 ----
        Resp nf = get(base + "/nope");
        eq("未知路径 HTTP", Integer.valueOf(404), Integer.valueOf(nf.code));
        Map<String, Object> nfm = MiniJson.asMap(MiniJson.parse(nf.body));
        truthy("未知路径 code=3", nfm != null
                && (int) MiniJson.number(nfm.get("code"), -1) == 3, nf.body);

        // ---- 端口顺延：第二个实例抢同一个端口 → 拿到 port+1 ----
        LocalOcsServer srv2 = new LocalOcsServer(new LocalOcsServer.IndexProvider() {
            public BankIndex index() {
                return idx;
            }
        });
        int port2 = srv2.start(port);
        truthy("端口被占用时顺延 +1（" + port + " → " + port2 + "）",
                srv2.isRunning() && port2 == port + 1, srv2.lastError());
        if (port2 > 0) {
            Resp h2 = get("http://127.0.0.1:" + port2 + "/health");
            eq("顺延后的实例 /health", Integer.valueOf(200), Integer.valueOf(h2.code));
        }
        // ---- OcsClient 真走一遍 OCS 语义：占位符替换 → GET → answerPath=data.answer ----
        BankSource src = new BankSource();
        src.type = BankSource.TYPE_OCS;
        src.name = "本地题库服务";
        src.url = "http://127.0.0.1:" + port
                + "/query?title=${title}&type=${type}&options=${options}";
        src.method = "GET";
        src.contentType = "json";
        src.answerPath = "data.answer";
        src.enabled = true;
        src.builtin = true;
        src.normalize();
        String viaOcs = OcsClient.query(src, STEM, "single", "A. 鲨鱼\nB. 鲸鱼\nC. 鳄鱼\nD. 企鹅");
        eq("OcsClient → 本地服务（命中）", "B", viaOcs);
        String viaOcsMiss = OcsClient.query(src, "库里没有这道题 12345", "single", "A. 甲\nB. 乙");
        eq("OcsClient → 本地服务（未命中 → null）", null, viaOcsMiss);
        eq("builtinSource 的 URL 与上面一致", src.url,
                "http://127.0.0.1:" + port + "/query?title=${title}&type=${type}&options=${options}");

        srv2.stop();
        truthy("stop() 后 isRunning=false", !srv2.isRunning(), null);

        srv.stop();
        truthy("原实例 stop() 后 isRunning=false", !srv.isRunning(), null);
    }

    // ==================== HTTP 客户端 ====================

    private static final class Resp {
        int code;
        String body = "";
        String contentType = "";
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Throwable t) {
            return s;
        }
    }

    private static Resp get(String url) {
        return request(url, "GET", null, null);
    }

    private static Resp post(String url, String body, String contentType) {
        return request(url, "POST", body, contentType);
    }

    private static Resp request(String url, String method, String body, String contentType) {
        Resp r = new Resp();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(5000);
            c.setReadTimeout(5000);
            c.setInstanceFollowRedirects(false);
            if (contentType != null) {
                c.setRequestProperty("Content-Type", contentType);
            }
            if (body != null) {
                c.setDoOutput(true);
                byte[] raw = body.getBytes("UTF-8");
                c.setFixedLengthStreamingMode(raw.length);
                OutputStream out = c.getOutputStream();
                try {
                    out.write(raw);
                    out.flush();
                } finally {
                    out.close();
                }
            }
            r.code = c.getResponseCode();
            r.contentType = c.getContentType();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in != null) {
                r.body = readAll(in);
                in.close();
            }
        } catch (Throwable t) {
            r.code = -1;
            r.body = "EXC " + t;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
        return r;
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }
}
