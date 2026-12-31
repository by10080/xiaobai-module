package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.List;

/**
 * 题库多来源（本地 / 在线 OCS / AI）的纯 Java 单元测试。
 * 不依赖 Android 运行时：javac + java 直接跑（android.jar 只上 classpath，不去调它的方法）。
 *
 * 覆盖：
 *   1. OCS 配置解析：sources.json → BankSource（字段 / 默认值 / 方法大写）
 *   2. 来源列表 json 读写往返（build / aiEnabled / listOcs）
 *   3. AI 开关：文件缺失默认 true；写 false 后读出 false
 *   4. index.json / 合并下发布载荷：type 标记、ai.enabled、ocs 只下发启用的
 *   5. 顺序：listOcs 保持保存顺序；顺序决定查询先后（模拟 move）
 *   6. OCS 请求构造：占位符替换（URL 编码 / 原样）、GET 查询串拼接、POST 不看 body→不拼 query
 *   7. OCS 响应解析：answerPath、默认候选、text 模式、无答案 / undefined 视为未命中
 *
 * 跑法：
 *   javac -encoding UTF-8 -d build/testcls \
 *       app/src/main/java/com/xiaobai/quiz/MiniJson.java \
 *       app/src/main/java/com/xiaobai/quiz/BankText.java \
 *       app/src/main/java/com/xiaobai/quiz/BankQuestion.java \
 *       app/src/main/java/com/xiaobai/quiz/BankSource.java \
 *       app/src/main/java/com/xiaobai/quiz/BankSources.java \
 *       app/src/main/java/com/xiaobai/quiz/BankIndex.java \
 *       app/src/main/java/com/xiaobai/quiz/OcsClient.java \
 *       tests/BankSourcesSelfTest.java
 *   java -cp build/testcls com.xiaobai.quiz.BankSourcesSelfTest
 */
public final class BankSourcesSelfTest {

    private static int pass = 0;
    private static int fail = 0;

    private BankSourcesSelfTest() {
    }

    public static void main(String[] args) {
        System.out.println("=== BankSourcesSelfTest 开始 ===");
        testSourceJsonParse();
        testNormalize();
        testSourcesRoundtrip();
        testAiDefault();
        testBuildFilters();
        testIndexJson();
        testMergedPayload();
        testOrder();
        testFill();
        testBuildUrl();
        testAppendQuery();
        testExtract();
        System.out.println("=== BankSourcesSelfTest 结束：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ==================== 断言工具 ====================

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            pass++;
            System.out.println("PASS  " + name + (detail.isEmpty() ? "" : "  <- " + detail));
        } else {
            fail++;
            System.out.println("FAIL  " + name + "  <- " + detail);
        }
    }

    private static void eq(String name, String want, String got) {
        boolean ok = want == null ? got == null : want.equals(got);
        check(name, ok, "want=" + want + " got=" + got);
    }

    private static void eqi(String name, int want, int got) {
        check(name, want == got, "want=" + want + " got=" + got);
    }

    // ==================== 1. sources.json 解析 ====================

    private static void testSourceJsonParse() {
        String json = "{\"version\":1,\"ai\":{\"enabled\":false},\"ocs\":["
                + "{\"name\":\"题库A\",\"url\":\"http://a.test/q\",\"method\":\"get\","
                + "\"headers\":\"X-Key: 123\\nAccept: application/json\","
                + "\"body\":\"q=${title}&t=${type}\",\"contentType\":\"json\","
                + "\"answerPath\":\"data.answer\",\"enabled\":true,\"updatedAt\":1700000000000},"
                + "{\"name\":\"题库B\",\"url\":\"http://b.test/q\",\"method\":\"POST\","
                + "\"body\":\"{\\\"question\\\":\\\"${title}\\\"}\",\"enabled\":false}]}";

        check("aiEnabled=false 被读出", !BankSources.aiEnabled(json), "aiEnabled=" + BankSources.aiEnabled(json));
        List<BankSource> ocs = BankSources.listOcs(json);
        eqi("ocs 条数", 2, ocs.size());

        BankSource a = ocs.get(0);
        eq("A.name", "题库A", a.name);
        eq("A.url", "http://a.test/q", a.url);
        eq("A.method 归一化大写", "GET", a.method);
        eq("A.headers", "X-Key: 123\nAccept: application/json", a.headers);
        eq("A.body", "q=${title}&t=${type}", a.body);
        eq("A.contentType", "json", a.contentType);
        eq("A.answerPath", "data.answer", a.answerPath);
        eq("A.type", "ocs", a.type);
        check("A.enabled=true", a.enabled, "enabled=" + a.enabled);
        check("A.updatedAt 保留", a.updatedAt == 1700000000000L, "updatedAt=" + a.updatedAt);

        BankSource b = ocs.get(1);
        eq("B.method POST 保留", "POST", b.method);
        check("B.enabled=false", !b.enabled, "enabled=" + b.enabled);
        eq("B.answerPath 缺省空", "", b.answerPath);
        eq("B.contentType 缺省 json", "json", b.contentType);
    }

