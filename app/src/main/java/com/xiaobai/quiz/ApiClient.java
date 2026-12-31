package com.xiaobai.quiz;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;

/**
 * 职责：模型接口调用（纯 HttpURLConnection，不引第三方网络库）。
 *
 *   请求（OpenAI 兼容）：
 *     POST <apiUrl>/chat/completions
 *     Authorization: Bearer <apiKey>
 *     {"model":..., "messages":[{"role":"system","content":...},{"role":"user","content":...}]}
 *     带图时 user.content = [{"type":"text","text":...},{"type":"image_url","image_url":{"url":"data:image/png;base64,..."}}]
 *
 *   三线路回退：主线路 → 备用 → DeepSeek；429/5xx 每条线路重试一次（间隔 RETRY_DELAY_MS）。
 *   错误分类：模型 / 额度 / 限流 / Key / 接口 / 上下文 / 内容审核 / 服务端 / 参数。
 *   取值：responsePath（默认 choices[0].message.content），走 JsonPath。
 */
public final class ApiClient {

    /** 单次响应最大读取字节数。 */
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    /** TCP 连接超时（毫秒）。 */
    static final int CONNECT_TIMEOUT_MS = 15000;
    /** 429 / 5xx 重试前的等待（毫秒）。 */
    static final long RETRY_DELAY_MS = 900L;
    /** 读超时下限 / 上限（秒），来自 Config.timeoutSec。 */
    static final int TIMEOUT_MIN_SEC = 5;
    static final int TIMEOUT_MAX_SEC = 120;

    private ApiClient() {
    }

    /** ask() 的返回值：ok + answer（已按 responsePath 取出）+ raw（原始响应）+ error（分类后的可读错误）。 */
    public static final class Result {
        public final boolean ok;
        public final String answer;
        public final String raw;
        public final String error;
        /** 答案来源的人类可读描述（AI 模型 · 主线路 / 本地题库命中 · xxx · 级别 exact …），写进答题日志。 */
        public final String source;

        Result(boolean ok, String answer, String raw, String error) {
            this(ok, answer, raw, error, "AI 模型");
        }

        Result(boolean ok, String answer, String raw, String error, String source) {
            this.ok = ok;
            this.answer = answer;
            this.raw = raw;
            this.error = error;
            this.source = source == null || source.trim().isEmpty() ? "AI 模型" : source.trim();
        }
    }

    static Result ok(String answer, String raw) {
        return new Result(true, answer, raw, null, "AI 模型");
    }

    /** 指定来源描述的成功结果（题库命中走这个，日志里能看出是本地库还是在线源）。 */
    static Result ok(String answer, String raw, String source) {
        return new Result(true, answer, raw, null, source);
    }

    /** 换掉来源描述（多线路回退时用来标明走的是主线路 / 备用线路 / DeepSeek）。 */
    static Result withSource(Result r, String source) {
        if (r == null) {
            return fail("请求失败", null);
        }
        return new Result(r.ok, r.answer, r.raw, r.error, source);
    }

    static Result fail(String error, String raw) {
        return new Result(false, null, raw, error);
    }

    public static Result failure(String error) {
        return new Result(false, null, null, error);
    }

    /** 把成功结果里的 answer 换成另一个值（保留 ok / raw / error / source）。 */
    public static Result withAnswer(Result r, String answer) {
        if (r == null) {
            return fail("请求失败", null);
        }
        return new Result(r.ok, answer, r.raw, r.error, r.source);
    }

    public static Result ask(Config config, String question) {
        return ask(config, question, null);
    }

