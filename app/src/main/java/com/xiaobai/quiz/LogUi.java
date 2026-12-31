package com.xiaobai.quiz;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 职责：「日志」页（MainActivity 底部导航第 4 个 tab 的内容，模块进程里跑）。
 *   顶部统计卡：共 N 条 · 最近更新 xx:xx ＋「清空日志」按钮（二次确认弹窗）；
 *   列表：每条一张 xb 风格卡片（时间 + 题型标签 / 题干（3 行，点击展开全文） / 答案（高亮） / 来源小字）；
 *   空态：一段引导文案。
 * 数据源只有 AnswerHistoryStore.records(context)：目标进程作答成功后发 ACTION_ANSWER_RECORD →
 * ConfigReceiver 合并进 filesDir/answer_history.log；按时间倒序，最多 300 条。
 */
final class LogUi {

    /** 题干超过这么多字符就认为「长了」，默认收成 3 行并给「点击展开全文」。 */
    private static final int LONG_STEM_CHARS = 90;
    /** 默认收起的行数。 */
    private static final int STEM_COLLAPSED_LINES = 3;

    private final Activity act;

    private LinearLayout listBox;
    private LinearLayout emptyBox;
    private TextView tvSummary;
    private Button btnClear;

    LogUi(Activity act) {
        this.act = act;
    }

    /** 绑定控件 + 挂监听 + 首次渲染（MainActivity.onCreate 里调）。 */
    void attach() {
        if (act == null) {
            return;
        }
        listBox = (LinearLayout) act.findViewById(R.id.logList);
        emptyBox = (LinearLayout) act.findViewById(R.id.logEmpty);
        tvSummary = (TextView) act.findViewById(R.id.tvLogSummary);
        btnClear = (Button) act.findViewById(R.id.btnLogClear);
        if (btnClear != null) {
            btnClear.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    confirmClear();
                }
            });
        }
        refresh();
    }

    /** 重新从 AnswerHistoryStore 读一遍并重建卡片（切到日志 tab / onResume / 清空后都调它）。 */
    void refresh() {
        if (listBox == null) {
            return;
        }
        listBox.removeAllViews();
        List<AnswerLog.Entry> list = AnswerHistoryStore.records(act);
        boolean empty = list.isEmpty();
        if (emptyBox != null) {
            emptyBox.setVisibility(empty ? View.VISIBLE : View.GONE);
        }
        if (btnClear != null) {
            btnClear.setEnabled(!empty);
            btnClear.setAlpha(empty ? 0.4f : 1.0f);
        }
        if (tvSummary != null) {
            if (empty) {
                tvSummary.setText(R.string.xb_log_summary_empty);
            } else {
                tvSummary.setText(act.getString(R.string.xb_log_summary_fmt, list.size(),
                        AnswerLog.shortTime(list.get(0).time)));
            }
        }
        for (int i = 0; i < list.size(); i++) {
            AnswerLog.Entry e = list.get(i);
            if (e != null) {
                listBox.addView(card(e), cardParams(i == 0 ? 12 : 10));
            }
        }
    }

    // ---------- 单条卡片 ----------

    private View card(final AnswerLog.Entry e) {
        final LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        int padH = dp(16);
        card.setPadding(padH, dp(14), padH, dp(14));

        // —— 标题行：时间 + 题型标签 ——
        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView time = new TextView(act);
        time.setText(AnswerLog.shortTime(e.time));
        time.setTextSize(12);
        time.setTextColor(color(R.color.xb_text_secondary));
        head.addView(time, wrapWrap());

        TextView badge = new TextView(act);
        badge.setText(AnswerLog.typeLabel(e.type));
        badge.setTextSize(11);
        badge.setTextColor(color(R.color.xb_green_text));
        badge.setBackgroundResource(R.drawable.bg_pill_green);
        badge.setPadding(dp(9), dp(3), dp(9), dp(3));
        LinearLayout.LayoutParams badgeLp = wrapWrap();
        badgeLp.leftMargin = dp(8);
        head.addView(badge, badgeLp);

        card.addView(head, matchWrap());

        // —— 题干（默认 3 行，长了可展开） ——
        final TextView stem = new TextView(act);
        stem.setText(e.question == null || e.question.isEmpty() ? "（题干为空）" : e.question);
        stem.setTextSize(14);
        stem.setTextColor(color(R.color.xb_text_primary));
        stem.setLineSpacing(dp(2), 1.0f);
        stem.setMaxLines(STEM_COLLAPSED_LINES);
        stem.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams stemLp = matchWrap();
        stemLp.topMargin = dp(9);
        card.addView(stem, stemLp);

        // —— 答案（高亮） ——
        TextView answer = new TextView(act);
        answer.setText(act.getString(R.string.xb_log_answer_prefix)
                + (e.answer == null || e.answer.isEmpty() ? "（未记到答案）" : e.answer));
        answer.setTextSize(14);
        answer.setTypeface(null, Typeface.BOLD);
        answer.setTextColor(color(R.color.xb_green_text));
        answer.setBackgroundResource(R.drawable.bg_pill_green);
        answer.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams answerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        answerLp.topMargin = dp(10);
        card.addView(answer, answerLp);

        // —— 来源小字 ——
        TextView source = new TextView(act);
        source.setText(AnswerLog.sourceText(e.explanation));
        source.setTextSize(11);
        source.setTextColor(color(R.color.xb_text_secondary));
        source.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams sourceLp = matchWrap();
        sourceLp.topMargin = dp(8);
        card.addView(source, sourceLp);

        // —— 长题干：点击展开 / 收起 ——
        boolean longStem = e.question != null
                && (e.question.length() > LONG_STEM_CHARS || e.question.indexOf('\n') >= 0);
        if (longStem) {
            final TextView hint = new TextView(act);
            hint.setText(R.string.xb_log_card_expand);
            hint.setTextSize(11);
            hint.setTextColor(color(R.color.xiaobai_accent));
            LinearLayout.LayoutParams hintLp = matchWrap();
            hintLp.topMargin = dp(7);
            card.addView(hint, hintLp);
            card.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    boolean collapsed = stem.getMaxLines() == STEM_COLLAPSED_LINES;
                    stem.setMaxLines(collapsed ? Integer.MAX_VALUE : STEM_COLLAPSED_LINES);
                    stem.setEllipsize(collapsed ? null : TextUtils.TruncateAt.END);
                    hint.setText(collapsed ? R.string.xb_log_card_collapse : R.string.xb_log_card_expand);
                }
            });
        } else {
            card.setClickable(false);
        }
        return card;
    }

    // ---------- 清空（二次确认） ----------

    private void confirmClear() {
        int count = AnswerHistoryStore.records(act).size();
        if (count <= 0) {
            return;
        }
        new AlertDialog.Builder(act)
                .setTitle(R.string.xb_log_clear_title)
                .setMessage(act.getString(R.string.xb_log_clear_body, count))
                .setNegativeButton(R.string.xb_log_clear_cancel, null)
                .setPositiveButton(R.string.xb_log_clear_ok, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        AnswerHistoryStore.clear(act);
                        refresh();
                        Toast.makeText(act, R.string.xb_log_cleared, Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    // ---------- 量纲 / 小工具 ----------

    private int dp(int v) {
        return (int) (v * act.getResources().getDisplayMetrics().density + 0.5f);
    }

    private int color(int resId) {
        return act.getColor(resId);
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams cardParams(int topDp) {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(topDp);
        return lp;
    }
}
