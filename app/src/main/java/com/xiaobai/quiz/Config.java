package com.xiaobai.quiz;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * 职责：配置数据模型。
 *   - 全部字段 + 默认值集中在这里（改默认值只改这里）
 *   - load(Context) / load(SharedPreferences) / save(Context) 走 SharedPreferences "xiaobai_config"
 *   - toJson() / fromJson() 用于跨进程传递（system settings 镜像、Messenger、广播）
 *   - 三线路（主 / 备用 / DeepSeek）各自有字段指纹 signature：只有「填满 + 测试连接成功」才算可用
 * 本类在模块进程与目标进程（被 hook 的学习通）里都会被实例化，所以不能引用任何仅模块进程存在的类。
 */
public class Config {

    public static final String PREFS = "xiaobai_config";
    public static final String DEFAULT_TARGET = "com.chaoxing.mobile";
    /** DeepSeek 线路的固定地址与模型（不写进 SharedPreferences，写死在这里）。 */
    public static final String DEEPSEEK_URL = "https://api.deepseek.com/chat/completions";
    public static final String DEEPSEEK_MODEL = "deepseek-flash";
    public static final String DEFAULT_RESPONSE_PATH = "choices[0].message.content";
    public static final String DEFAULT_PROMPT =
            "你是答题助手。请仔细阅读屏幕上的题目和选项，直接给出正确答案。"
            + "选择题只输出选项字母（如 A 或 ABD）；填空题只输出要填的答案，多个空用换行分隔；"
            + "简答题直接给出答案正文。不要输出解析过程。如果题目不完整，请给出最可能的答案。";
    /** 连续答题的默认间隔（毫秒）；小于下限会被钳回默认值。 */
    public static final int MIN_CONTINUOUS_INTERVAL_MS = 1000;

    // ---------- 目标 ----------
    public String targetPackage = DEFAULT_TARGET;

    // ---------- 主线路（OpenAI 兼容） ----------
    public String apiUrl = "";
    public String apiKey = "";
    public String model = "";
    public String primarySignature = "";

    // ---------- 备用线路 ----------
    public String backupApiUrl = "";
    public String backupApiKey = "";
    public String backupModel = "";
    public String backupSignature = "";

    // ---------- DeepSeek 线路 ----------
    public String deepseekKey = "";
    public String deepseekSignature = "";

    // ---------- 提示词 / 应答 ----------
    public String systemPrompt = DEFAULT_PROMPT;
    public String responsePath = DEFAULT_RESPONSE_PATH;

    // ---------- 行为 ----------
    public int timeoutSec = 60;
    public int continuousIntervalMs = 2200;
    public boolean autoNext = false;
    public boolean showIsland = true;
    public boolean visionEnabled = true;
    /** 同一题重复问几次取多数（默认 1 → 只问一次；上限 5）。 */
    public int answerSamples = 1;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static Config load(Context context) {
        if (context == null) {
            return new Config();
        }
        return load(prefs(context));
    }

    public static Config load(SharedPreferences sp) {
        Config c = new Config();
        if (sp == null) {
            return c;
        }
        c.targetPackage = sp.getString("targetPackage", c.targetPackage);
        if (c.targetPackage == null || c.targetPackage.trim().isEmpty()) {
            c.targetPackage = DEFAULT_TARGET;
        }
        c.apiUrl = sp.getString("apiUrl", c.apiUrl);
        c.apiKey = sp.getString("apiKey", c.apiKey);
        c.model = sp.getString("model", c.model);
        c.primarySignature = sp.getString("primarySignature", c.primarySignature);
        c.backupApiUrl = sp.getString("backupApiUrl", c.backupApiUrl);
        c.backupApiKey = sp.getString("backupApiKey", c.backupApiKey);
        c.backupModel = sp.getString("backupModel", c.backupModel);
        c.backupSignature = sp.getString("backupSignature", c.backupSignature);
        c.deepseekKey = sp.getString("deepseekKey", c.deepseekKey);
        c.deepseekSignature = sp.getString("deepseekSignature", c.deepseekSignature);
        c.systemPrompt = sp.getString("systemPrompt", c.systemPrompt);
        c.responsePath = sp.getString("responsePath", c.responsePath);
        c.timeoutSec = clampTimeout(sp.getInt("timeoutSec", c.timeoutSec));
        c.continuousIntervalMs = clampInterval(sp.getInt("continuousIntervalMs", c.continuousIntervalMs));
        c.autoNext = sp.getBoolean("autoNext", c.autoNext);
        c.showIsland = sp.getBoolean("showIsland", c.showIsland);
        c.visionEnabled = sp.getBoolean("visionEnabled", c.visionEnabled);
        c.answerSamples = clampSamples(sp.getInt("answerSamples", c.answerSamples));
        return c;
    }