    // ==================== 2. 归一化 ====================

    private static void testNormalize() {
        BankSource s = new BankSource();
        s.type = null;
        s.name = "  名字  ";
        s.method = "  PoSt ";
        s.contentType = " JSON ";
        s.url = "  http://x/  ";
        s.answerPath = " data.answer ";
        s.normalize();
        eq("type 缺省 local", "local", s.type);
        eq("name trim", "名字", s.name);
        eq("method POST", "POST", s.method);
        eq("contentType 小写", "json", s.contentType);
        eq("url trim", "http://x/", s.url);
        eq("answerPath trim", "data.answer", s.answerPath);

        BankSource t = new BankSource();
        t.method = "PUT";
        t.normalize();
        eq("非 POST 一律回落 GET", "GET", t.method);
        eq("contentType 缺省", "json", t.contentType);
        eq("answerPath 缺省", "", t.answerPath);
    }

    // ==================== 3. sources.json 往返 ====================

    private static void testSourcesRoundtrip() {
        List<BankSource> list = new ArrayList<BankSource>();
        BankSource a = BankSource.ocs("A库", "http://a/?q=${title}");
        a.body = "q=${title}";
        a.answerPath = "data.answer";
        a.headers = "Authorization: Bearer t\nX-A: 1";
        list.add(a);
        BankSource b = BankSource.ocs("B库", "http://b/");
        b.enabled = false;
        list.add(b);

        String json = BankSources.build(true, list);
        List<BankSource> back = BankSources.listOcs(json);
        eqi("往返条数", 2, back.size());
        eq("往返顺序 0", "A库", back.get(0).name);
        eq("往返顺序 1", "B库", back.get(1).name);
        eq("往返 url 占位符保留", "http://a/?q=${title}", back.get(0).url);
        eq("往返 headers", "Authorization: Bearer t\nX-A: 1", back.get(0).headers);
        eq("往返 answerPath", "data.answer", back.get(0).answerPath);
        check("往返 enabled 保留", back.get(0).enabled && !back.get(1).enabled,
                back.get(0).enabled + "/" + back.get(1).enabled);
        check("往返 ai=true", BankSources.aiEnabled(json), "aiEnabled=" + BankSources.aiEnabled(json));
    }

    // ==================== 4. AI 默认开关 ====================

    private static void testAiDefault() {
        check("空串 → AI 默认启用", BankSources.aiEnabled(""), "empty");
        check("null → AI 默认启用", BankSources.aiEnabled((String) null), "null");
        check("坏的 json → AI 默认启用", BankSources.aiEnabled("{oops"), "broken");
        check("没有 ai 字段 → 默认启用", BankSources.aiEnabled("{\"ocs\":[]}"), "no ai key");
        check("ai.enabled=false → 关",
                !BankSources.aiEnabled("{\"ai\":{\"enabled\":false}}"), "explicit false");
        check("ai.enabled=true → 开",
                BankSources.aiEnabled("{\"ai\":{\"enabled\":true}}"), "explicit true");
    }

    // ==================== 5. build 的过滤 / 上限 ====================

    private static void testBuildFilters() {
        List<BankSource> list = new ArrayList<BankSource>();
        BankSource noUrl = BankSource.ocs("没有URL", "");
        BankSource noName = BankSource.ocs("", "http://x/");
        BankSource good = BankSource.ocs("好的", "http://good/");
        BankSource ai = BankSource.ai(true);
        list.add(noUrl);
        list.add(noName);
        list.add(ai);
        list.add(good);

        String json = BankSources.build(false, list);
        List<BankSource> back = BankSources.listOcs(json);
        eqi("只留 name+url 都有的 OCS", 1, back.size());
        eq("留下的那条", "好的", back.get(0).name);
        check("ai 不写进 ocs 数组", json.indexOf("\"AI 模型作答\"") < 0, json);
        check("ai.enabled=false 已写盘", json.indexOf("\"ai\":{\"enabled\":false}") > 0, json);
    }

    // ==================== 6. index.json / 列表行带类型标记 ====================

