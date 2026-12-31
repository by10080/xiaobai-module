package com.xiaobai.quiz;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 职责：极简 su 执行器。仅用于把配置镜像写进 Settings.Global（跨进程配置通道之一）。
 *   - 用 /system/bin/sh -c "su -c <cmd>" 或者直接 su，两种都试
 *   - 带超时（默认 10s），超时 kill 进程，不让钩子线程被卡死
 * 不依赖任何第三方库。
 */
final class RootShell {

    static final long DEFAULT_TIMEOUT_SEC = 10L;

    private RootShell() {
    }

    static final class Result {
        final boolean ok;
        final int exitCode;
        final String output;

        Result(boolean ok, int exitCode, String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
        }
    }

    static Result run(String command) {
        return run(command, DEFAULT_TIMEOUT_SEC);
    }

    static Result run(String command, long timeoutSec) {
        if (command == null || command.trim().isEmpty()) {
            return new Result(false, -1, "empty command");
        }
        // 先走 su -c；shell 里再用 sh -c 包裹，保证重定向 / && 这类语法被解析
        Result r = exec(new String[]{"su", "-c", "/system/bin/sh -c " + quote(command)}, timeoutSec);
        if (r.ok) {
            return r;
        }
        Result r2 = exec(new String[]{"/system/bin/su", "-c", "/system/bin/sh -c " + quote(command)}, timeoutSec);
        if (r2.ok) {
            return r2;
        }
        // 没有 root 时至少尝试普通 sh（settings put 通常无权限，但 ping 之类只读命令可跑）
        return exec(new String[]{"/system/bin/sh", "-c", command}, timeoutSec);
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static Result exec(String[] argv, long timeoutSec) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(true);
            p = pb.start();
            InputStream in = p.getInputStream();
            final ByteArrayOutputStream bos = new ByteArrayOutputStream();
            final InputStream fin = in;
            Thread reader = new Thread(new Runnable() {
                public void run() {
                    try {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = fin.read(buf)) > 0) {
                            synchronized (bos) {
                                if (bos.size() < (1 << 20)) {
                                    bos.write(buf, 0, n);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, "xiaobai-root-reader");
            reader.setDaemon(true);
            reader.start();
            boolean finished = p.waitFor(timeoutSec <= 0 ? DEFAULT_TIMEOUT_SEC : timeoutSec,
                    java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
                return new Result(false, -2, "timeout");
            }
            reader.join(500L);
            String out;
            synchronized (bos) {
                out = new String(bos.toByteArray(), "UTF-8");
            }
            int code = 0;
            try {
                code = p.exitValue();
            } catch (Throwable ignored) {
            }
            return new Result(code == 0, code, out);
        } catch (Throwable t) {
            return new Result(false, -1, String.valueOf(t));
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
