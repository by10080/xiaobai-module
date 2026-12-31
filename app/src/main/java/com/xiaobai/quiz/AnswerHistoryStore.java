package com.xiaobai.quiz;

import android.content.Context;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 职责：答题记录本地存储（模块进程的 filesDir/answer_history.log）。
 *   一行一条 AnswerLog 格式；按 key（时间+类型+题目+答案）去重；按时间倒序；最多保留 MAX_RECORDS 条。
 *   写入来源：目标进程通过 ACTION_ANSWER_RECORD 广播发过来的一行文本。
 */
final class AnswerHistoryStore {

    private static final String FILE_NAME = "answer_history.log";
    private static final int MAX_RECORDS = 300;
    private static final Object LOCK = new Object();

    private AnswerHistoryStore() {
    }

    static List<AnswerLog.Entry> records(Context context) {
        if (context == null) {
            return new ArrayList<AnswerLog.Entry>();
        }
        synchronized (LOCK) {
            return sorted(loadLocked(context).values());
        }
    }

    /** 合并一段文本（可多行）里的答题记录。 */
    static void merge(Context context, String text) {
        if (context == null || text == null) {
            return;
        }
        List<AnswerLog.Entry> parsed = AnswerLog.parse(text);
        if (parsed.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            Map<String, AnswerLog.Entry> all = loadLocked(context);
            boolean changed = false;
            for (AnswerLog.Entry e : parsed) {
                if (all.put(e.key(), e) == null) {
                    changed = true;
                }
            }
            if (changed) {
                List<AnswerLog.Entry> list = sorted(all.values());
                if (list.size() > MAX_RECORDS) {
                    list = new ArrayList<AnswerLog.Entry>(list.subList(0, MAX_RECORDS));
                }
                writeLocked(context, list);
            }
        }
    }

    static void clear(Context context) {
        if (context == null) {
            return;
        }
        synchronized (LOCK) {
            writeLocked(context, new ArrayList<AnswerLog.Entry>());
        }
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), FILE_NAME);
    }

    private static Map<String, AnswerLog.Entry> loadLocked(Context context) {
        Map<String, AnswerLog.Entry> map = new LinkedHashMap<String, AnswerLog.Entry>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(file(context)), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                AnswerLog.Entry e = AnswerLog.decodeLine(line);
                if (e != null) {
                    map.put(e.key(), e);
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
        return map;
    }

    private static void writeLocked(Context context, List<AnswerLog.Entry> list) {
        BufferedWriter bw = null;
        try {
            File f = file(context);
            File parent = f.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(f, false), StandardCharsets.UTF_8));
            for (AnswerLog.Entry e : list) {
                bw.write(e.raw());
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

    private static List<AnswerLog.Entry> sorted(Collection<AnswerLog.Entry> values) {
        List<AnswerLog.Entry> list = new ArrayList<AnswerLog.Entry>(values);
        Collections.sort(list, new Comparator<AnswerLog.Entry>() {
            public int compare(AnswerLog.Entry a, AnswerLog.Entry b) {
                return b.time.compareTo(a.time);
            }
        });
        return list;
    }
}