    private static void testIndexJson() {
        List<BankSource> rows = new ArrayList<BankSource>();
        rows.add(BankSource.local("本地库1", true, 12, 1690000000000L));
        rows.add(BankSource.ocs("在线1", "http://o/"));
        rows.add(BankSource.ai(true));
        String json = BankSource.jsonArray(rows);

        check("local 行有 type", json.indexOf("\"type\":\"local\"") > 0, "local type");
        check("ocs 行有 type", json.indexOf("\"type\":\"ocs\"") > 0, "ocs type");
        check("ai 行有 type", json.indexOf("\"type\":\"ai\"") > 0, "ai type");
        check("local 行带条数", json.indexOf("\"count\":12") > 0, "count");
        check("ocs 行带 url", json.indexOf("\"url\":\"http://o/\"") > 0, "url");

        List<BankSource> back = BankSource.listFromJson(MiniJson.parse(json));
        eqi("行数往返", 3, back.size());
        eq("行 0 type", "local", back.get(0).type);
        eq("行 0 标签", "本地", back.get(0).typeLabel());
        eq("行 0 detail", "12 条", back.get(0).detail());
        eq("行 1 标签", "在线", back.get(1).typeLabel());
        eq("行 2 标签", "AI", back.get(2).typeLabel());
        eq("行 2 名字固定", "AI 模型作答", back.get(2).name);
        check("ai 行 detail 说明已停用文案", BankSource.ai(false).detail().indexOf("取消勾选") >= 0,
                BankSource.ai(false).detail());
    }

    // ==================== 7. 合并下发布载荷 → BankIndex（目标进程侧） ====================

    private static void makeIndexPayload() {
    }

    private static void testMergedPayload() {
        String payload = "{\"stamp\":\"abc-3\","
                + "\"ai\":{\"enabled\":false},"
                + "\"ocs\":["
                + "{\"type\":\"ocs\",\"name\":\"在线1\",\"url\":\"http://o1/?q=${title}\","
                + "\"method\":\"GET\",\"enabled\":true,\"body\":\"q=${title}\",\"answerPath\":\"data.answer\"},"
                + "{\"type\":\"ocs\",\"name\":\"在线2\",\"url\":\"http://o2/\",\"enabled\":false}"
                + "],"
                + "\"banks\":[{\"name\":\"本地1\",\"items\":["
                + "{\"stem\":\"1+1 等于几\",\"options\":[\"A. 1\",\"B. 2\"],\"answer\":\"B\",\"type\":\"single\"}"
                + "]}]}";

        BankIndex idx = BankIndex.fromJson(payload);
        check("payload 能解析", idx != null, "idx");
        check("本地题已加载", idx.size() == 1, "size=" + idx.size());
        check("AI 开关=false 传到了目标进程", !idx.aiEnabled, "aiEnabled=" + idx.aiEnabled);
        eqi("只下发启用的在线源", 1, idx.ocs.size());
        eq("在线源名字", "在线1", idx.ocs.get(0).name);
        eq("在线源 method", "GET", idx.ocs.get(0).method);

        // 老载荷（没有 ai / ocs 字段）→ AI 默认启用、在线源为空，老行为不变
        BankIndex old = BankIndex.fromJson("{\"stamp\":\"old\",\"banks\":[]}");
        check("老载荷 AI 默认启用", old.aiEnabled, "aiEnabled=" + old.aiEnabled);
        eqi("老载荷在线源 0 条", 0, old.ocs.size());

        // 本地命中优先：本地有这道题 → lookup 直接命中，不需要走到在线 / AI
        BankIndex.Match m = idx.lookup("1+1 等于几", java.util.Arrays.asList("1", "2"));
        check("本地命中", m != null && "B".equals(m.answer), m == null ? "null" : m.answer + "/" + m.level);
    }

    // ==================== 8. 顺序 ====================

    private static void testOrder() {
        List<BankSource> list = new ArrayList<BankSource>();
        list.add(BankSource.ocs("一号", "http://1/"));
        list.add(BankSource.ocs("二号", "http://2/"));
        list.add(BankSource.ocs("三号", "http://3/"));
        String json = BankSources.build(true, list);
        List<BankSource> back = BankSources.listOcs(json);

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < back.size(); i++) {
            sb.append(back.get(i).name);
        }
        eq("保存顺序保持一致", "一号二号三号", sb.toString());

        // 模拟 moveOcs(delta=-1) 对「二号」的结果（与 BankSources.moveOcs 同样的换位逻辑）
        List<BankSource> moved = new ArrayList<BankSource>(back);
        int i = 1;
        int j = i - 1;
        BankSource tmp = moved.get(i);
        moved.set(i, moved.get(j));
        moved.set(j, tmp);
        StringBuilder sb2 = new StringBuilder();
        for (int k = 0; k < moved.size(); k++) {
            sb2.append(moved.get(k).name);
        }
        eq("上移后的顺序", "二号一号三号", sb2.toString());