    public void save(Context context) {
        prefs(context).edit()
                .putString("targetPackage", targetPackage == null ? DEFAULT_TARGET : targetPackage.trim())
                .putString("apiUrl", apiUrl == null ? "" : apiUrl.trim())
                .putString("apiKey", apiKey == null ? "" : apiKey.trim())
                .putString("model", model == null ? "" : model.trim())
                .putString("primarySignature", primarySignature == null ? "" : primarySignature)
                .putString("backupApiUrl", backupApiUrl == null ? "" : backupApiUrl.trim())
                .putString("backupApiKey", backupApiKey == null ? "" : backupApiKey.trim())
                .putString("backupModel", backupModel == null ? "" : backupModel.trim())
                .putString("backupSignature", backupSignature == null ? "" : backupSignature)
                .putString("deepseekKey", deepseekKey == null ? "" : deepseekKey.trim())
                .putString("deepseekSignature", deepseekSignature == null ? "" : deepseekSignature)
                .putString("systemPrompt", systemPrompt == null ? "" : systemPrompt)
                .putString("responsePath", responsePath == null ? DEFAULT_RESPONSE_PATH : responsePath.trim())
                .putInt("timeoutSec", clampTimeout(timeoutSec))
                .putInt("continuousIntervalMs", clampInterval(continuousIntervalMs))
                .putBoolean("autoNext", autoNext)
                .putBoolean("showIsland", showIsland)
                .putBoolean("visionEnabled", visionEnabled)
                .putInt("answerSamples", clampSamples(answerSamples))
                .commit();
        AppLog.i(context, "配置已保存");
        ConfigMirror.write(context, this);
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("targetPackage", nz(targetPackage));
            o.put("apiUrl", nz(apiUrl));
            o.put("apiKey", nz(apiKey));
            o.put("model", nz(model));
            o.put("primarySignature", nz(primarySignature));
            o.put("backupApiUrl", nz(backupApiUrl));
            o.put("backupApiKey", nz(backupApiKey));
            o.put("backupModel", nz(backupModel));
            o.put("backupSignature", nz(backupSignature));
            o.put("deepseekKey", nz(deepseekKey));
            o.put("deepseekSignature", nz(deepseekSignature));
            o.put("systemPrompt", nz(systemPrompt));
            o.put("responsePath", nz(responsePath));
            o.put("timeoutSec", clampTimeout(timeoutSec));
            o.put("continuousIntervalMs", clampInterval(continuousIntervalMs));
            o.put("autoNext", autoNext);
            o.put("showIsland", showIsland);
            o.put("visionEnabled", visionEnabled);
            o.put("answerSamples", clampSamples(answerSamples));
        } catch (Throwable ignored) {
        }
        return o;
    }

    public static Config fromJson(JSONObject o) {
        Config c = new Config();
        if (o == null) {
            return c;
        }
        c.targetPackage = o.optString("targetPackage", c.targetPackage);
        if (c.targetPackage == null || c.targetPackage.trim().isEmpty()) {
            c.targetPackage = DEFAULT_TARGET;
        }
        c.apiUrl = o.optString("apiUrl", c.apiUrl);
        c.apiKey = o.optString("apiKey", c.apiKey);
        c.model = o.optString("model", c.model);
        c.primarySignature = o.optString("primarySignature", c.primarySignature);
        c.backupApiUrl = o.optString("backupApiUrl", c.backupApiUrl);
        c.backupApiKey = o.optString("backupApiKey", c.backupApiKey);
        c.backupModel = o.optString("backupModel", c.backupModel);
        c.backupSignature = o.optString("backupSignature", c.backupSignature);
        c.deepseekKey = o.optString("deepseekKey", c.deepseekKey);
        c.deepseekSignature = o.optString("deepseekSignature", c.deepseekSignature);
        c.systemPrompt = o.optString("systemPrompt", c.systemPrompt);
        c.responsePath = o.optString("responsePath", c.responsePath);
        c.timeoutSec = clampTimeout(o.optInt("timeoutSec", c.timeoutSec));
        c.continuousIntervalMs = clampInterval(o.optInt("continuousIntervalMs", c.continuousIntervalMs));
        c.autoNext = o.optBoolean("autoNext", c.autoNext);
        c.showIsland = o.optBoolean("showIsland", c.showIsland);
        c.visionEnabled = o.optBoolean("visionEnabled", c.visionEnabled);
        c.answerSamples = clampSamples(o.optInt("answerSamples", c.answerSamples));
        return c;
    }

    // ---------- 线路视图 ----------

    /** 备用线路视图：把 backup* 三个字段映射到 apiUrl/apiKey/model。 */
    public Config forBackup() {
        Config c = copy();
        c.apiUrl = backupApiUrl;
        c.apiKey = backupApiKey;
        c.model = backupModel;
        return c;
    }

    /** DeepSeek 线路视图：地址与模型固定。 */
    public Config forDeepseek() {
        Config c = copy();
        c.apiUrl = DEEPSEEK_URL;
        c.apiKey = deepseekKey;
        c.model = DEEPSEEK_MODEL;
        return c;
    }

    public Config copy() {
        return fromJson(toJson());
    }

    // ---------- 完整性 / 指纹 ----------

    private static boolean filled(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static int clampSamples(int n) {
        return Math.max(1, Math.min(5, n));
    }

    private static int clampTimeout(int sec) {
        return Math.max(5, Math.min(120, sec));
    }

    private static int clampInterval(int ms) {
        return ms < MIN_CONTINUOUS_INTERVAL_MS ? 2200 : ms;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String fingerprint(String a, String b, String c) {
        String s = nz(a).trim() + "\u0001" + nz(b).trim() + "\u0001" + nz(c).trim();
        return Integer.toHexString(s.hashCode());
    }

    public String primaryFingerprint() {
        return fingerprint(apiUrl, apiKey, model);
    }

    public String backupFingerprint() {
        return fingerprint(backupApiUrl, backupApiKey, backupModel);
    }

    public String deepseekFingerprint() {
        return fingerprint(DEEPSEEK_URL, deepseekKey, DEEPSEEK_MODEL);
    }

    public boolean isPrimaryFieldsFilled() {
        return filled(apiUrl) && filled(apiKey) && filled(model);
    }

    public boolean isBackupFieldsFilled() {
        return filled(backupApiUrl) && filled(backupApiKey) && filled(backupModel);
    }

    public boolean isDeepseekFieldsFilled() {
        return filled(deepseekKey);
    }

    /** 完整 = 字段填满 且 指纹与「测试成功」时记下的 signature 一致。 */
    public boolean isPrimaryComplete() {
        return isPrimaryFieldsFilled() && primaryFingerprint().equals(primarySignature);
    }

    public boolean isBackupComplete() {
        return isBackupFieldsFilled() && backupFingerprint().equals(backupSignature);
    }

    public boolean isDeepseekComplete() {
        return isDeepseekFieldsFilled() && deepseekFingerprint().equals(deepseekSignature);
    }

    public boolean hasAnyApi() {
        return isPrimaryComplete() || isBackupComplete() || isDeepseekComplete();
    }

    /** 把某条线路标记为「测试通过」。 */
    public void markVerified(String route) {
        if ("backup".equals(route)) {
            backupSignature = backupFingerprint();
        } else if ("deepseek".equals(route)) {
            deepseekSignature = deepseekFingerprint();
        } else {
            primarySignature = primaryFingerprint();
        }
    }

    // ---------- 激活状态（模块进程里记录「学习通里 hook 已生效」） ----------

    public static boolean isActivated(Context context) {
        return prefs(context).getBoolean("hookActive", false);
    }

    public static long activatedAt(Context context) {
        return prefs(context).getLong("hookActiveAt", 0L);
    }

    public static void markActivated(Context context) {
        prefs(context).edit().putBoolean("hookActive", true)
                .putLong("hookActiveAt", System.currentTimeMillis()).commit();
    }
}
