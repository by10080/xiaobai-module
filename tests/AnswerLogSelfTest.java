package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.List;

/**
 * v1.9 答题日志（AnswerLog）纯 Java 单元测试：格式化 → 解析往返、超长截断、题型标签、
 * 时间短标签、来源小字，以及用内存版「存储」模拟清空 / 去重 / 倒序。
 * 不依赖 Android，javac + java 直接跑。
 *
 * 跑法（工程根目录）：
 *   javac -encoding UTF-8 -d build/testcls \
 *       app/src/main/java/com/xiaobai/quiz/AnswerLog.java tests/AnswerLogSelfTest.java
 *   java -cp build/testcls com.xiaobai.quiz.AnswerLogSelfTest
 */
public final class AnswerLogSelfTest {

    private static int pass = 0;
    private static int fail = 0;

    private AnswerLogSelfTest() {
    }

    public static void main(String[] args) {
        System.out.println("=== AnswerLogSelfTest v1.9 开始 ===");
        testRoundTrip();
        testPipeAndNewlineEscaped();
        testLongStemClamp();
        testTypeLabel();
        testShortTime();
        testSourceText();
        testTypeLabelRoundTrip();
        testMultiEntryParse();
        testStoreDedupOrderClear();
        System.out.println("=== AnswerLogSelfTest 结束：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ==================== 往返 ====================

    private static void testRoundTrip() {
        section("格式 → 解析 往返");
        String line = AnswerLog.formatEntry("2026-01-05 09:52:31", "单选",
                "小肠吸收营养物质的主要部位是？", "A",
                "本地题库命中 · 生理学 · 级别 exact · 分数 1.0");
        eq("一行只有一个前缀", countOf(line, AnswerLog.PREFIX), 1);
        AnswerLog.Entry e = AnswerLog.decodeLine(line);
        notNull("能解析出 Entry", e);
        eq("time 往返", e.time, "2026-01-05 09:52:31");
        eq("type 往返", e.type, "单选");
        eq("question 往返", e.question, "小肠吸收营养物质的主要部位是？");
        eq("answer 往返", e.answer, "A");
        eq("explanation 往返", e.explanation, "本地题库命中 · 生理学 · 级别 exact · 分数 1.0");
        eq("formatRecord 带 now（yyyy-MM-dd HH:mm:ss 长度 19）",
                AnswerLog.formatRecord("填空", "题干", "答案", "AI 模型").length() > 19, true);
    }

    private static void testPipeAndNewlineEscaped() {
        section("竖线 / 换行被转义，仍能一行切 5 段");
        String q = "题干里\n有换行|还有竖线\r回车";
        String a = "A|B\nC";
        String line = AnswerLog.formatEntry("2026-01-05 09:52:31", "多选", q, a, "AI 模型 · 主线路");
        eq("转义后不含半角竖线（前缀里的 1 个除外）", countOf(line, "|"), 5);
        eq("不含换行", line.indexOf('\n') < 0 && line.indexOf('\r') < 0, true);
        eq("竖线变全角", line.indexOf('\uFF5C') >= 0, true);
        AnswerLog.Entry e = AnswerLog.decodeLine(line);
        eq("换行压成空格", e.question, "题干里 有换行｜还有竖线 回车");
        eq("答案里的竖线也全角", e.answer, "A｜B C");
    }

    private static void testLongStemClamp() {
        section("超长截断（题干 1200 / 答案 600 / 说明 1400）");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            sb.append('题');
        }
        String stem = sb.toString();

        StringBuilder ab = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            ab.append('答');
        }
        StringBuilder ex = new StringBuilder();
        for (int i = 0; i < 4000; i++) {
            ex.append('述');
        }

        String line = AnswerLog.formatEntry("2026-01-05 09:52:31", "简答", stem, ab.toString(), ex.toString());
        AnswerLog.Entry e = AnswerLog.decodeLine(line);
        eq("题干截到 1200 字 + 省略号", e.question.length(), AnswerLog.MAX_QUESTION_CHARS + 1);
        eq("题干末尾是省略号", e.question.endsWith("…"), true);
        eq("答案截到 600 字 + 省略号", e.answer.length(), AnswerLog.MAX_ANSWER_CHARS + 1);
        eq("说明截到 1400 字 + 省略号", e.explanation.length(), AnswerLog.MAX_EXPLANATION_CHARS + 1);
        eq("仍只有 1 个前缀", countOf(line, AnswerLog.PREFIX), 1);
        // 1200 字题干要能原样拿回来（未截断部分）
        eq("前 1200 字内容未损", e.question.substring(0, 1200).equals(stem.substring(0, 1200)), true);

        // 999 字的题干不截断
        StringBuilder k = new StringBuilder();
        for (int i = 0; i < 999; i++) {
            k.append('甲');
        }
        AnswerLog.Entry e2 = AnswerLog.decodeLine(
                AnswerLog.formatEntry("2026-01-05 09:52:31", "单选", k.toString(), "A", "AI 模型"));
        eq("999 字题干不截断", e2.question.length(), 999);
        eq("不截断时没有省略号", e2.question.endsWith("…"), false);
    }