        // 查询顺序 = 列表顺序：第一个启用的在线源先被问到
        List<BankSource> asked = new ArrayList<BankSource>();
        for (int k = 0; k < moved.size(); k++) {
            if (moved.get(k).enabled) {
                asked.add(moved.get(k));
            }
        }
        eq("首个被查询的源", "二号", asked.get(0).name);
    }

    // ==================== 9. 占位符替换 ====================

    private static void testFill() {
        String title = "下列哪个是质数?";
        String type = "single";
        String opts = "A. 4\nB. 7";

        String raw = OcsClient.fill("q=${title}&t=${type}&o=${options}", title, type, opts, false);
        eq("原样替换（POST JSON / 文本用）",
                "q=下列哪个是质数?&t=single&o=A. 4\nB. 7", raw);

        String enc = OcsClient.fill("q=${title}", title, type, opts, true);
        eq("URL 编码替换", "q=%E4%B8%8B%E5%88%97%E5%93%AA%E4%B8%AA%E6%98%AF%E8%B4%A8%E6%95%B0%3F", enc);

        eq("未知占位符 → 空", "x=&y=1", OcsClient.fill("x=${nope}&y=1", title, type, opts, false));
        eq("大小写不敏感 ${TITLE}", "a", OcsClient.fill("${TITLE}", "a", "single", "", false));
        eq("null 模板 → 空串", "", OcsClient.fill(null, "a", "b", "c", false));
    }

    // ==================== 10. URL 构造 ====================

    private static void testBuildUrl() {
        BankSource get = BankSource.ocs("g", "http://h.test/q?t=${type}");
        get.body = "q=${title}";
        String u = OcsClient.buildUrl(get, "1+1", "single", "A. 1");
        check("GET：占位符进 URL 且拼上 query",
                u.startsWith("http://h.test/q?t=single") && u.indexOf("q=1%2B1") > 0, u);

        BankSource post = BankSource.ocs("p", "http://h.test/q");
        post.method = "POST";
        post.body = "{\"question\":\"${title}\"}";
        String u2 = OcsClient.buildUrl(post, "1+1", "single", "A. 1");
        eq("POST：body 不进 query", "http://h.test/q", u2);

        BankSource plain = BankSource.ocs("a", "http://h.test/q");
        plain.body = "q=${title}";
        check("GET 自动补 ?", "http://h.test/q?q=1%2B1".equals(OcsClient.buildUrl(plain, "1+1", "single", "")),
                OcsClient.buildUrl(plain, "1+1", "single", ""));
    }

    private static void testAppendQuery() {
        eq("无 ? 时补 ?", "http://h/a?x=1", OcsClient.appendQuery("http://h/a", "x=1"));
        eq("已有 ? 用 &", "http://h/a?y=2&x=1", OcsClient.appendQuery("http://h/a?y=2", "x=1"));
        eq("空参数不动", "http://h/a", OcsClient.appendQuery("http://h/a", "  "));
        eq("带 ? 前缀的参数去掉前缀", "http://h/a?x=1", OcsClient.appendQuery("http://h/a", "?x=1"));
    }

    // ==================== 11. 响应解析 ====================

    private static void testExtract() {
        String body = "{\"code\":1,\"data\":{\"question\":\"1+1\",\"answer\":\"B\"}}";
        eq("answerPath=data.answer", "B", OcsClient.extractAnswer(body, "data.answer", "json"));
        eq("answerPath 留空 → 默认候选", "B", OcsClient.extractAnswer(body, "", "json"));
        eq("answer 在顶层", "C",
                OcsClient.extractAnswer("{\"answer\":\"C\"}", "", "json"));
        eq("result 在顶层", "D",
                OcsClient.extractAnswer("{\"result\":\"D\"}", "", "json"));
        eq("数组 data[1]", "2",
                OcsClient.extractAnswer("{\"data\":[\"question\",\"2\"]}", "data[1]", "json"));
        eq("text 模式整段就是答案", "对",
                OcsClient.extractAnswer("  对 \n", "", "text"));
        eq("无答案 → 未命中", null,
                OcsClient.extractAnswer("{\"data\":{\"answer\":\"无答案\"}}", "data.answer", "json"));
        eq("undefined → 未命中", null,
                OcsClient.extractAnswer("{\"answer\":\"undefined\"}", "", "json"));
        eq("空串 → 未命中", null,
                OcsClient.extractAnswer("{\"answer\":\"  \"}", "", "json"));
        eq("不存在的路径 → 未命中", null,
                OcsClient.extractAnswer("{\"answer\":\"A\"}", "data.answer", "json"));
        eq("非 JSON 体 → 未命中", null,
                OcsClient.extractAnswer("<html>404</html>", "data.answer", "json"));
        eq("嵌套 data.data.answer", "AB",
                OcsClient.extractAnswer("{\"data\":{\"data\":{\"answer\":\"AB\"}}}", "", "json"));
        eq("数字答案转字符串", "42",
                OcsClient.extractAnswer("{\"answer\":42}", "", "json"));
    }
}
