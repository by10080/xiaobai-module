package com.xiaobai.quiz;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * 职责：App 内嵌的本地 HTTP 服务（「真·本地 OCS」）——用 java.net.ServerSocket 自己写极简 HTTP/1.1。
 *
 *   Android 上没有 com.sun.net.httpserver，所以这里手写：读请求行 + headers + Content-Length body，
 *   回 "HTTP/1.1 200 OK" + "Content-Type: application/json; charset=utf-8" + "Connection: close"。
 *   只绑 127.0.0.1（外部网络连不上），只支持 GET / POST。
 *
 *   路由：
 *     GET /health                          → {"ok":true,"ver":"1.0","banks":N,"items":M,"port":P}
 *     GET|POST /query?title=..&type=..&options=..
 *                                          → 本地四级匹配（BankIndex.lookup）
 *                                            命中 {"code":0,"msg":"ok","data":{answer,from,bank,level}}
 *                                            未命中 {"code":1,"msg":"not found","data":null}（HTTP 200）
 *                                            缺 title {"code":2,"msg":"missing title","data":null}
 *     POST 的 body 也吃 JSON：{"title":"..","type":"..","options":".."}（也兼容 a=1&b=2 的 form 体）
 *     其它路径 → 404 {"code":3,...}
 *
 *   AI 兜底：本地未命中时，只有 useAi=true **且** aiAnswerer 非空 **且** 题库配置里 ai.enabled=true
 *   才会问一次模型；默认 useAi=false（只查本地题库，不发任何外网请求）。
 *
 *   线程模型：1 个 accept 线程 + 4 线程固定池（每请求一个短任务）；任何异常都吞在这层，不会崩进程。
 *   本类是纯 Java（不引 Android 类），JVM 单测里可以直接 start() 起真服务、用 HttpURLConnection 打回环。
 */
final class LocalOcsServer {

    static final String VERSION = "1.0";
    static final String HOST = "127.0.0.1";
    /** 默认端口。 */
    static final int DEFAULT_PORT = 32511;
    /** 端口被占用时顺延尝试的次数（32511 / 32512 / 32513）。 */
    static final int PORT_TRIES = 3;
    static final int MAX_BODY_BYTES = 128 * 1024;
    static final int MAX_LINE_BYTES = 8 * 1024;
    static final int SOCKET_TIMEOUT_MS = 5000;
    static final int ACCEPT_TICK_MS = 400;
    static final int POOL_SIZE = 4;
    static final int BACKLOG = 16;

    /** 题库索引来源：每次请求问一次，实现方自己按 BankStore.stamp 缓存。 */
    interface IndexProvider {
        BankIndex index();
    }

    /** 可选：本地未命中时问模型。默认不接（useAi=false）。 */
    interface AiAnswerer {
        String answer(String title, String type, String options);
    }

    private final IndexProvider provider;
    private final AiAnswerer ai;
    private final Object lock = new Object();

    private volatile ServerSocket server;
    private volatile boolean running;
    private volatile int port;
    private volatile String lastError = "";
    private volatile boolean useAi;
    private ExecutorService pool;
    private Thread acceptThread;

    LocalOcsServer(IndexProvider provider) {
        this(provider, null);
    }

    LocalOcsServer(IndexProvider provider, AiAnswerer ai) {
        this.provider = provider;
        this.ai = ai;
    }

    // ==================== 生命周期 ====================