    // ==================== 展示辅助 ====================

    private static void testTypeLabel() {
        section("题型标签归一化");
        eq("single → 单选", AnswerLog.typeLabel("single"), "单选");
        eq("multi → 多选", AnswerLog.typeLabel("multi"), "多选");
        eq("judge → 判断", AnswerLog.typeLabel("judge"), "判断");
        eq("fill → 填空", AnswerLog.typeLabel("fill"), "填空");
        eq("essay → 简答", AnswerLog.typeLabel("essay"), "简答");
        eq("大写 MULTI → 多选", AnswerLog.typeLabel("MULTI"), "多选");
        eq("旧标签 选择", AnswerLog.typeLabel("选择"), "选择");
        eq("旧标签 填空", AnswerLog.typeLabel("填空"), "填空");
        eq("旧标签 简答", AnswerLog.typeLabel("简答"), "简答");
        eq("未知 questionType 原样显示", AnswerLog.typeLabel("组合题"), "组合题");
        eq("空 → 未知", AnswerLog.typeLabel(null), "未知");
    }

    private static void testShortTime() {
        section("时间短标签");
        eq("yyyy-MM-dd HH:mm:ss → MM-dd HH:mm",
                AnswerLog.shortTime("2026-12-31 09:52:07"), "12-31 09:52");
        eq("短得没法切就原样", AnswerLog.shortTime("12-31 09:52"), "12-31 09:52");
        eq("空串原样", AnswerLog.shortTime(null), "");
        eq("非日期形状原样", AnswerLog.shortTime("abc"), "abc");
    }

    private static void testSourceText() {
        section("来源小字");
        eq("空 → 兜底 AI 模型", AnswerLog.sourceText(""), "来源：AI 模型");
        eq("null → 兜底 AI 模型", AnswerLog.sourceText(null), "来源：AI 模型");
        eq("题库来源原样",
                AnswerLog.sourceText("本地题库命中 · 生理学 · 级别 exact · 分数 1.0"),
                "本地题库命中 · 生理学 · 级别 exact · 分数 1.0");
        eq("AI 线路原样", AnswerLog.sourceText("AI 模型 · DeepSeek"), "AI 模型 · DeepSeek");
    }

    private static void testTypeLabelRoundTrip() {
        section("题库命中 → 日志行完整往返");
        List<String> types = new ArrayList<String>();
        types.add("单选");
        types.add("多选");
        types.add("判断");
        types.add("填空");
        types.add("简答");
        for (int i = 0; i < types.size(); i++) {
            String t = types.get(i);
            String line = AnswerLog.formatEntry("2026-01-0" + (i + 1) + " 09:52:31", t,
                    "第 " + (i + 1) + " 道题题干", "A、B", "本地题库命中 · bank" + i + " · 级别 contains · 分数 0.85");
            AnswerLog.Entry e = AnswerLog.decodeLine(line);
            eq(t + " 题型往返", e.type, t);
            eq(t + " 标签展示", AnswerLog.typeLabel(e.type), t);
        }
    }

