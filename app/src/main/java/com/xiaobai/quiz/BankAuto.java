package com.xiaobai.quiz;

import android.content.Context;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 职责：「答题自动入库」与「从答题历史生成题库」的题目构造与归一化（纯 Java 部分可被 JVM 单测直接调用）。
 *
 *   自动入库链路：
 *     目标进程（学习通）作答成功 → AutoAnswer.reportAutoSave()
 *        → 打包 {"stem":..,"options":["A. xx",...],"answer":"A","type":"single"}
 *        → 广播 ACTION_ANSWER_AUTOSAVE 发回模块 App
 *        → ConfigReceiver 收到 → BankAuto.savePayload() → BankStore.appendMerged(自动收藏)
 *        → 按 BankText 题干归一化去重（已存在跳过），并重写 index.json / 同步镜像（stamp 变）
 *
 *   历史生成：AnswerHistoryStore.records() → BankAuto.fromHistory() → BankStore.appendMerged(答题历史)。
 *
 *   选项存的是「A. 选项文本」这种带字母前缀的原样文本（与 BankParser / BankQuestion.options 一致），
 *   答案对选择题存字母（A / AB），对填空 / 简答存原答案 —— BankIndex.resolve 的四种映射都能走。
 */
final class BankAuto {

    /** 自动入库库名。 */
    static final String BANK_NAME = BankStore.AUTO_BANK;
    /** 历史生成库名。 */
    static final String HISTORY_BANK = BankStore.HISTORY_BANK;

    /** 选项前缀：A. / B. / ……（与 BankParser 的规范写法一致）。 */
    private static final String OPTION_DOT = ". ";

    private BankAuto() {
    }

    // ==================== 目标进程侧：打包上报 ====================

    /** 页面上的选项（Question.Option）→ 「A. 选项文本」列表。 */
    static List<String> optionsOf(Question q) {
        List<String> out = new ArrayList<String>();
        if (q == null || q.options == null) {
            return out;
        }
        for (int i = 0; i < q.options.size(); i++) {
            Question.Option o = q.options.get(i);
            if (o == null) {
                continue;
            }
            String letter = o.letter == null ? "" : o.letter.trim();
            String text = o.text == null ? "" : o.text.trim();
            if (letter.isEmpty() && text.isEmpty()) {
                continue;
            }
            out.add(letter.isEmpty() ? text : letter.toUpperCase(java.util.Locale.ROOT) + OPTION_DOT + text);
        }
        return out;
    }