    /**
     * 起服务。优先用 preferredPort，被占用就 +1 顺延，最多试 PORT_TRIES 次。
     * @return 实际监听端口；0 = 三次都没绑上（原因见 lastError()）
     */
    int start(int preferredPort) {
        synchronized (lock) {
            if (running && server != null && !server.isClosed()) {
                return port;
            }
            int base = preferredPort <= 0 ? DEFAULT_PORT : preferredPort;
            if (base > 65535) {
                base = DEFAULT_PORT;
            }
            for (int i = 0; i < PORT_TRIES; i++) {
                int candidate = base + i;
                if (candidate > 65535) {
                    break;
                }
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(InetAddress.getByName(HOST), candidate), BACKLOG);
                    ss.setSoTimeout(ACCEPT_TICK_MS);
                    server = ss;
                    port = candidate;
                    running = true;
                    lastError = "";
                    pool = Executors.newFixedThreadPool(POOL_SIZE, new ThreadFactory() {
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "xiaobai-local-ocs-req");
                            t.setDaemon(true);
                            return t;
                        }
                    });
                    acceptThread = new Thread(new Runnable() {
                        public void run() {
                            acceptLoop();
                        }
                    }, "xiaobai-local-ocs-accept");
                    acceptThread.setDaemon(true);
                    acceptThread.start();
                    return candidate;
                } catch (Throwable t) {
                    lastError = "bind " + HOST + ":" + candidate + " 失败: " + t;
                    closeQuietly(ss);
                }
            }
            running = false;
            server = null;
            port = 0;
            return 0;
        }
    }

    /** 停服务：关监听、断线程池、等 accept 线程退出（最多 600ms）。可重复调用。 */
    void stop() {
        synchronized (lock) {
            running = false;
            closeQuietly(server);
            server = null;
            ExecutorService p = pool;
            pool = null;
            if (p != null) {
                try {
                    p.shutdownNow();
                } catch (Throwable ignored) {
                }
            }
            Thread t = acceptThread;
            acceptThread = null;
            if (t != null && t != Thread.currentThread()) {
                try {
                    t.join(600L);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    boolean isRunning() {
        ServerSocket ss = server;
        return running && ss != null && !ss.isClosed();
    }

    int port() {
        return port;
    }

    String lastError() {
        return lastError == null ? "" : lastError;
    }

    void setUseAi(boolean on) {
        useAi = on;
    }

    boolean useAi() {
        return useAi;
    }

    /** 对外可复制的基地址，如 http://127.0.0.1:32511 */
    String baseUrl() {
        return "http://" + HOST + ":" + port;
    }

    // ==================== accept 循环 ====================

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = server;
            if (ss == null) {
                break;
            }
            Socket s;
            try {
                s = ss.accept();
            } catch (SocketTimeoutException te) {
                continue;
            } catch (Throwable t) {
                if (!running) {
                    break;
                }
                lastError = "accept: " + t;
                sleepQuietly(50L);
                continue;
            }
            if (s == null) {
                continue;
            }
            try {
                ExecutorService p = pool;
                if (p == null) {
                    closeQuietly(s);
                    continue;
                }
                final Socket sock = s;
                p.submit(new Runnable() {
                    public void run() {
                        serve(sock);
                    }
                });
            } catch (Throwable t) {
                lastError = "submit: " + t;
                closeQuietly(s);
            }
        }
    }

    // ==================== 单请求处理 ====================

    private void serve(Socket sock) {
        try {
            sock.setSoTimeout(SOCKET_TIMEOUT_MS);
            sock.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();

            String line = readLine(in);
            if (line == null) {
                return;
            }
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2) {
                writeResponse(out, 400, "Bad Request", errJson("bad request line"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            int contentLength = 0;
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) {
                    break;
                }
                int c = h.indexOf(':');
                if (c <= 0) {
                    continue;
                }
                String k = h.substring(0, c).trim().toLowerCase(Locale.ROOT);
                if ("content-length".equals(k)) {
                    try {
                        contentLength = Integer.parseInt(h.substring(c + 1).trim());
                    } catch (Throwable ignored) {
                        contentLength = 0;
                    }
                }
            }
            if (contentLength < 0) {
                contentLength = 0;
            }
            if (contentLength > MAX_BODY_BYTES) {
                writeResponse(out, 413, "Payload Too Large", errJson("body too large"));
                return;
            }
            String body = contentLength > 0 ? readBody(in, contentLength) : "";

            String path = target;
            String query = "";
            int qm = target.indexOf('?');
            if (qm >= 0) {
                path = target.substring(0, qm);
                query = target.substring(qm + 1);
            }
            path = stripAuthority(path);
            while (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }

            if ("/health".equals(path)) {
                writeResponse(out, 200, "OK", healthJson(indexNow(), port));
                return;
            }
            if ("/query".equals(path)) {
                if (!"GET".equals(method) && !"POST".equals(method)) {
                    writeResponse(out, 405, "Method Not Allowed", errJson("method not allowed"));
                    return;
                }
                Map<String, String> qp = parseQuery(query);
                if ("POST".equals(method)) {
                    applyBody(body, qp);
                }
                String title = nz(qp.get("title")).trim();
                String type = nz(qp.get("type")).trim();
                String options = nz(qp.get("options"));
                if (title.isEmpty()) {
                    writeResponse(out, 200, "OK",
                            "{\"code\":2,\"msg\":\"missing title\",\"data\":null}");
                    return;
                }
                writeResponse(out, 200, "OK", answerJson(title, type, options));
                return;
            }
            writeResponse(out, 404, "Not Found", errJson("unknown path: " + path));
        } catch (Throwable t) {
            lastError = String.valueOf(t);
        } finally {
            closeQuietly(sock);
        }
    }

    private BankIndex indexNow() {
        if (provider == null) {
            return null;
        }
        try {
            return provider.index();
        } catch (Throwable t) {
            lastError = "index: " + t;
            return null;
        }
    }

    // ==================== 响应体（纯函数，单测直接调） ====================

    static String errJson(String msg) {
        return "{\"code\":3,\"msg\":" + MiniJson.quote(msg) + ",\"data\":null}";
    }

    static String okJson(String answer, String from, String bank, String level) {
        return "{\"code\":0,\"msg\":\"ok\",\"data\":{\"answer\":" + MiniJson.quote(answer)
                + ",\"from\":" + MiniJson.quote(from)
                + ",\"bank\":" + MiniJson.quote(bank == null ? "" : bank)
                + ",\"level\":" + MiniJson.quote(level == null ? "" : level)
                + "}}";
    }

    static String healthJson(BankIndex idx, int port) {
        int banks = idx == null ? 0 : idx.bankCount;
        int items = idx == null ? 0 : idx.size();
        return "{\"ok\":true,\"ver\":" + MiniJson.quote(VERSION)
                + ",\"banks\":" + banks + ",\"items\":" + items + ",\"port\":" + port + "}";
    }

    /** /query 的核心：本地四级匹配 → 可选 AI 兜底。返回 JSON 文本。 */
    private String answerJson(String title, String type, String options) {
        BankIndex idx = indexNow();
        if (idx != null) {
            BankIndex.Match m = idx.lookup(title, splitOptions(options));
            if (m != null && m.answer != null && !m.answer.trim().isEmpty()) {
                return okJson(m.answer, "local", m.bank, m.level);
            }
        }
        if (useAi && ai != null && idx != null && idx.aiEnabled) {
            String a = null;
            try {
                a = ai.answer(title, type, options);
            } catch (Throwable t) {
                a = null;
            }
            if (a != null && !a.trim().isEmpty()) {
                return okJson(a.trim(), "ai", BankSource.AI_NAME, "ai");
            }
        }
        return "{\"code\":1,\"msg\":\"not found\",\"data\":null}";
    }

    // ==================== HTTP 读写 ====================

    private static void writeResponse(OutputStream out, int code, String reason, String json)
            throws IOException {
        byte[] body = (json == null ? "" : json).getBytes("UTF-8");
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        h.append("Content-Type: application/json; charset=utf-8\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append("Access-Control-Allow-Origin: *\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b < 0) {
                return bos.size() == 0 ? null : new String(bos.toByteArray(), "UTF-8");
            }
            if (b == '\n') {
                break;
            }
            if (b == '\r') {
                continue;
            }
            if (bos.size() >= MAX_LINE_BYTES) {
                break;
            }
            bos.write(b);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static String readBody(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n <= 0) {
                break;
            }
            off += n;
        }
        return new String(buf, 0, off, "UTF-8");
    }

    // ==================== 参数解析 ====================

    /** 解析 a=1&b=2（key 统一小写；重复 key 取第一个）。 */
    static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<String, String>();
        if (q == null || q.isEmpty()) {
            return m;
        }
        String s = q.startsWith("?") ? q.substring(1) : q;
        String[] parts = s.split("&");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p == null || p.isEmpty()) {
                continue;
            }
            int eq = p.indexOf('=');
            String k = eq < 0 ? p : p.substring(0, eq);
            String v = eq < 0 ? "" : p.substring(eq + 1);
            String dk = urlDecode(k).trim().toLowerCase(Locale.ROOT);
            if (dk.isEmpty() || m.containsKey(dk)) {
                continue;
            }
            m.put(dk, urlDecode(v));
        }
        return m;
    }

    /** POST 体：优先当 JSON 对象，其次当 form。只在查询串没给值时补进去（查询串优先）。 */
    private static void applyBody(String body, Map<String, String> qp) {
        if (body == null) {
            return;
        }
        String b = body.trim();
        if (b.isEmpty()) {
            return;
        }
        if (b.startsWith("{")) {
            Map<String, Object> m = MiniJson.asMap(MiniJson.parse(b));
            if (m == null) {
                return;
            }
            putIfMissing(qp, "title", MiniJson.pick(m, "title", "question", "stem"));
            putIfMissing(qp, "type", MiniJson.pick(m, "type"));
            putIfMissing(qp, "options", joinOptions(m.get("options")));
            return;
        }
        Map<String, String> form = parseQuery(b);
        putIfMissing(qp, "title", nz(form.get("title")));
        putIfMissing(qp, "type", nz(form.get("type")));
        putIfMissing(qp, "options", nz(form.get("options")));
    }

    /** options 既可能是字符串（"A. x\nB. y"），也可能是 JSON 数组（["A. x","B. y"]）。 */
    private static String joinOptions(Object ov) {
        if (ov == null) {
            return "";
        }
        List<Object> l = MiniJson.asList(ov);
        if (l == null) {
            return MiniJson.text(ov);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(MiniJson.text(l.get(i)));
        }
        return sb.toString();
    }

    private static void putIfMissing(Map<String, String> qp, String key, String value) {
        if (value == null || value.trim().isEmpty()) {
            return;
        }
        String cur = qp.get(key);
        if (cur != null && !cur.trim().isEmpty()) {
            return;
        }
        qp.put(key, value);
    }

    /** "A. x\nB. y" → ["A. x", "B. y"]（BankIndex 内部会再归一化掉 A. 前缀）。 */
    static List<String> splitOptions(String options) {
        List<String> out = new ArrayList<String>();
        if (options == null) {
            return out;
        }
        String[] lines = options.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i] == null ? "" : lines[i].trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    static String urlDecode(String s) {
        if (s == null) {
            return "";
        }
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) {
            return s;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '+') {
                bos.write(' ');
                continue;
            }
            if (c == '%' && i + 2 < s.length()) {
                int hi = hexVal(s.charAt(i + 1));
                int lo = hexVal(s.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    bos.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            try {
                byte[] b = String.valueOf(c).getBytes("UTF-8");
                bos.write(b, 0, b.length);
            } catch (Throwable t) {
                bos.write((byte) c);
            }
        }
        try {
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    /** 去掉 "http://host:port" 前缀（代理客户端会发绝对 URI）。 */
    private static String stripAuthority(String path) {
        String p = path == null ? "" : path;
        if (p.startsWith("http://")) {
            int i = p.indexOf('/', 7);
            return i < 0 ? "/" : p.substring(i);
        }
        if (p.startsWith("https://")) {
            int i = p.indexOf('/', 8);
            return i < 0 ? "/" : p.substring(i);
        }
        if (p.startsWith("/")) {
            return p;
        }
        return "/" + p;
    }

    // ==================== 小工具 ====================

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
