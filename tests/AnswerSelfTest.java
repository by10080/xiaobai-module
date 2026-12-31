package com.xiaobai.quiz;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * v1.5 答案解析 / 文本上限的纯 Java 单元测试（不依赖 Android，javac + java 直接跑）。
 *
 * 覆盖：
 *   - 多字母解析（ABD / A、B、D / A B D / 答案：A,B,D，多选收全、单选只取第一个）
 *   - 判断题词映射（正确 / 错误 / 对 / 错 / √ / × / True / False）
 *   - 答案正文抽取（「最终答案：」行优先、代码围栏、全文兜底）
 *   - 题干 / 选项 / 整页的截断上限（12000 / 4000 / 40000），并静态核对 extract.js 里的 CAP_*
 *   - 题目内容指纹（同一题反复抽取指纹不变；选项变了指纹要变）
 *
 * 跑法（工程根目录）：
 *   javac -encoding UTF-8 -d build/testcls \
 *       app/src/main/java/com/xiaobai/quiz/Question.java \
 *       app/src/main/java/com/xiaobai/quiz/AnswerParser.java \
 *       tests/AnswerSelfTest.java
 *   java -cp build/testcls com.xiaobai.quiz.AnswerSelfTest
 */
public final class AnswerSelfTest {

    private static int pass = 0;
    private static int fail = 0;