    /**
     * 作答成功的答案 → 题库里能直接复用的答案形态：
     *   选择题：只留字母（recordAnswer 里是 "AB（选项文本…）" 这种展示串，截到括号前取字母）；
     *   填空 / 简答：原样保留（BankIndex.resolve 在没有页面选项时原样交回）。
     */
    static String answerForBank(Question q, String recordType, String recordAnswer) {
        String t = recordAnswer == null ? "" : recordAnswer.trim();
        if (t.isEmpty()) {
            return "";
        }
        int cut = -1;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '（' || c == '(') {
                cut = i;
                break;
            }
        }
        String head = cut >= 0 ? t.substring(0, cut).trim() : t;
        String letters = BankText.lettersOf(head);
        if (!letters.isEmpty()) {
            return letters;
        }
        boolean hasOptions = q != null && q.options != null && !q.options.isEmpty();
        // 有选项但题干答案不是字母（判断题的「对 / 错」「正确 / 错误」）→ 保留原文，resolve 会按文本映射
        if (hasOptions) {
            return head.isEmpty() ? t : head;
        }
        return t;
    }

    /** 上报用的 JSON：{"stem":"..","options":["A. xx",..],"answer":"A","type":"single"}。 */
    static String payloadJson(String stem, List<String> options, String answer, String type) {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"stem\":").append(MiniJson.quote(stem == null ? "" : stem)).append(',');
        sb.append("\"options\":").append(MiniJson.toJsonArray(options == null
                ? new ArrayList<String>() : options)).append(',');
        sb.append("\"answer\":").append(MiniJson.quote(answer == null ? "" : answer)).append(',');
        sb.append("\"type\":").append(MiniJson.quote(type == null ? "" : type));
        sb.append('}');
        return sb.toString();
    }

    /** 目标进程侧：一道作答成功的题 → 上报 JSON（题干为空返回 ""，调用方跳过）。 */
    static String payloadOf(Question q, String recordType, String recordAnswer) {
        if (q == null || q.title == null || q.title.trim().isEmpty()) {
            return "";
        }
        List<String> opts = optionsOf(q);
        String answer = answerForBank(q, recordType, recordAnswer);
        if (answer.isEmpty()) {
            return "";
        }
        String type = BankText.inferType(recordType, opts, answer);
        return payloadJson(q.title.trim(), opts, answer, type);
    }

    // ==================== 模块 App 侧：上报 JSON → 题目 ====================

    /** 解析上报 JSON；缺题干 / 缺答案返回 null。 */
    static BankQuestion fromPayload(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        BankQuestion q = BankQuestion.fromMap(MiniJson.asMap(MiniJson.parse(json)));
        if (q == null || !q.valid()) {
            return null;
        }
        if (q.answer == null || q.answer.trim().isEmpty()) {
            return null;
        }
        q.type = BankText.inferType(q.type, q.options, q.answer);
        q.source = BANK_NAME;
        return q;
    }

    /** 收到上报 → 追加进「自动收藏」。返回 true = 新增成功（重复 / 无效返回 false）。 */
    static boolean savePayload(Context ctx, String json) {
        if (ctx == null) {
            return false;
        }
        BankQuestion q = fromPayload(json);
        if (q == null) {
            return false;
        }
        boolean added = BankStore.appendOne(ctx, BANK_NAME, q);
        if (added) {
            BankUi.notifyBankChanged();
        }
        return added;
    }

    // ==================== 答题历史 → 题库 ====================

    /**
     * 一条答题历史 → 题目：{stem=question, answer=answer, type=type}（历史的题干/答案任一为空就不要）。
     * 历史里没有选项文本，匹配交给 contains / bigram 两级。
     */
    static BankQuestion fromHistory(AnswerLog.Entry e) {
        if (e == null) {
            return null;
        }
        String stem = e.question == null ? "" : e.question.trim();
        String answer = e.answer == null ? "" : e.answer.trim();
        if (stem.isEmpty() || answer.isEmpty()) {
            return null;
        }
        BankQuestion q = new BankQuestion();
        q.stem = stem;
        q.answer = answer;
        q.options = new ArrayList<String>();
        q.type = BankText.inferType(e.type, q.options, q.answer);
        q.source = HISTORY_BANK;
        q.id = "q" + Integer.toHexString(q.dedupKey().hashCode());
        return q;
    }

    /** 一批历史 → 题目列表（保留先出现的，按题干归一化去重）。 */
    static List<BankQuestion> fromHistory(List<AnswerLog.Entry> records) {
        List<BankQuestion> raw = new ArrayList<BankQuestion>();
        if (records != null) {
            for (int i = 0; i < records.size(); i++) {
                BankQuestion q = fromHistory(records.get(i));
                if (q != null) {
                    raw.add(q);
                }
            }
        }
        return BankParser.dedup(raw);
    }

    /**
     * 生成 / 合并「答题历史」库。返回 int[]{added, skipped, total}：
     *   added   本次真的新增的条数
     *   skipped 因归一化重复被跳过的条数（历史内部重复 + 已存在）
     */
    static int[] generateFromHistory(Context ctx) throws Exception {
        List<AnswerLog.Entry> records = AnswerHistoryStore.records(ctx);
        int total = records == null ? 0 : records.size();
        List<BankQuestion> candidates = fromHistory(records);
        int emptySkipped = total - candidates.size();
        int[] r = BankStore.appendMerged(ctx, HISTORY_BANK,
                new ArrayList<BankQuestion>(candidates));
        if (r[0] > 0) {
            BankUi.notifyBankChanged();
        }
        return new int[]{r[0], r[1] + emptySkipped, r[2]};
    }

    /** 自动入库开关的便捷入口（模块 App 侧）。 */
    static boolean autoSaveOn(Context ctx) {
        return BankSources.autoSaveEnabled(ctx);
    }

    static void setAutoSave(Context ctx, boolean on) {
        BankSources.setAutoSaveEnabled(ctx, on);
    }

    /** 供单测用：把一组题目里的「新题」算出来（与 appendMerged 同一套语义）。 */
    static List<BankQuestion> newOnly(List<BankQuestion> existing, List<BankQuestion> incoming) {
        List<BankQuestion> deduped = BankParser.dedup(incoming == null
                ? new ArrayList<BankQuestion>() : incoming);
        List<BankQuestion> out = BankParser.onlyNew(existing, deduped);
        return out == null ? new ArrayList<BankQuestion>() : new ArrayList<BankQuestion>(out);
    }

    /** 供单测 / 日志用：关键字命中统计（题干归一化相等）。 */
    static int countNormalizedEquals(List<BankQuestion> list, String stem) {
        String key = BankText.normalize(stem);
        if (key.isEmpty() || list == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < list.size(); i++) {
            BankQuestion q = list.get(i);
            if (q != null && key.equals(q.dedupKey())) {
                n++;
            }
        }
        return n;
    }

    /** 空列表占位（避免 Collections 未使用告警的占位方法，同时给调用方一个恒定空表）。 */
    static List<BankQuestion> empty() {
        return Collections.emptyList();
    }

    /** 结果文案：已从历史生成 N 条（跳过 M 条重复）。 */
    static String historyResultText(int added, int skipped) {
        return "已从历史生成 " + added + " 条（跳过 " + skipped + " 条重复）";
    }

    /** 读回「自动收藏」库的条数（日志 / 单测核对用）。 */
    static int bankSize(Context ctx, String bankName) {
        try {
            return BankStore.loadBank(ctx, bankName).size();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 校验一条题目在「自动收藏」里的选项写法：带 A./B. 前缀（BankParser 规范）。 */
    static boolean optionsLookNormalized(BankQuestion q) {
        if (q == null || q.options == null || q.options.isEmpty()) {
            return false;
        }
        for (int i = 0; i < q.options.size(); i++) {
            String o = q.options.get(i);
            if (o == null) {
                return false;
            }
            String t = BankText.toHalfWidth(o).trim();
            if (t.length() < 3 || !Character.isLetter(t.charAt(0)) || t.charAt(1) != '.') {
                return false;
            }
        }
        return true;
    }
}
