package com.xiaobai.quiz;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 「答题自动入库 / 从答题历史生成题库」的纯 Java 单测（javac + java 真跑，不依赖 Android 运行时）。
 *
 * 覆盖：
 *   1. 上报载荷 {stem,options,answer,type} 的产生与回解析（BankAuto.payloadOf → fromPayload）
 *   2. autoSave 开关：sources.json 里的 autoSave.enabled 解析 / 写回 / 缺省 true
 *   3. 答案形态：选择题从 "AB（选项文本）" 里取出字母；填空原样保留
 *   4. 选项写法：自动收藏存的是带 A./B. 前缀的文本（optionsLookNormalized）
 *   5. 题干归一化比对：「1、中国的首都是哪座城市？」与「中国的首都是哪座城市」同一键 → 去重
 *   6. 答题历史 → 题库：空题干 / 空答案被跳过；题干一样的两条历史只留一条
 *   7. 合并追加语义（newOnly）：先自身去重、再剔除库里已有的；added / skipped 计数
 *   8. 入库后能立刻匹配：BankIndex.lookup 走 exact 并把字母答案落回页面字母
 *   9. 历史条目（没有选项文本）能用：BankIndex 走 contains / bigram，答案按文本映射到字母
 *
 * 跑法（工程根目录）：
 *   javac -encoding UTF-8 -d build/testcls -cp "$ANDROID_JAR:$XPOSED_JAR" \
 *       $(find build/gen app/src/main/java tests -name '*.java')
 *   java -cp build/testcls:$ANDROID_JAR com.xiaobai.quiz.AutoBankSelfTest
 */
public final class AutoBankSelfTest {

    private static int pass = 0;
    private static int fail = 0;

    private AutoBankSelfTest() {
    }

