package com.xiaobai.quiz;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * 职责：答题历史查看页（纯代码 UI）。
 *   每张卡片显示 时间 / 题型 / 题目 / 答案；顶部有「清空」按钮。
 *   数据来自 AnswerHistoryStore（目标进程通过 ACTION_ANSWER_RECORD 广播写进来的）。
 */
public class HistoryActivity extends Activity {

    private LinearLayout listView;
    private TextView emptyView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("小白 · 答题历史");

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root);

        Button clear = new Button(this);
        clear.setText("清空历史");
        clear.setOnClickListener(new android.view.View.OnClickListener() {
            public void onClick(android.view.View v) {
                AnswerHistoryStore.clear(HistoryActivity.this);
                render();
            }
        });
        root.addView(clear);

        emptyView = new TextView(this);
        emptyView.setText("还没有答题记录。在学习通里按音量+作答后，记录会回到这里。");
        emptyView.setTextSize(14);
        root.addView(emptyView);

        listView = new LinearLayout(this);
        listView.setOrientation(LinearLayout.VERTICAL);
        root.addView(listView);

        setContentView(sv);
        render();
    }

    private void render() {
        listView.removeAllViews();
        List<AnswerLog.Entry> list = AnswerHistoryStore.records(this);
        emptyView.setVisibility(list.isEmpty() ? android.view.View.VISIBLE : android.view.View.GONE);
        for (AnswerLog.Entry e : list) {
            TextView tv = new TextView(this);
            tv.setTextSize(13);
            tv.setPadding(0, dp(10), 0, dp(10));
            String text = "[" + e.time + "] " + e.type + "\n"
                    + "题目：" + e.question + "\n"
                    + "答案：" + e.answer
                    + (e.explanation == null || e.explanation.trim().isEmpty() ? "" : "\n解析：" + e.explanation);
            tv.setText(text);
            listView.addView(tv);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

}
