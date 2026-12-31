package com.xiaobai.quiz;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;

/**
 * 职责：跨进程配置通道之一 —— 导出 Service + Messenger。
 *   目标进程 bindService 后发 Message(what=1, replyTo=自己的 Messenger, data 带 token)；
 *   本 Service 校验 token 后把 Config JSON 放进 reply 的 Bundle(EXTRA_CONFIG) 发回去。
 *   目标是「不依赖 SYSTEM_ALERT_WINDOW / 无障碍」的前提下，让学习通进程拿到面板里刚填的 key。
 *   token 校验走 ConfigBridge.match()：随机 token 与 FIXED_TOKEN 任一命中即放行（无 root 也能握手）。
 *   校验失败直接丢弃（不回复），避免被任意应用探测。组件本身不设 android:permission。
 */
public class ConfigService extends Service {

    private final Messenger messenger = new Messenger(new Handler(Looper.getMainLooper()) {
        @Override
        public void handleMessage(Message msg) {
            if (msg.what != ConfigBridge.WHAT_GET_CONFIG) {
                return;
            }
            Bundle data = msg.getData();
            String token = data == null ? null : data.getString(ConfigBridge.EXTRA_TOKEN);
            if (!ConfigBridge.match(ConfigService.this, token)) {
                return;
            }
            try {
                AppLog.i(ConfigService.this, "目标进程通过 Messenger 取配置");
                Config.markActivated(ConfigService.this);
                Bundle out = new Bundle();
                out.putString(ConfigBridge.EXTRA_CONFIG, Config.load(ConfigService.this).toJson().toString());
                Message reply = Message.obtain();
                reply.what = ConfigBridge.WHAT_GET_CONFIG;
                reply.setData(out);
                if (msg.replyTo != null) {
                    msg.replyTo.send(reply);
                }
                AppLog.i(ConfigService.this, "配置已返回");
            } catch (Throwable t) {
                AppLog.i(ConfigService.this, "配置服务处理失败: " + t);
            }
        }
    });

    @Override
    public IBinder onBind(Intent intent) {
        AppLog.i(this, "配置服务被绑定");
        return messenger.getBinder();
    }
}