    public static void main(String[] args) {
        System.out.println("=== AutoBankSelfTest 开始 ===");
        testPayloadRoundTrip();
        testAutoSaveSwitch();
        testAnswerShape();
        testOptionsNormalized();
        testNormalizeDedup();
        testHistoryToBank();
        testAppendSemantics();
        testMatchAfterAutoSave();
        testMatchHistory();
        testStampFingerprint();
        System.out.println("=== AutoBankSelfTest 结束：PASS " + pass + " / FAIL " + fail + " ===");
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ==================== 断言工具 ====================

    private static void check(String name, boolean ok) {
        if (ok) {
            pass++;
            System.out.println("  PASS  " + name);
        } else {
            fail++;
            System.out.println("  FAIL  " + name);
        }
    }

    private static void eq(String name, String want, String got) {
        if (want == null) {
            want = "";
        }
        if (got == null) {
            got = "";
        }
        boolean ok = want.equals(got);
        if (!ok) {
            System.out.println("        want=[" + want + "] got=[" + got + "]");
        }
        check(name, ok);
    }

    private static void eqi(String name, int want, int got) {
        boolean ok = want == got;
        if (!ok) {
            System.out.println("        want=" + want + " got=" + got);
        }
        check(name, ok);
    }

    // ==================== 1. 载荷往返 ====================

    private static Question sampleQuestion() {
        Question q = new Question();
        q.id = "q1";
        q.title = "1、中国的首都是哪座城市？";
        q.type = "single";
        Question.Option a = new Question.Option("A", "北京", false);
        Question.Option b = new Question.Option("B", "上海", false);
        a.selected = true;
        q.options.add(a);
        q.options.add(b);
        return q;
    }

    private static void testPayloadRoundTrip() {
        Question q = sampleQuestion();
        String json = BankAuto.payloadOf(q, "选择", "A（北京）");
        System.out.println("  payload = " + json);
        BankQuestion bq = BankAuto.fromPayload(json);
        check("payload 可解析", bq != null);
        if (bq == null) {
            return;
        }
        eq("题干保留原样（含题号）", "1、中国的首都是哪座城市？", bq.stem);
        eqi("选项 2 个", 2, bq.options.size());
        eq("选项 A 带字母前缀", "A. 北京", bq.options.get(0));
        eq("选项 B 带字母前缀", "B. 上海", bq.options.get(1));
        eq("答案取字母（不是展示串）", "A", bq.answer);
        eq("题型推断为单选", "single", bq.type);
        eq("来源记为自动收藏", BankTypNames.AUTO, bq.source);

        // 题干归一化去重键：与手工库里的同一题一致
        BankQuestion manual = new BankQuestion();
        manual.stem = "中国的首都是哪座城市";
        manual.answer = "A";
        manual.options = new ArrayList<String>(Arrays.asList("A. 北京", "B. 上海"));
        eq("归一化后的去重键相等", manual.dedupKey(), bq.dedupKey());

        // 空题干 / 空答案不上报
        Question blank = new Question();
        blank.title = "   ";
        eq("空题干不上报", "", BankAuto.payloadOf(blank, "选择", "A"));
        eq("空答案不上报", "", BankAuto.payloadOf(sampleQuestion(), "选择", ""));

        // fromPayload 拒绝缺答案
        check("缺答案的 JSON 被拒",
                BankAuto.fromPayload("{\"stem\":\"x\",\"options\":[],\"answer\":\"\"}") == null);
        check("非法 JSON 被拒", BankAuto.fromPayload("not-json") == null);
    }

    /** 来源名常量（避免测试里写死中文）。 */
    private static final class BankTypNames {
        static final String AUTO = BankStore.AUTO_BANK;
    }

    // ==================== 2. autoSave 开关 ====================

    private static void testAutoSaveSwitch() {
        // 缺省：文件缺失 / 没这一段 → true
        check("空文本默认开", BankSources.autoSaveEnabled(""));
        check("缺段默认开", BankSources.autoSaveEnabled("{\"version\":1,\"ai\":{\"enabled\":true}}"));
        check("显式关 → false",
                !BankSources.autoSaveEnabled("{\"version\":1,\"autoSave\":{\"enabled\":false}}"));

        // 写回：build(..., autoSave=false) 后读出来是 false，其余段能往返
        List<BankSource> ocs = new ArrayList<BankSource>();
        BankSource s = BankSources.builtinSource(32511, true);
        ocs.add(s);
        String jsonOff = BankSources.build(true, ocs, new BankSources.LocalCfg(), false);
        check("build(false) 读回 false", !BankSources.autoSaveEnabled(jsonOff));
        check("build 后 ai 段还在", BankSources.aiEnabled(jsonOff));
        eqi("build 后 ocs 条数不变", 1, BankSources.listOcs(jsonOff).size());

        String jsonOn = BankSources.build(true, ocs, new BankSources.LocalCfg(), true);
        check("build(true) 读回 true", BankSources.autoSaveEnabled(jsonOn));

        // 三参重载默认 autoSave=true（老调用方不受影响）
        String legacy = BankSources.build(true, ocs, new BankSources.LocalCfg());
        check("三参 build 默认 autoSave=true", BankSources.autoSaveEnabled(legacy));

        // 关掉 switches 之后其它 setter 不能把 autoSave 弄回默认 —— 由 persistWith 保留（这里校验解析一致性）
        String withFalse = "{\"version\":1,\"ai\":{\"enabled\":false},\"autoSave\":{\"enabled\":false},\"ocs\":[]}";
        check("ai 与 autoSave 各自独立", !BankSources.aiEnabled(withFalse) && !BankSources.autoSaveEnabled(withFalse));
    }

    // ==================== 3. 答案形态 ====================

    private static void testAnswerShape() {
        Question q = sampleQuestion();
        eq("单选展示串 → 字母", "A", BankAuto.answerForBank(q, "选择", "A（北京）"));
        eq("多选展示串 → 字母", "AB", BankAuto.answerForBank(q, "选择", "AB（北京 / 上海）"));
        eq("半角括号也认", "A", BankAuto.answerForBank(q, "选择", "A (北京)"));

        Question judge = new Question();
        judge.type = "judge";
        judge.options.add(new Question.Option("A", "正确", false));
        judge.options.add(new Question.Option("B", "错误", false));
        eq("判断题仍是字母", "A", BankAuto.answerForBank(judge, "选择", "A（正确）"));

        Question fill = new Question();
        fill.type = "fill";
        eq("填空答案原样", "北京", BankAuto.answerForBank(fill, "填空", "北京"));
        eq("简答答案原样", "因为光的折射", BankAuto.answerForBank(fill, "简答", "因为光的折射"));
    }

    // ==================== 4. 选项写法 ====================

    private static void testOptionsNormalized() {
        Question q = sampleQuestion();
        List<String> opts = BankAuto.optionsOf(q);
        eqi("选项 2 条", 2, opts.size());
        eq("选项 0", "A. 北京", opts.get(0));
        eq("选项 1", "B. 上海", opts.get(1));
        check("带 A./B. 前缀（BankParser 规范）",
                BankAuto.optionsLookNormalized(BankAuto.fromPayload(BankAuto.payloadOf(q, "选择", "A"))));

        Question noOpt = new Question();
        noOpt.title = "无选项的题";
        eqi("没选项的题 options 为空表", 0, BankAuto.optionsOf(noOpt).size());
    }

    // ==================== 5. 归一化比对 ====================

    private static void testNormalizeDedup() {
        String a = "1、中国的首都是哪座城市？";
        String b = "中国的首都是哪座城市";
        eq("归一化键一致", BankText.normalize(a), BankText.normalize(b));

        BankQuestion q1 = new BankQuestion();
        q1.stem = a;
        q1.answer = "A";
        BankQuestion q2 = new BankQuestion();
        q2.stem = b;
        q2.answer = "A";
        List<BankQuestion> deduped = BankParser.dedup(Arrays.asList(q1, q2));
        eqi("归一化去重只留一条", 1, deduped.size());
        eqi("countNormalizedEquals 认到 2 条原文",
                2, BankAuto.countNormalizedEquals(Arrays.asList(q1, q2), a));

        // 不同题不该被去重
        BankQuestion q3 = new BankQuestion();
        q3.stem = "下列哪项属于可再生能源？";
        q3.answer = "A";
        eqi("不同题干不去重", 2, BankParser.dedup(Arrays.asList(q1, q3)).size());
    }

    // ==================== 6. 答题历史 → 题库 ====================

    private static void testHistoryToBank() {
        List<AnswerLog.Entry> recs = new ArrayList<AnswerLog.Entry>();
        recs.add(new AnswerLog.Entry("2026-12-31 10:00:00", "选择", "1、中国的首都是哪座城市？", "A", ""));
        recs.add(new AnswerLog.Entry("2026-12-31 10:00:05", "选择", "中国的首都是哪座城市", "A", "")); // 归一化重复
        recs.add(new AnswerLog.Entry("2026-12-31 10:00:09", "填空", "", "北京", ""));                  // 空题干
        recs.add(new AnswerLog.Entry("2026-12-31 10:00:12", "选择", "没有答案的题", "", ""));          // 空答案
        recs.add(new AnswerLog.Entry("2026-12-31 10:00:20", "填空", "中华人民共和国成立于哪一年", "1949", ""));

        List<BankQuestion> qs = BankAuto.fromHistory(recs);
        eqi("历史 5 条 → 有效 2 条（空题干/空答案跳过 + 归一化去重）", 2, qs.size());
        eq("第 1 条题干", "1、中国的首都是哪座城市？", qs.get(0).stem);
        eq("第 1 条答案", "A", qs.get(0).answer);
        eqi("历史条目没有选项", 0, qs.get(0).options.size());
        eq("第 2 条题干", "中华人民共和国成立于哪一年", qs.get(1).stem);
        eq("第 2 条答案", "1949", qs.get(1).answer);
        eq("历史来源记名", BankStore.HISTORY_BANK, qs.get(1).source);
        eq("填空类题型推断", "fill", qs.get(1).type);
        check("历史条目选项列表为空但对象可用", qs.get(1).valid());

        // 合并进例子库：库里已有第 1 条 → added=1, skipped=2
        List<BankQuestion> existing = new ArrayList<BankQuestion>();
        BankQuestion ex = new BankQuestion();
        ex.stem = "中国的首都是哪座城市";
        ex.answer = "A";
        existing.add(ex);
        List<BankQuestion> incoming = new ArrayList<BankQuestion>();
        incoming.add(qs.get(0));
        incoming.add(qs.get(1));
        List<BankQuestion> onlyNew = BankAuto.newOnly(existing, incoming);
        eqi("合并时已存在的跳过（added）", 1, onlyNew.size());
        eq("新增的是第 2 条", "中华人民共和国成立于哪一年", onlyNew.get(0).stem);
        eqi("skipped = 归一化重复", 1, incoming.size() - onlyNew.size());
        eq("结果文案", "已从历史生成 1 条（跳过 1 条重复）", BankAuto.historyResultText(1, 1));
    }

    // ==================== 7. 合并追加语义 ====================

    private static void testAppendSemantics() {
        List<BankQuestion> existing = new ArrayList<BankQuestion>();
        BankQuestion a = new BankQuestion();
        a.stem = "下列哪项属于可再生能源？";
        a.answer = "A";
        a.options = new ArrayList<String>(Arrays.asList("A. 风能", "B. 煤炭"));
        existing.add(a);

        // 与库里重复的一条（题干多了题号）+ 库里没有的一条 + 本次自身的重复
        List<BankQuestion> incoming = new ArrayList<BankQuestion>();
        BankQuestion dup = new BankQuestion();
        dup.stem = "2. 下列哪项属于可再生能源？";
        dup.answer = "A";
        dup.options = new ArrayList<String>(Arrays.asList("A. 风能", "B. 煤炭"));
        incoming.add(dup);

        BankQuestion fresh = new BankQuestion();
        fresh.stem = "水的沸点是多少摄氏度？";
        fresh.answer = "100";
        incoming.add(fresh);

        BankQuestion freshAgain = new BankQuestion();
        freshAgain.stem = "水的沸点是多少摄氏度";
        freshAgain.answer = "100";
        incoming.add(freshAgain); // 与 fresh 归一化重复

        // 与 appendMerged 同一套语义：先 dedup(incoming)，再 onlyNew(existing, ...)
        int rawCount = incoming.size();
        List<BankQuestion> deduped = BankParser.dedup(incoming);
        List<BankQuestion> added = BankAuto.newOnly(existing, incoming);
        int skipped = rawCount - added.size();
        eqi("本次新增 1 条", 1, added.size());
        eqi("跳过 2 条（1 条已在库里 + 1 条自身重复）", 2, skipped);
        eqi("自身去重后为 2 条", 2, deduped.size());
        eq("新增的是那一条", "水的沸点是多少摄氏度？", added.get(0).stem);

        // 再追加同一批（第二次运行）→ 全被跳过（existing 用「追加后的整库」）
        List<BankQuestion> afterFirst = new ArrayList<BankQuestion>(existing);
        afterFirst.addAll(added);
        List<BankQuestion> again = BankAuto.newOnly(afterFirst, incoming);
        eqi("重复执行不新增", 0, again.size());
        eq("第二次文案", "已从历史生成 0 条（跳过 2 条重复）", BankAuto.historyResultText(0, 2));

        // 空输入不炸
        eqi("空输入不新增", 0, BankAuto.newOnly(existing, null).size());
        eqi("空 incoming 不去重", 0, BankParser.dedup(null).size());
    }

    // ==================== 8. 入库后立刻能匹配（自动收藏） ====================

    private static void testMatchAfterAutoSave() {
        Question q = sampleQuestion();
        String payload = BankAuto.payloadOf(q, "选择", "A（北京）");
        BankQuestion stored = BankAuto.fromPayload(payload);
        check("入库题目可用", stored != null);
        if (stored == null) {
            return;
        }
        // 模拟模块 App 落盘后的合并 JSON
        String json = "{\"stamp\":\"t\",\"ai\":{\"enabled\":true},\"autoSave\":{\"enabled\":true},"
                + "\"ocs\":[],\"banks\":[{\"name\":\"自动收藏\",\"items\":["
                + stored.toJson() + "]}]}";
        BankIndex idx = BankIndex.fromJson(json);
        check("索引解析成功且有 1 条", idx != null && idx.size() == 1);
        if (idx == null) {
            return;
        }
        check("autoSave 字段读回来了", idx.autoSave);

        // 页面上的同一题（题干没题号、选项没标签）
        BankIndex.Match m = idx.lookup("中国的首都是哪座城市",
                new ArrayList<String>(Arrays.asList("北京", "上海")));
        check("自动收藏命中", m != null);
        if (m == null) {
            return;
        }
        eq("命中级别 exact", "exact", m.level);
        eq("答案落到页面字母 A", "A", m.answer);

        // 多选题
        Question multi = new Question();
        multi.title = "6、下列属于 renewable 能源的有？";
        multi.type = "multi";
        multi.options.add(new Question.Option("A", "风能", false));
        multi.options.add(new Question.Option("B", "煤炭", false));
        multi.options.add(new Question.Option("C", "太阳能", false));
        BankQuestion mq = BankAuto.fromPayload(BankAuto.payloadOf(multi, "选择", "AC（风能 / 太阳能）"));
        check("多选入库", mq != null);
        eq("多选答案两个字母", "AC", mq == null ? "" : mq.answer);
        eq("多选题型", "multi", mq == null ? "" : mq.type);
    }

    // ==================== 9. 历史条目（无选项）也能匹配 ====================

    private static void testMatchHistory() {
        BankQuestion h = BankAuto.fromHistory(
                new AnswerLog.Entry("2026-12-31 10:00:00", "填空", "中华人民共和国成立于哪一年", "1949", ""));
        check("历史条目造题", h != null);
        if (h == null) {
            return;
        }
        String json = "{\"stamp\":\"t\",\"ai\":{\"enabled\":true},\"autoSave\":{\"enabled\":true},"
                + "\"ocs\":[],\"banks\":[{\"name\":\"答题历史\",\"items\":["
                + h.toJson() + "]}]}";
        BankIndex idx = BankIndex.fromJson(json);
        check("历史索引解析成功", idx != null && idx.size() == 1);
        if (idx == null) {
            return;
        }
        // 页面上多了个「题号 + 问号」的变体 → 走 contains
        BankIndex.Match m = idx.lookup("3、中华人民共和国成立于哪一年？",
                new ArrayList<String>());
        check("历史条目命中", m != null);
        if (m == null) {
            return;
        }
        eq("命中级别 exact（归一化后相等）", "exact", m.level);
        eq("填空答案原样交回", "1949", m.answer);

        // 文本答案 + 页面有选项 → 映射成字母
        BankQuestion textAns = BankAuto.fromHistory(
                new AnswerLog.Entry("2026-12-31 10:00:00", "选择", "中国的首都是哪座城市", "北京", ""));
        String json2 = "{\"stamp\":\"t\",\"ai\":{\"enabled\":true},\"autoSave\":{\"enabled\":true},"
                + "\"ocs\":[],\"banks\":[{\"name\":\"答题历史\",\"items\":["
                + (textAns == null ? "" : textAns.toJson()) + "]}]}";
        BankIndex idx2 = BankIndex.fromJson(json2);
        BankIndex.Match m2 = idx2 == null ? null
                : idx2.lookup("中国的首都是哪座城市",
                new ArrayList<String>(Arrays.asList("北京", "上海")));
        check("文本答案映射到页面字母", m2 != null);
        eq("映射为 A", "A", m2 == null ? "" : m2.answer);
    }

    // ==================== 10. 开关进指纹（stamp 变 → 目标进程重拉配置） ====================

    private static void testStampFingerprint() {
        // stamp 在 BankStore.stamp(ctx) 里拼（需要 Context），这里校验它读取的那两个开关值能区分：
        List<BankSource> ocs = new ArrayList<BankSource>();
        String on = BankSources.build(true, ocs, new BankSources.LocalCfg(), true);
        String off = BankSources.build(true, ocs, new BankSources.LocalCfg(), false);
        check("开关不同 → sources.json 文本不同（stamp 的输入随之不同）", !on.equals(off));
        check("文本里带 as 指纹所需的字段名", on.contains("\"autoSave\":{\"enabled\":true}"));
        check("关掉时写明 false", off.contains("\"autoSave\":{\"enabled\":false}"));
        // mergedJson 里也要带这一项（BankIndex 读的就是它）
        String merged = "{\"stamp\":\"t\",\"ai\":{\"enabled\":true},\"autoSave\":{\"enabled\":false},\"ocs\":[],\"banks\":[]}";
        BankIndex idx = BankIndex.fromJson(merged);
        check("mergedJson 关掉时 autoSave=false", idx != null && !idx.autoSave);
    }
}