    private AnswerSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== AnswerSelfTest v1.5 开始 ===");
        testMultiLetters();
        testSingleLetter();
        testTokenFilter();
        testJudgeMapping();
        testAnswerBody();
        testUnparseable();
        testClamp();
        testExtractJsCaps();
        testContentHash();
        testSameAnswer();
        System.out.println("=== AnswerSelfTest 结束：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ==================== 多选收全 ====================

    private static void testMultiLetters() {
        section("多选字母收全");
        List<String> letters = Arrays.asList("A", "B", "C", "D", "E");
        List<String> texts = Arrays.asList("甲", "乙", "丙", "丁", "戊");
        eq("连写 ABD", AnswerParser.parseChoice("ABD", letters, texts, true, false), "ABD");
        eq("顿号 A、B、D", AnswerParser.parseChoice("A、B、D", letters, texts, true, false), "ABD");
        eq("空格 A B D", AnswerParser.parseChoice("A B D", letters, texts, true, false), "ABD");
        eq("逗号 A,B,D", AnswerParser.parseChoice("A,B,D", letters, texts, true, false), "ABD");
        eq("答案前缀", AnswerParser.parseChoice("答案：A、B、D", letters, texts, true, false), "ABD");
        eq("最终答案前缀", AnswerParser.parseChoice("最终答案：ABD", letters, texts, true, false), "ABD");
        eq("全角 ＡＢＤ", AnswerParser.parseChoice("ＡＢＤ", letters, texts, true, false), "ABD");
        eq("小写 abd", AnswerParser.parseChoice("abd", letters, texts, true, false), "ABD");
        eq("重复字母 AAB", AnswerParser.parseChoice("AAB", letters, texts, true, false), "AB");
        eq("含无效字母 ABF", AnswerParser.parseChoice("ABF", letters, texts, true, false), "AB");
        eq("不存在的字母 Z", AnswerParser.parseChoice("Z", letters, texts, true, false), "");
        eq("抄选项文字", AnswerParser.parseChoice("乙", letters, texts, true, false), "B");
        eq("多选框里只写一个", AnswerParser.parseChoice("C", letters, texts, true, false), "C");
    }

    private static void testSingleLetter() {
        section("单选只取第一个");
        List<String> letters = Arrays.asList("A", "B", "C", "D");
        List<String> texts = Arrays.asList("甲", "乙", "丙", "丁");
        eq("ABD → A", AnswerParser.parseChoice("ABD", letters, texts, false, false), "A");
        eq("答案：C", AnswerParser.parseChoice("答案：C", letters, texts, false, false), "C");
        eq("最终答案：B", AnswerParser.parseChoice("最终答案：B", letters, texts, false, false), "B");
    }

    private static void testTokenFilter() {
        section("英文单词不误判");
        List<String> letters = Arrays.asList("A", "B", "C", "D");
        List<String> texts = Arrays.asList("甲", "乙", "丙", "丁");
        // ABOUT 里含 A/B 但整词超出 A-H，不该被当成选项
        eq("ABOUT 不算答案", AnswerParser.parseChoice("ABOUT", letters, texts, true, false), "");
        eq("Apple 不算答案", AnswerParser.parseChoice("Apple", letters, texts, true, false), "");
    }

    // ==================== 判断题 ====================

    private static void testJudgeMapping() {
        section("判断题词映射");
        List<String> letters = Arrays.asList("A", "B");
        List<String> texts = Arrays.asList("正确", "错误");
        eq("字母 A", AnswerParser.parseChoice("A", letters, texts, false, true), "A");
        eq("字母 B", AnswerParser.parseChoice("B", letters, texts, false, true), "B");
        eq("正确", AnswerParser.parseChoice("正确", letters, texts, false, true), "A");
        eq("错误", AnswerParser.parseChoice("错误", letters, texts, false, true), "B");
        eq("对", AnswerParser.parseChoice("对", letters, texts, false, true), "A");
        eq("错", AnswerParser.parseChoice("错", letters, texts, false, true), "B");
        eq("√", AnswerParser.parseChoice("√", letters, texts, false, true), "A");
        eq("×", AnswerParser.parseChoice("×", letters, texts, false, true), "B");
        eq("True", AnswerParser.parseChoice("True", letters, texts, false, true), "A");
        eq("False", AnswerParser.parseChoice("False", letters, texts, false, true), "B");
        eq("不正确 → 错误", AnswerParser.parseChoice("不正确", letters, texts, false, true), "B");
        eq("最终答案：正确", AnswerParser.parseChoice("最终答案：正确", letters, texts, false, true), "A");
        // 选项顺序反过来（先错误后正确）也要按词的选项对位
        List<String> texts2 = Arrays.asList("错误", "正确");
        eq("倒序选项 正确 → B", AnswerParser.parseChoice("正确", letters, texts2, false, true), "B");
        eq("倒序选项 错误 → A", AnswerParser.parseChoice("错误", letters, texts2, false, true), "A");
    }

    // ==================== 答案正文 ====================

    private static void testAnswerBody() {
        section("答案正文抽取");
        eq("最终答案行优先", AnswerParser.answerBody("先看题干……\n最终答案：ABD"), "ABD");
        eq("多条取最后一条", AnswerParser.answerBody("答案：A\n最终答案：C"), "C");
        eq("代码围栏", AnswerParser.answerBody("```\nC\n```"), "C");
        eq("没有前缀走全文", AnswerParser.answerBody("B"), "B");
        eq("多行填空保留", AnswerParser.answerBody("北京\n上海"), "北京\n上海");
        eq("空", AnswerParser.answerBody(null), "");
        eq("推理文字不吞答案",
                AnswerParser.parseChoice("先看题干……\n最终答案：ABD", Arrays.asList("A", "B", "D"),
                        Arrays.asList("甲", "乙", "丙"), true, false), "ABD");
    }

    private static void testUnparseable() {
        section("解析不出来就返回空（调用方跳过，不乱点）");
        List<String> letters = Arrays.asList("A", "B");
        List<String> texts = Arrays.asList("甲", "乙");
        eq("不知道", AnswerParser.parseChoice("不知道", letters, texts, false, false), "");
        eq("空回复", AnswerParser.parseChoice("   ", letters, texts, false, false), "");
        eq("null", AnswerParser.parseChoice(null, letters, texts, false, false), "");
    }

    // ==================== 文本截断 ====================

    private static void testClamp() {
        section("文本截断上限");
        eq("题干 12000 上限", AnswerParser.clamp(repeat('长', 20000), AnswerParser.CAP_TITLE).length(), 12000);
        eq("题干 1000 不截", AnswerParser.clamp(repeat('长', 1000), AnswerParser.CAP_TITLE).length(), 1000);
        eq("选项 4000 上限", AnswerParser.clamp(repeat('选', 5000), AnswerParser.CAP_OPTION).length(), 4000);
        eq("整页 40000 上限", AnswerParser.clamp(repeat('页', 90000), AnswerParser.CAP_PAGE_TEXT).length(), 40000);
        eq("常量值", AnswerParser.CAP_TITLE + "/" + AnswerParser.CAP_OPTION + "/" + AnswerParser.CAP_PAGE_TEXT,
                "12000/4000/40000");
        eq("null → 空串", AnswerParser.clamp(null, 100), "");
    }

    private static void testExtractJsCaps() throws Exception {
        section("extract.js 里的上限与旧截断已清掉");
        String js = readFile("app/src/main/assets/js/extract.js");
        contains("CAP_TITLE = 12000", js, "var CAP_TITLE = 12000;");
        contains("CAP_OPTION = 4000", js, "var CAP_OPTION = 4000;");
        contains("CAP_PAGE_TEXT = 40000", js, "var CAP_PAGE_TEXT = 40000;");
        contains("CAP_MATERIAL = 6000", js, "var CAP_MATERIAL = 6000;");
        for (String bad : new String[]{"substring(0, 300)", "substring(0, 600)", "substring(0, 4000)"}) {
            if (js.indexOf(bad) >= 0) {
                fail("旧截断残留", bad);
            } else {
                pass++;
            }
        }
        contains("稳定 qid makeQid", js, "function makeQid(");
        contains("材料抓取 materialOf", js, "function materialOf(");
        contains("选项卡片收窄 narrowCard", js, "function narrowCard(");
        contains("多题切分 buildOptionBlock", js, "function buildOptionBlock(");
    }

    // ==================== 内容指纹 ====================

    private static void testContentHash() {
        section("题目内容指纹（去重靠它）");
        Question a = question("下列说法正确的是？", "A", "甲", "B", "乙");
        Question b = question("下列说法正确的是？", "A", "甲", "B", "乙");
        eq("同一题指纹相同", AnswerParser.contentHash(a), AnswerParser.contentHash(b));

        Question c = question("下列说法正确的是？", "A", "甲", "B", "丙");
        if (AnswerParser.contentHash(a).equals(AnswerParser.contentHash(c))) {
            fail("选项变了指纹应变", AnswerParser.contentHash(c));
        } else {
            pass++;
        }
        Question d = question("下列说法正确 的是？", "A", "甲", "B", "乙");
        eq("空白差异不影响指纹", AnswerParser.contentHash(a), AnswerParser.contentHash(d));

        Question e = question("另一道题？", "A", "甲", "B", "乙");
        if (AnswerParser.contentHash(a).equals(AnswerParser.contentHash(e))) {
            fail("题干变了指纹应变", AnswerParser.contentHash(e));
        } else {
            pass++;
        }
    }

    private static void testSameAnswer() {
        section("答案等值比较（多次采样投票用）");
        yes("ABD vs ADB", AnswerParser.sameAnswer("ABD", "ADB"));
        yes("abd vs ABD", AnswerParser.sameAnswer("abd", "ABD"));
        yes("A、B vs AB", AnswerParser.sameAnswer("A、B", "AB"));
        no("A vs B", AnswerParser.sameAnswer("A", "B"));
        no("空 vs A", AnswerParser.sameAnswer("", "A"));
        yes("北京 vs 北 京", AnswerParser.sameAnswer("北京", "北 京"));
    }

    // ==================== 工具 ====================

    private static Question question(String title, String... optPairs) {
        Question q = new Question();
        q.id = "test";
        q.title = title;
        for (int i = 0; i + 1 < optPairs.length; i += 2) {
            q.options.add(new Question.Option(optPairs[i], optPairs[i + 1], false));
        }
        return q;
    }

    private static String repeat(char c, int n) {
        char[] cs = new char[n];
        Arrays.fill(cs, c);
        return new String(cs);
    }

    private static String readFile(String path) throws Exception {
        File f = new File(path);
        if (!f.isFile()) {
            throw new IllegalStateException("找不到 " + path + "（请在工程根目录下运行）");
        }
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static void section(String name) {
        System.out.println("\n-- " + name + " --");
    }

    private static void eq(String name, Object actual, Object expected) {
        String a = String.valueOf(actual);
        String e = String.valueOf(expected);
        if (a.equals(e)) {
            pass++;
            System.out.println("PASS  " + name + "  = [" + a + "]");
        } else {
            fail++;
            System.out.println("FAIL  " + name + "  期望 [" + e + "] 实际 [" + a + "]");
        }
    }

    private static void contains(String name, String haystack, String needle) {
        if (haystack != null && haystack.indexOf(needle) >= 0) {
            pass++;
            System.out.println("PASS  " + name);
        } else {
            fail++;
            System.out.println("FAIL  " + name + "  缺少: " + needle);
        }
    }

    private static void yes(String name, boolean v) {
        if (v) {
            pass++;
            System.out.println("PASS  " + name);
        } else {
            fail++;
            System.out.println("FAIL  " + name + "  期望 true");
        }
    }

    private static void no(String name, boolean v) {
        if (!v) {
            pass++;
            System.out.println("PASS  " + name);
        } else {
            fail++;
            System.out.println("FAIL  " + name + "  期望 false");
        }
    }

    private static void fail(String name, String detail) {
        fail++;
        System.out.println("FAIL  " + name + "  " + detail);
    }
}