    /**
     * 单次请求。
     *
     * @param config   线路配置（apiUrl / apiKey / model / systemPrompt / responsePath / timeoutSec）
     * @param question 题目文本，可为空（纯图片题）
     * @param imageUrl 图片 data URL，可为 null
     */
    public static Result ask(Config config, String question, String imageUrl) {
        if (config == null) {
            return fail("模型配置为空", null);
        }
        String base = config.apiUrl == null ? "" : config.apiUrl.trim();
        if (base.isEmpty()) {
            return fail("接口错误：还没有填写接口地址", null);
        }
        if (!base.startsWith("http://") && !base.startsWith("https://")) {
            return fail("接口错误：接口地址需要以 http:// 或 https:// 开头", null);
        }
        boolean withImage = imageUrl != null && !imageUrl.trim().isEmpty();
        if ((question == null || question.trim().isEmpty()) && !withImage) {
            return fail("没有识别到题目", null);
        }

        HttpURLConnection conn = null;
        try {
            String url = normalizeOpenAiUrl(base);
            byte[] body = buildBody(config, question, withImage ? imageUrl.trim() : null)
                    .getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(clampTimeout(config.timeoutSec) * 1000);
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            if (config.apiKey != null && !config.apiKey.trim().isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + config.apiKey.trim());
            }
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body);
                os.flush();
            } finally {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }

            int code = conn.getResponseCode();
            String text = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code >= 200 && code < 300) {
                return extract(config, text);
            }
            return fail(classifyError(config, errorSearchText(text), code), text);
        } catch (ConnectException e) {
            return fail("接口错误：无法连接接口地址", null);
        } catch (MalformedURLException e) {
            return fail("接口错误：接口地址格式不正确", null);
        } catch (SocketTimeoutException e) {
            return fail("接口错误：请求超时（" + clampTimeout(config.timeoutSec) + " 秒）", null);
        } catch (UnknownHostException e) {
            return fail("接口错误：接口域名无法解析，请检查接口地址", null);
        } catch (Throwable e) {
            return fail("接口错误：请求失败，请检查接口地址和网络（" + e.getClass().getSimpleName() + "）", null);
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 三线路回退：主 → 备用 → DeepSeek，每条线路内部对 429/5xx 重试一次。 */
    public static Result askWithFallback(Config config, String question) {
        return askWithFallback(config, question, null);
    }

    public static Result askWithFallback(Config config, String question, String imageUrl) {
        if (config == null) {
            return fail("还没有配置模型", null);
        }
        StringBuilder errors = new StringBuilder();
        String raw = null;

        if (config.isPrimaryComplete()) {
            Result r = askOnceWithRetry(config, question, imageUrl);
            if (r.ok) {
                return withSource(r, "AI 模型 · 主线路");
            }
            raw = r.raw;
            errors.append("主API：").append(errorText(r.error, "主 API 失败"));
        }
        if (config.isBackupComplete()) {
            Result r = askOnceWithRetry(config.forBackup(), question, imageUrl);
            if (r.ok) {
                return withSource(r, "AI 模型 · 备用线路");
            }
            if (raw == null) {
                raw = r.raw;
            }
            if (errors.length() > 0) {
                errors.append('\n');
            }
            errors.append("备用API：").append(errorText(r.error, "备用 API 失败"));
        }
        if (config.isDeepseekComplete()) {
            Result r = askOnceWithRetry(config.forDeepseek(), question, imageUrl);
            if (r.ok) {
                return withSource(r, "AI 模型 · DeepSeek");
            }
            if (raw == null) {
                raw = r.raw;
            }
            if (errors.length() > 0) {
                errors.append('\n');
            }
            errors.append("DeepSeek：").append(errorText(r.error, "DeepSeek 失败"));
        }
        if (errors.length() == 0) {
            return fail("还没有启用任何模型：请完整填写模型 / Key / 接口地址，并在面板点「测试连接」成功后使用", null);
        }
        return fail(errors.toString(), raw);
    }

    private static Result askOnceWithRetry(Config config, String question, String imageUrl) {
        Result r = ask(config, question, imageUrl);
        if (r.ok || !isTransient(r.error)) {
            return r;
        }
        sleepQuietly(RETRY_DELAY_MS);
        return ask(config, question, imageUrl);
    }

    private static boolean isTransient(String error) {
        if (error == null) {
            return false;
        }
        return error.contains("状态码 429") || error.contains("状态码 500") || error.contains("状态码 502")
                || error.contains("状态码 503") || error.contains("状态码 504")
                || error.contains("请求超时");   // 超时算可重试
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---------- 请求体 ----------

    private static String buildBody(Config config, String question, String imageDataUrl) throws Exception {
        JSONObject body = new JSONObject();
        if (config.model != null && !config.model.trim().isEmpty()) {
            body.put("model", config.model.trim());
        }
        JSONArray messages = new JSONArray();
        String sys = config.systemPrompt == null ? "" : config.systemPrompt.trim();
        if (!sys.isEmpty()) {
            JSONObject m = new JSONObject();
            m.put("role", "system");
            m.put("content", sys);
            messages.put(m);
        }
        JSONObject user = new JSONObject();
        user.put("role", "user");
        if (imageDataUrl != null) {
            JSONArray content = new JSONArray();
            JSONObject textPart = new JSONObject();
            textPart.put("type", "text");
            textPart.put("text", question == null ? "" : question.trim());
            content.put(textPart);
            JSONObject imgPart = new JSONObject();
            imgPart.put("type", "image_url");
            JSONObject inner = new JSONObject();
            inner.put("url", imageDataUrl);
            imgPart.put("image_url", inner);
            content.put(imgPart);
            user.put("content", content);
        } else {
            user.put("content", question == null ? "" : question.trim());
        }
        messages.put(user);
        body.put("messages", messages);
        return body.toString();
    }

    /** 用户只填了域名或 /v1 时，自动补上 /chat/completions；已写全路径则原样使用。 */
    private static String normalizeOpenAiUrl(String raw) {
        try {
            URL url = new URL(raw);
            if (url.getQuery() != null || url.getRef() != null) {
                return raw;
            }
            String path = url.getPath();
            if (path == null || path.isEmpty() || "/".equals(path) || "/v1".equals(path) || "/v1/".equals(path)) {
                String base = raw;
                while (base.endsWith("/")) {
                    base = base.substring(0, base.length() - 1);
                }
                return base + "/chat/completions";
            }
            return raw;
        } catch (Throwable t) {
            return raw;
        }
    }

    // ---------- 响应取值 ----------

    private static Result extract(Config config, String text) {
        String path = config.responsePath == null ? "" : config.responsePath.trim();
        if (path.isEmpty()) {
            return ok(text.trim(), text);
        }
        try {
            Object root = new JSONTokener(text).nextValue();
            if (root instanceof JSONObject) {
                Object err = ((JSONObject) root).opt("error");
                if (isMeaningfulError(err)) {
                    return fail(classifyError(config, errorSearchText(text), 0), text);
                }
            }
            try {
                Object value = JsonPath.get(root, path);
                if (value == null || value == JSONObject.NULL) {
                    return fail("接口错误：接口返回的答案为空", text);
                }
                return ok(value instanceof String ? ((String) value).trim() : value.toString().trim(), text);
            } catch (Exception e) {
                return fail("接口错误：接口返回格式不正确，未找到答案字段（" + path + "）", text);
            }
        } catch (Exception e) {
            return fail("接口错误：接口返回内容格式不正确", text);
        }
    }

    private static boolean isMeaningfulError(Object err) {
        if (err == null || err == JSONObject.NULL) {
            return false;
        }
        if (err instanceof JSONObject) {
            return ((JSONObject) err).length() > 0;
        }
        if (err instanceof String) {
            return !((String) err).trim().isEmpty();
        }
        if (err instanceof Boolean) {
            return ((Boolean) err).booleanValue();
        }
        return true;
    }

    // ---------- 错误分类 ----------

    private static String classifyError(Config config, String text, int status) {
        String s = text == null ? "" : text;
        String suffix = status > 0 ? "（状态码 " + status + "）" : "";
        if (isModelError(s)) {
            String model = config == null || config.model == null ? "" : config.model.trim();
            return (model.isEmpty() ? "模型错误：模型不存在或不受支持"
                    : "模型错误：模型不存在或不受支持（模型：" + model + "）") + suffix;
        }
        if (status == 402 || s.contains("insufficient_quota") || s.contains("quota")
                || s.contains("insufficient balance") || s.contains("insufficient_balance")
                || s.contains("balance") || s.contains("billing") || s.contains("额度") || s.contains("余额")) {
            return "额度不足：账户余额或调用额度不足" + suffix;
        }
        if (status == 429 || s.contains("rate limit") || s.contains("rate_limit")
                || s.contains("too many requests") || s.contains("限流") || s.contains("太频繁") || s.contains("过于频繁")) {
            return "请求太频繁：触发接口限流" + suffix;
        }
        if (status == 401 || status == 403 || isKeyError(s)) {
            return "Key错误：Key 无效或无权限" + suffix;
        }
        if (status == 404) {
            return "接口错误：接口地址不正确" + suffix;
        }
        if (status == 405) {
            return "接口错误：请求方式不支持" + suffix;
        }
        if (isInterfaceError(s)) {
            return "接口错误：接口地址或请求方式不正确" + suffix;
        }
        if (isContextError(s)) {
            return "内容过长：超过模型的上下文限制" + suffix;
        }
        if (isSafetyError(s)) {
            return "内容审核：请求内容被接口安全策略拒绝" + suffix;
        }
        if (status >= 500) {
            return "接口错误：接口服务暂时不可用" + suffix;
        }
        if (status == 400 || status == 422) {
            return "接口错误：请求参数不正确，请检查模型、Key 和接口地址" + suffix;
        }
        if (status == 0) {
            return "接口错误：接口返回错误";
        }
        return "接口错误：请求失败" + suffix;
    }

    private static boolean isModelError(String s) {
        String[] exact = {"model_not_found", "model not found", "model_not_supported", "model not supported",
                "supported api model names", "supported model", "unknown model", "invalid model",
                "model does not exist", "model doesn't exist", "model not exist", "model is not supported",
                "model not available", "model_not_available", "模型不存在", "模型不支持", "无效模型",
                "无效的模型", "模型不可用", "模型错误"};
        for (String e : exact) {
            if (s.contains(e)) {
                return true;
            }
        }
        if (s.contains("model") || s.contains("模型")) {
            String[] hints = {"not found", "not exist", "does not exist", "doesn't exist", "not supported",
                    "unsupported", "not available", "unavailable", "invalid", "unknown", "deprecated",
                    "不存在", "不支持", "不可用", "无效"};
            for (String h : hints) {
                if (s.contains(h)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isKeyError(String s) {
        String[] marks = {"invalid_api_key", "invalid api key", "incorrect api key", "api key incorrect",
                "wrong api key", "api key invalid", "api key is invalid", "api key not valid",
                "authentication", "unauthorized", "invalid token", "token expired", "permission denied",
                "access denied", "forbidden", "no permission", "key错误", "密钥错误", "无权限", "令牌无效"};
        for (String m : marks) {
            if (s.contains(m)) {
                return true;
            }
        }
        return s.contains("api key") && (s.contains("invalid") || s.contains("incorrect")
                || s.contains("expired") || s.contains("missing"));
    }

    private static boolean isInterfaceError(String s) {
        String[] marks = {"invalid url", "invalid_url", "unknown url", "unsupported endpoint", "endpoint not found",
                "path not found", "route not found", "method not allowed", "unsupported method",
                "接口地址", "接口不存在", "地址错误", "请求方式"};
        for (String m : marks) {
            if (s.contains(m)) {
                return true;
            }
        }
        return s.contains("not found") && (s.contains("url") || s.contains("endpoint")
                || s.contains("path") || s.contains("route") || s.contains("接口"));
    }

    private static boolean isContextError(String s) {
        return s.contains("context_length_exceeded") || s.contains("context length") || s.contains("context_length")
                || s.contains("maximum context") || s.contains("too many tokens") || s.contains("token limit")
                || s.contains("prompt is too long") || s.contains("上下文");
    }

    private static boolean isSafetyError(String s) {
        return s.contains("content_policy") || s.contains("content policy") || s.contains("content filter")
                || s.contains("content_filter") || s.contains("moderation") || s.contains("safety")
                || s.contains("unsafe") || s.contains("内容安全") || s.contains("审核");
    }

    /** 从错误响应体里抽出可搜索的字段串（error.message / error.code / message / detail ...），转小写。 */
    private static String errorSearchText(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.trim();
        if (t.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try {
            Object root = new JSONTokener(t).nextValue();
            if (root instanceof JSONObject) {
                JSONObject o = (JSONObject) root;
                Object err = o.opt("error");
                if (err instanceof JSONObject) {
                    JSONObject e = (JSONObject) err;
                    appendField(sb, e.optString("message", ""));
                    appendField(sb, e.optString("code", ""));
                    appendField(sb, e.optString("type", ""));
                    appendField(sb, e.optString("param", ""));
                    if (sb.length() == 0) {
                        appendField(sb, err.toString());
                    }
                } else if (err instanceof String) {
                    appendField(sb, (String) err);
                }
                appendField(sb, o.optString("message", ""));
                appendField(sb, o.optString("detail", ""));
                appendField(sb, o.optString("msg", ""));
                appendField(sb, o.optString("code", ""));
                appendField(sb, o.optString("type", ""));
            } else {
                appendField(sb, t);
            }
        } catch (Throwable ignored) {
            appendField(sb, t);
        }
        return sb.toString().toLowerCase(Locale.ROOT)
                .replace("invalid_request_error", " ")
                .replace("invalid_request", " ")
                .replace("api_error", " ")
                .replace("server_error", " ")
                .replace("unknown_error", " ")
                .replace("bad_request", " ");
    }

    private static void appendField(StringBuilder sb, String s) {
        if (s == null) {
            return;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return;
        }
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(t);
    }

    // ---------- 工具 ----------

    private static String readStream(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                total += n;
                if (total >= MAX_RESPONSE_BYTES) {
                    break;
                }
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static int clampTimeout(int sec) {
        return Math.max(TIMEOUT_MIN_SEC, Math.min(TIMEOUT_MAX_SEC, sec));
    }

    private static String errorText(String error, String fallback) {
        return (error == null || error.trim().isEmpty()) ? fallback : error;
    }

    static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** 供面板「测试连接」遍历线路时使用：把当前生效的线路名返回出来。 */
    public static String describeRoutes(Config c) {
        StringBuilder sb = new StringBuilder();
        if (c.isPrimaryComplete()) {
            sb.append("[主]").append(c.model);
        }
        if (c.isBackupComplete()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("[备用]").append(c.backupModel);
        }
        if (c.isDeepseekComplete()) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append("[DeepSeek]").append(Config.DEEPSEEK_MODEL);
        }
        return sb.length() == 0 ? "(无)" : sb.toString();
    }

    // 保留 iterator 引用，避免部分实现里 JSONObject.keys() 的顺序问题导致编译告警
    static Iterator<String> keys(JSONObject o) {
        return o.keys();
    }
}
