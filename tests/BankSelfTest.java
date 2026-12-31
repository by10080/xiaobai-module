package com.xiaobai.quiz;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 本地题库的纯 Java 单元测试（不依赖 Android，javac + java 直接跑）。
 * 覆盖：归一化 / 选项归一化 / 四级匹配（exact、contains、options、bigram）/ 未命中 /
 *       xlsx 解析 / csv 解析 / tsv 解析 / txt 解析（单行与多行块）/ docx 解析 / json 解析 /
 *       去重 / 答案落地（选项文本映射、判断题、填空原样）/ 合并 JSON 反序列化。
 *
 * 跑法：
 *   javac -encoding UTF-8 -d build/testcls \
 *       app/src/main/java/com/xiaobai/quiz/MiniJson.java \
 *       app/src/main/java/com/xiaobai/quiz/BankText.java \
 *       app/src/main/java/com/xiaobai/quiz/BankQuestion.java \
 *       app/src/main/java/com/xiaobai/quiz/BankParser.java \
 *       app/src/main/java/com/xiaobai/quiz/BankIndex.java \
 *       app/src/main/java/com/xiaobai/quiz/BankSource.java \
 *       tests/BankSelfTest.java
 *   java -cp build/testcls com.xiaobai.quiz.BankSelfTest
 */
public final class BankSelfTest {

    private static int pass = 0;
    private static int fail = 0;