    private static void testMultiEntryParse() {
        section("一段文本里多行 → 多个 Entry");
        String text = AnswerLog.formatEntry("2026-01-05 09:52:31", "单选", "题一", "A", "AI 模型 · 主线路")
                + "\n"
                + AnswerLog.formatEntry("2026-01-05 09:53:02", "多选", "题二", "ABD", "在线题库命中 · ocsSrc")
                + "\n"
                + "无关日志行：答题记录不是我\n"
                + AnswerLog.formatEntry("2026-01-05 09:54:00", "判断", "题三", "正确", "AI 模型 · 备用线路");
        List<AnswerLog.Entry> list = AnswerLog.parse(text);
        eq("解析出 3 条", list.size(), 3);
        eq("第一条答案", list.get(0).answer, "A");
        eq("第二条答案", list.get(1).answer, "ABD");
        eq("第三条题型", list.get(2).type, "判断");
        eq("缺字段的行被丢掉", AnswerLog.parse("答题记录|2026").size(), 0);
    }

    // ==================== 存储行为（内存版，与 AnswerHistoryStore 同逻辑） ====================

    /**
     * 用内存列表复刻 AnswerHistoryStore 的三个行为：按 key（time+type+question+answer）去重、
     * 按时间倒序（最新的在最前）、清空。真机上相同的读写走 filesDir/answer_history.log。
     */
    private static void testStoreDedupOrderClear() {
        section("去重 / 倒序 / 清空（与 AnswerHistoryStore 同逻辑）");
        List<AnswerLog.Entry> mem = new ArrayList<AnswerLog.Entry>();
        merge(mem, AnswerLog.formatEntry("2026-01-05 09:52:31", "单选", "题一", "A", "AI"));
        merge(mem, AnswerLog.formatEntry("2026-01-05 09:53:31", "多选", "题二", "ABD", "本地题库命中 · x"));
        merge(mem, AnswerLog.formatEntry("2026-01-05 09:52:31", "单选", "题一", "A", "AI"));
        eq("同 key 重复写只留一条", mem.size(), 2);
        sortDesc(mem);
        eq("倒序：最新在最前", mem.get(0).time, "2026-01-05 09:53:31");
        eq("倒序：旧的在后面", mem.get(1).time, "2026-01-05 09:52:31");
        eq("日志页统计用第一条的时间", AnswerLog.shortTime(mem.get(0).time), "01-05 09:53");

        mem.clear();
        eq("清空后 0 条", mem.size(), 0);
        eq("清空后统计文案走空态", mem.isEmpty(), true);
    }

    private static void merge(List<AnswerLog.Entry> mem, String line) {
        AnswerLog.Entry e = AnswerLog.decodeLine(line);
        if (e == null) {
            return;
        }
        for (int i = 0; i < mem.size(); i++) {
            if (mem.get(i).key().equals(e.key())) {
                return;
            }
        }
        mem.add(e);
    }

    private static void sortDesc(List<AnswerLog.Entry> mem) {
        for (int i = 1; i < mem.size(); i++) {
            for (int j = i; j > 0 && mem.get(j).time.compareTo(mem.get(j - 1).time) > 0; j--) {
                AnswerLog.Entry t = mem.get(j);
                mem.set(j, mem.get(j - 1));
                mem.set(j - 1, t);
            }
        }
    }

    // ==================== 断言 ====================

    private static int countOf(String s, String sub) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }

    private static void section(String name) {
        System.out.println("\n--- " + name + " ---");
    }

    private static void notNull(String name, Object v) {
        if (v != null) {
            pass++;
            System.out.println("  PASS " + name);
        } else {
            fail++;
            System.out.println("  FAIL " + name + "（解析为空）");
        }
    }

    private static void eq(String name, Object actual, Object expected) {
        boolean same = expected == null ? actual == null : expected.equals(actual);
        if (same) {
            pass++;
            System.out.println("  PASS " + name + " =" + shown(actual));
        } else {
            fail++;
            System.out.println("  FAIL " + name + "  actual=" + shown(actual) + "  expected=" + shown(expected));
        }
    }

    private static String shown(Object v) {
        String s = String.valueOf(v);
        return s.length() > 60 ? "[" + s.length() + " 字] " + s.substring(0, 60) + "…" : s;
    }
}
