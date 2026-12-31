package com.xiaobai.quiz;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * 职责：跨进程配置通道之二 —— 导出 Receiver。
 *   ACTION_GET_CONFIG     ：有序广播，setResultCode(RESULT_OK) + setResultExtras(EXTRA_CONFIG) 回配置
 *   ACTION_HOOK_ACTIVE    ：目标进程报告 hook 已生效 → 打激活标记
 *   ACTION_ANSWER_RECORD  ：目标进程把一行答题记录（"答题记录|…"）发过来 → 合并进本地历史
 *   ACTION_ANSWER_AUTOSAVE：目标进程把一道已作答的题（JSON）发过来 → 追加进题库「自动收藏」
 *   ACTION_SET_ISLAND     ：切换悬浮岛开关
 * 所有 action 都必须带 token：ConfigBridge.match() 对「已发布随机 token 或 FIXED_TOKEN」任一放行
 * （无 root 时客户端发 FIXED_TOKEN，同样能拿到配置）。不匹配直接忽略。组件不设 android:permission。
 */
public class ConfigReceiver extends BroadcastReceiver {

    private static final String TAG = "XiaobaiReceiver";
    /** BroadcastReceiver.RESULT_OK = -1（有序广播回配置时用）。 */
    private static final int BR_RESULT_OK = -1;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        String token = intent.getStringExtra(ConfigBridge.EXTRA_TOKEN);
        if (!ConfigBridge.match(context, token)) {
            return;
        }
        if (ConfigBridge.ACTION_SET_ISLAND.equals(action)) {
            boolean show = intent.getBooleanExtra(ConfigBridge.EXTRA_SHOW_ISLAND, true);
            try {
                Config c = Config.load(context);
                c.showIsland = show;
                c.save(context);
                AppLog.i(context, "悬浮岛切换为: " + (show ? "开" : "关"));
            } catch (Throwable t) {
                Log.e(TAG, "set island failed", t);
            }
            return;
        }
        if (ConfigBridge.ACTION_ANSWER_RECORD.equals(action)) {
            String record = intent.getStringExtra(ConfigBridge.EXTRA_ANSWER_RECORD);
            if (record != null && record.startsWith(AnswerLog.PREFIX)) {
                try {
                    AnswerHistoryStore.merge(context, record);
                } catch (Throwable t) {
                    Log.e(TAG, "answer record failed", t);
                }
            }
            return;
        }
        if (ConfigBridge.ACTION_ANSWER_AUTOSAVE.equals(action)) {
            String payload = intent.getStringExtra(ConfigBridge.EXTRA_ANSWER_QUESTION);
            if (payload != null && payload.trim().startsWith("{")) {
                try {
                    boolean added = BankAuto.savePayload(context, payload);
                    if (added) {
                        AppLog.i(context, "自动收藏 +1");
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "answer autosave failed", t);
                }
            }
            return;
        }
        if (ConfigBridge.ACTION_HOOK_ACTIVE.equals(action)) {
            try {
                Config.markActivated(context);
                AppLog.i(context, "收到目标进程激活上报");
            } catch (Throwable t) {
                Log.e(TAG, "mark activated failed", t);
            }
            return;
        }
        if (ConfigBridge.ACTION_GET_CONFIG.equals(action)) {
            try {
                Bundle out = new Bundle();
                out.putString(ConfigBridge.EXTRA_CONFIG, Config.load(context).toJson().toString());
                setResultCode(BR_RESULT_OK);
                setResultExtras(out);
            } catch (Throwable t) {
                Log.e(TAG, "get config failed", t);
            }
        }
    }
}
