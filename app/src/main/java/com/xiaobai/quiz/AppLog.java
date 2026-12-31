package com.xiaobai.quiz;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

/**
 * 职责：模块进程（配置面板）侧的日志。
 *   落盘到 filesDir/xiaobai.log，最多保留 MAX_LINES 行；同时打 logcat。
 *   目标进程里也能调用（写的是目标 App 自己的 filesDir）。
 */
final class AppLog {

    private static final String FILE_NAME = "xiaobai.log";
    private static final int MAX_LINES = 500;
    static final String TAG = "XiaobaiApp";

    private static final Object LOCK = new Object();
    private static final LinkedList<String> LINES = new LinkedList<String>();
    private static boolean loaded;

    private AppLog() {
    }

    static void i(Context context, String msg) {
        if (context == null || msg == null) {
            return;
        }
        String line = stamp() + " " + msg;
        synchronized (LOCK) {
            loadLocked(context);
            LINES.addLast(line);
            while (LINES.size() > MAX_LINES) {
                LINES.removeFirst();
            }
            persistLocked(context);
        }
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    static List<String> lines(Context context) {
        synchronized (LOCK) {
            loadLocked(context);
            return new ArrayList<String>(LINES);
        }
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), FILE_NAME);
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    private static void loadLocked(Context context) {
        if (loaded) {
            return;
        }
        loaded = true;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(file(context)), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                LINES.addLast(line);
                while (LINES.size() > MAX_LINES) {
                    LINES.removeFirst();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void persistLocked(Context context) {
        BufferedWriter bw = null;
        try {
            File f = file(context);
            File parent = f.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f, false), StandardCharsets.UTF_8));
            for (String line : LINES) {
                bw.write(line);
                bw.newLine();
            }
        } catch (Throwable ignored) {
        } finally {
            if (bw != null) {
                try {
                    bw.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