    private BankSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("=== BankSelfTest 开始 ===");
        testNormalize();
        testCanonicalOption();
        testExactLevel();
        testContainsLevel();
        testOptionsLevel();
        testBigramLevel();
        testMiss();
        testCsv();
        testTsv();
        testTxtSingleLine();
        testTxtBlock();
        testJson();
        testDedup();
        testXlsx();
        testDocx();
        testResolveOptionText();
        testResolveJudge();
        testResolveFill();
        testMergedJson();
        System.out.println("=== BankSelfTest 结束：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ==================== 用例 ====================

    private static void testNormalize() {
        section("归一化");
        eq("去空格", BankText.normalize(" 中 国 首 都 "), "中国首都");
        eq("去标点", BankText.normalize("《中国》首都，是哪里？"), "中国首都是哪里");
        eq("全角数字", BankText.normalize("４１００"), "4100");
        eq("全角字母", BankText.normalize("ＡＢＣ"), "abc");
        eq("去题号 1.", BankText.normalize("1. 下列哪个正确"), "下列哪个正确");
        eq("去题号 (1)", BankText.normalize("（1）下列哪个正确"), "下列哪个正确");
        eq("去题号 第2题", BankText.normalize("第2题 下列哪个正确"), "下列哪个正确");
        eq("去题号 ①", BankText.normalize("① 下列哪个正确"), "下列哪个正确");
        eq("去题号 1、", BankText.normalize("1、下列哪个正确"), "下列哪个正确");
        eq("小写", BankText.normalize("Java的Final关键字"), "java的final关键字");
        eq("空", BankText.normalize(null), "");
        eq("纯标点", BankText.normalize("（）！？。，"), "");
    }

    private static void testCanonicalOption() {
        section("选项归一化");
        eq("A. 前缀", BankText.canonicalOption("A. 线程共享内存"), "线程共享内存");
        eq("A、前缀", BankText.canonicalOption("a、线程共享内存"), "线程共享内存");
        eq("(A) 前缀", BankText.canonicalOption("（A）线程共享内存"), "线程共享内存");
        eq("A) 前缀", BankText.canonicalOption("A)线程共享内存"), "线程共享内存");
        eq("无前缀", BankText.canonicalOption("线程共享内存"), "线程共享内存");
    }

    private static BankIndex indexWith(BankQuestion... qs) {
        BankIndex idx = new BankIndex();
        for (BankQuestion q : qs) {
            idx.add("测试库", q);
        }
        return idx;
    }

    private static BankQuestion q(String stem, String answer, String type, String... options) {
        BankQuestion q = new BankQuestion();
        q.stem = stem;
        q.answer = answer;
        q.type = type;
        q.options = new ArrayList<String>(Arrays.asList(options));
        return q;
    }

    private static void testExactLevel() {
        section("匹配 ① exact");
        BankIndex idx = indexWith(q("下列关于线程的说法正确的是", "A", "single",
                "A. 线程共享进程的内存", "B. 线程不能共享内存"));
        BankIndex.Match m = idx.lookup("1. 下列关于线程的说法正确的是（  ）",
                Arrays.asList("线程共享进程的内存", "线程不能共享内存"));
        ok("命中", m != null);
        if (m != null) {
            eq("level", m.level, "exact");
            eq("answer", m.answer, "A");
            eq("bank", m.bank, "测试库");
        }
    }

    private static void testContainsLevel() {
        section("匹配 ② contains");
        BankIndex idx = indexWith(q("在现代企业组织中财务管理的最主要目标是什么", "B", "single",
                "A. 利润最大化", "B. 企业价值最大化"), q("无关题目", "A", "single"));
        BankIndex.Match m = idx.lookup("在现代企业组织中财务管理的最主要目标是什么？请选择一项",
                Arrays.asList("利润最大化", "企业价值最大化"));
        ok("命中", m != null);
        if (m != null) {
            eq("level", m.level, "contains");
            eq("answer", m.answer, "B");
        }
        // 长度差超过 30% 时不该靠 contains 命中
        BankIndex idx2 = indexWith(q("在现代企业组织中财务管理的最主要目标是什么", "B", "single"));
        BankIndex.Match m2 = idx2.lookup(
                "在现代企业组织中财务管理的最主要目标是什么这句话后面被加了很长很长很长很长很长的尾巴",
                null);
        ok("长度差过大不命中", m2 == null);
    }

    private static void testOptionsLevel() {
        section("匹配 ③ options");
        BankIndex idx = indexWith(q("某个题目的题干完全不同的表述", "AB", "multi",
                "A. 堆管理", "B. 栈管理", "C. 寄存器管理"));
        BankIndex.Match m = idx.lookup("完全不相关的页面题干文字",
                Arrays.asList("堆管理", "栈管理", "寄存器管理"));
        ok("命中", m != null);
        if (m != null) {
            eq("level", m.level, "options");
            eq("answer", m.answer, "AB");
        }
    }

    private static void testBigramLevel() {
        section("匹配 ④ bigram");
        BankIndex idx = indexWith(q("下面关于操作系统中进程调度的说法正确的是", "A", "single"));
        BankIndex.Match m = idx.lookup("下面关于操作系统中进程调度的说法错误的是", null);
        ok("命中", m != null);
        if (m != null) {
            eq("level", m.level, "bigram");
            double sim = BankText.bigramSimilarity(
                    BankText.normalize("下面关于操作系统中进程调度的说法正确的是"),
                    BankText.normalize("下面关于操作系统中进程调度的说法错误的是"));
            ok("相似度 " + round(sim) + " ≥ 0.82", sim >= BankText.BIGRAM_THRESHOLD);
        }
    }

    private static void testMiss() {
        section("未命中");
        BankIndex idx = indexWith(q("地球的自转周期是多少小时", "B", "single",
                "A. 12", "B. 24"));
        BankIndex.Match m = idx.lookup("红烧肉的做法步骤", Arrays.asList("焯水", "炒糖色"));
        ok("不命中", m == null);
        // 空题干
        ok("空题干不命中", idx.lookup("   ", null) == null);
        // 空索引
        ok("空索引不命中", new BankIndex().lookup("随便什么题", null) == null);
    }

    private static void testCsv() throws Exception {
        section("csv 解析");
        String csv = "题目,选项A,选项B,选项C,正确答案,题型\r\n"
                + "\"下面哪个是 Java 关键字？\",class,klass,cls,A,单选题\r\n"
                + "“final” 是关键字吗,是,不是,,A,判断题\r\n";
        List<BankQuestion> qs = BankParser.parse("java.csv", csv.getBytes(StandardCharsets.UTF_8));
        eq("条数", String.valueOf(qs.size()), "2");
        eq("题干1", qs.get(0).stem, "下面哪个是 Java 关键字？");
        eq("选项数1", String.valueOf(qs.get(0).options.size()), "3");
        eq("选项1-A", qs.get(0).options.get(0), "A. class");
        eq("答案1", qs.get(0).answer, "A");
        eq("题型1", qs.get(0).type, "single");
        eq("答案2", qs.get(1).answer, "A");
        eq("题型2", qs.get(1).type, "judge");

        // 只有 题干 / 答案 两列
        String csv2 = "题干,答案\n水的化学式是什么,H2O\n光速约,H2O\n";
        List<BankQuestion> qs2 = BankParser.parse("k.csv", csv2.getBytes(StandardCharsets.UTF_8));
        eq("两列条数", String.valueOf(qs2.size()), "2");
        eq("两列答案", qs2.get(0).answer, "H2O");
        eq("两列题型", qs2.get(0).type, "fill");
    }

    private static void testTsv() throws Exception {
        section("tsv 解析");
        String tsv = "题干\t选项A\t选项B\t答案\n下列哪个是容器\tArrayList\tint\tA\n";
        List<BankQuestion> qs = BankParser.parse("k.tsv", tsv.getBytes(StandardCharsets.UTF_8));
        eq("条数", String.valueOf(qs.size()), "1");
        eq("题干", qs.get(0).stem, "下列哪个是容器");
        eq("选项数", String.valueOf(qs.get(0).options.size()), "2");
        eq("答案", qs.get(0).answer, "A");
    }

    private static void testTxtSingleLine() throws Exception {
        section("txt 单行解析");
        String txt = "1. 中国首都是哪里？|北京\n"
                + "北京是中国的首都吗|A. 是 B. 不是|A\n"
                + "（1）水的化学式|A. H2O B. CO2|A\n"
                + "2、下列哪项是质数\t4\t7\n";
        List<BankQuestion> qs = BankParser.parse("k.txt", txt.getBytes(StandardCharsets.UTF_8));
        eq("条数", String.valueOf(qs.size()), "4");
        eq("题干1", qs.get(0).stem, "中国首都是哪里？");
        eq("答案1", qs.get(0).answer, "北京");
        eq("题型1", qs.get(0).type, "fill");
        eq("选项数2", String.valueOf(qs.get(1).options.size()), "2");
        eq("选项2-A", qs.get(1).options.get(0), "A. 是");
        eq("答案2", qs.get(1).answer, "A");
        eq("答案3", qs.get(2).answer, "A");
        eq("题干3", qs.get(2).stem, "水的化学式");
        eq("答案4", qs.get(3).answer, "7");
    }

    private static void testTxtBlock() throws Exception {
        section("txt 多行块解析");
        String txt = "2、下列哪项是质数\nA、4\nB、7\n答案：B\n\n3. 地球是圆的吗\nA. 是\nB. 否\n答案：A\n";
        List<BankQuestion> qs = BankParser.parse("k.txt", txt.getBytes(StandardCharsets.UTF_8));
        eq("条数", String.valueOf(qs.size()), "2");
        eq("题干1", qs.get(0).stem, "下列哪项是质数");
        eq("选项数1", String.valueOf(qs.get(0).options.size()), "2");
        eq("答案1", qs.get(0).answer, "B");
        eq("题干2", qs.get(1).stem, "地球是圆的吗");
        eq("答案2", qs.get(1).answer, "A");
    }

    private static void testJson() throws Exception {
        section("json 解析");
        String json = "[{\"stem\":\"题干一\",\"options\":[\"A. xx\",\"B. yy\"],\"answer\":\"A\","
                + "\"type\":\"single\",\"note\":\"备注一\"},"
                + "{\"stem\":\"题干二\",\"options\":[\"是\",\"否\"],\"answer\":\"对\",\"type\":\"judge\"}]";
        List<BankQuestion> qs = BankParser.parse("k.json", json.getBytes(StandardCharsets.UTF_8));
        eq("数组条数", String.valueOf(qs.size()), "2");
        eq("题干", qs.get(0).stem, "题干一");
        eq("选项数", String.valueOf(qs.get(0).options.size()), "2");
        eq("答案", qs.get(0).answer, "A");
        eq("备注", qs.get(0).note, "备注一");
        eq("判断题题型", qs.get(1).type, "judge");

        String wrapped = "{\"items\":[{\"stem\":\"包装在一层对象里\",\"answer\":\"X\"}]}";
        List<BankQuestion> qs2 = BankParser.parse("k.json", wrapped.getBytes(StandardCharsets.UTF_8));
        eq("items 条数", String.valueOf(qs2.size()), "1");
        eq("items 题干", qs2.get(0).stem, "包装在一层对象里");

        String questions = "{\"questions\":[{\"title\":\"用 title 字段\",\"answer\":\"B\"}]}";
        List<BankQuestion> qs3 = BankParser.parse("k.json", questions.getBytes(StandardCharsets.UTF_8));
        eq("questions 条数", String.valueOf(qs3.size()), "1");
        eq("title 字段", qs3.get(0).stem, "用 title 字段");
    }

    private static void testDedup() throws Exception {
        section("去重");
        String json = "[{\"stem\":\"1. 同一道题\",\"answer\":\"A\"},{\"stem\":\"同一道题\",\"answer\":\"B\"},"
                + "{\"stem\":\"另一道题\",\"answer\":\"C\"}]";
        List<BankQuestion> qs = BankParser.parse("k.json", json.getBytes(StandardCharsets.UTF_8));
        eq("去重后条数", String.valueOf(qs.size()), "2");
        eq("保留先出现的", qs.get(0).answer, "A");
        List<BankQuestion> incoming = BankParser.parse("k2.json",
                "[{\"stem\":\"同一道题\",\"answer\":\"Z\"},{\"stem\":\"新题\",\"answer\":\"D\"}]"
                        .getBytes(StandardCharsets.UTF_8));
        List<BankQuestion> onlyNew = BankParser.onlyNew(qs, incoming);
        eq("onlyNew 条数", String.valueOf(onlyNew.size()), "1");
        eq("onlyNew 是那条新题", onlyNew.get(0).stem, "新题");
    }

    private static void testXlsx() throws Exception {
        section("xlsx 解析");
        byte[] data = buildXlsx();
        List<BankQuestion> qs = BankParser.parse("k.xlsx", data);
        eq("条数", String.valueOf(qs.size()), "2");
        eq("题干1", qs.get(0).stem, "地球是圆的吗");
        eq("选项数1", String.valueOf(qs.get(0).options.size()), "2");
        eq("选项1-A", qs.get(0).options.get(0), "A. 是的");
        eq("选项1-B", qs.get(0).options.get(1), "B. 不是");
        eq("答案1", qs.get(0).answer, "B");
        eq("题干2（数值列 + 空列）", qs.get(1).stem, "下列哪项是质数");
        eq("答案2", qs.get(1).answer, "7");
        eq("选项数2", String.valueOf(qs.get(1).options.size()), "2");
    }

    private static void testDocx() throws Exception {
        section("docx 解析");
        byte[] data = buildDocx();
        List<BankQuestion> qs = BankParser.parse("k.docx", data);
        eq("条数", String.valueOf(qs.size()), "1");
        eq("题干", qs.get(0).stem, "下列哪个是编译期常量？");
        eq("选项数", String.valueOf(qs.get(0).options.size()), "2");
        eq("答案", qs.get(0).answer, "A");
    }

    private static void testResolveOptionText() {
        section("答案落地：选项文本映射");
        BankIndex idx = indexWith(q("下列关于线程的说法正确的是", "A", "single",
                "A. 线程共享进程的内存", "B. 线程不能共享内存"));
        // 页面上的选项顺序与题库相反 → A 必须映射成 B
        BankIndex.Match m = idx.lookup("下列关于线程的说法正确的是",
                Arrays.asList("线程不能共享内存", "线程共享进程的内存"));
        ok("命中", m != null);
        if (m != null) {
            eq("answer", m.answer, "B");
            eq("level", m.level, "exact");
        }
    }

    private static void testResolveJudge() {
        section("答案落地：判断题");
        BankIndex idx1 = indexWith(q("地球是圆的", "对", "judge"));
        BankIndex.Match m1 = idx1.lookup("地球是圆的", Arrays.asList("正确", "错误"));
        ok("命中", m1 != null);
        if (m1 != null) {
            eq("对 → A", m1.answer, "A");
        }
        BankIndex idx2 = indexWith(q("太阳从西边升起", "错", "judge"));
        BankIndex.Match m2 = idx2.lookup("太阳从西边升起", Arrays.asList("正确", "错误"));
        ok("命中", m2 != null);
        if (m2 != null) {
            eq("错 → B", m2.answer, "B");
        }
        BankIndex idx3 = indexWith(q("光速是有限的", "T", "judge"));
        BankIndex.Match m3 = idx3.lookup("光速是有限的", Arrays.asList("正确", "错误"));
        ok("T 也认", m3 != null);
        if (m3 != null) {
            eq("T → A", m3.answer, "A");
        }
    }

    private static void testResolveFill() {
        section("答案落地：填空 / 多空");
        BankIndex idx = indexWith(q("水的化学式是什么", "H2O", "fill"));
        BankIndex.Match m = idx.lookup("水的化学式是什么", null);
        ok("命中", m != null);
        if (m != null) {
            eq("answer", m.answer, "H2O");
            eq("level", m.level, "exact");
        }
        BankIndex idx2 = indexWith(q("一年有几个季节|分别是什么", "4|春夏秋冬", "fill"));
        BankIndex.Match m2 = idx2.lookup("一年有几个季节|分别是什么", null);
        ok("多空命中", m2 != null);
        if (m2 != null) {
            eq("多空 answer", m2.answer, "4|春夏秋冬");
            // parseFillAnswers 认 | 分隔，这里只验证原样传递
            ok("包含分隔符", m2.answer.indexOf('|') >= 0);
        }
    }

    private static void testMergedJson() {
        section("合并 JSON → BankIndex");
        String merged = "{\"stamp\":\"abc-2\",\"banks\":[{\"name\":\"库A\",\"items\":["
                + "{\"id\":\"q1\",\"stem\":\"合并JSON里的题\",\"type\":\"single\","
                + "\"options\":[\"A. 甲\",\"B. 乙\"],\"answer\":\"B\",\"source\":\"库A\",\"note\":\"\"}]}]}";
        BankIndex idx = BankIndex.fromJson(merged);
        ok("解析成功", idx != null);
        if (idx != null) {
            eq("条数", String.valueOf(idx.size()), "1");
            BankIndex.Match m = idx.lookup("合并JSON里的题", Arrays.asList("甲", "乙"));
            ok("库内命中", m != null);
            if (m != null) {
                eq("bank", m.bank, "库A");
                eq("answer", m.answer, "B");
            }
        }
        ok("坏 JSON 返回 null", BankIndex.fromJson("not json") == null);
    }

    // ==================== 造测试用的 xlsx / docx ====================

    private static byte[] buildXlsx() throws Exception {
        String shared = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "count=\"12\" uniqueCount=\"12\">"
                + "<si><t>题干</t></si>"
                + "<si><t>选项A</t></si>"
                + "<si><t>选项B</t></si>"
                + "<si><t>答案</t></si>"
                + "<si><t>地球是圆的吗</t></si>"
                + "<si><t>是的</t></si>"
                + "<si><t>不是</t></si>"
                + "<si><t>下列哪项是质数</t></si>"
                + "<si><t>4</t></si>"
                + "<si><t>7</t></si>"
                + "</sst>";
        String sheet = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetData>"
                + "<row r=\"1\">"
                + "<c r=\"A1\" t=\"s\"><v>0</v></c>"
                + "<c r=\"B1\" t=\"s\"><v>1</v></c>"
                + "<c r=\"C1\" t=\"s\"><v>2</v></c>"
                + "<c r=\"D1\" t=\"s\"><v>3</v></c>"
                + "</row>"
                + "<row r=\"2\">"
                + "<c r=\"A2\" t=\"s\"><v>4</v></c>"
                + "<c r=\"B2\" t=\"s\"><v>5</v></c>"
                + "<c r=\"C2\" t=\"s\"><v>6</v></c>"
                + "<c r=\"D2\" t=\"inlineStr\"><is><t>B</t></is></c>"
                + "</row>"
                + "<row r=\"3\">"
                + "<c r=\"A3\" t=\"s\"><v>7</v></c>"
                + "<c r=\"B3\" t=\"s\"><v>8</v></c>"
                + "<c r=\"C3\" t=\"s\"><v>9</v></c>"
                + "<c r=\"D3\"><v>7</v></c>"
                + "</row>"
                + "</sheetData></worksheet>";
        List<String[]> entries = new ArrayList<String[]>();
        entries.add(new String[]{"xl/sharedStrings.xml", shared});
        entries.add(new String[]{"xl/worksheets/sheet1.xml", sheet});
        entries.add(new String[]{"[Content_Types].xml", "<Types/>"});
        return zip(entries);
    }

    private static byte[] buildDocx() throws Exception {
        String doc = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:body>"
                + "<w:p><w:r><w:t>1. 下列哪个是</w:t></w:r><w:r><w:t>编译期常量？</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>A. final int a = 1;</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>B. int b = 2;</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>答案：A</w:t></w:r></w:p>"
                + "</w:body></w:document>";
        List<String[]> entries = new ArrayList<String[]>();
        entries.add(new String[]{"word/document.xml", doc});
        entries.add(new String[]{"[Content_Types].xml", "<Types/>"});
        return zip(entries);
    }

    private static byte[] zip(List<String[]> entries) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(bos);
        for (int i = 0; i < entries.size(); i++) {
            String[] e = entries.get(i);
            zos.putNextEntry(new ZipEntry(e[0]));
            zos.write(e[1].getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        zos.close();
        return bos.toByteArray();
    }

    // ==================== 断言 / 输出 ====================

    private static void section(String name) {
        System.out.println("\n-- " + name + " --");
    }

    private static void eq(String label, String actual, String expected) {
        if (expected.equals(actual)) {
            pass++;
            System.out.println("  PASS  " + label + " = " + show(actual));
        } else {
            fail++;
            System.out.println("  FAIL  " + label + " 期望 " + show(expected) + " 实际 " + show(actual));
        }
    }

    private static void ok(String label, boolean cond) {
        if (cond) {
            pass++;
            System.out.println("  PASS  " + label);
        } else {
            fail++;
            System.out.println("  FAIL  " + label);
        }
    }

    private static String show(String s) {
        if (s == null) {
            return "null";
        }
        String t = s.replace("\n", "\\n");
        return t.length() > 60 ? t.substring(0, 60) + "…" : t;
    }

    private static String round(double d) {
        return String.valueOf(Math.round(d * 1000.0d) / 1000.0d);
    }
}
