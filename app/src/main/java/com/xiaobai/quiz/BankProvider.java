package com.xiaobai.quiz;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.util.List;

/**
 * 职责：把「已启用题库」以只读 ContentProvider 暴露给其它进程（目标进程 = 学习通）。
 *   authority：com.xiaobai.quiz.bank，exported=true，只支持 query。
 *   安全：沿用 ConfigBridge 的 token 校验（ConfigBridge.match）——
 *         token 可放 uri 的 ?token= 查询参数，也可放 selectionArgs[0]；
 *         无 root 时两侧都会落到编译期 FIXED_TOKEN，所以不需要 root 也能握手。
 *   端点：
 *     content://com.xiaobai.quiz.bank/meta   一行：stamp / total / enabled / json=""（轻量探测用）
 *     content://com.xiaobai.quiz.bank/all    一行：stamp / total / enabled / json=合并 JSON（已启用库）
 *     content://com.xiaobai.quiz.bank/record      insert：目标进程交一行答题记录 → 合并进答题历史
 *     content://com.xiaobai.quiz.bank/autosave    insert：目标进程交一道已作答的题 → 追加进「自动收藏」
 *        values 里的列名 json = {"stem":..,"options":[..],"answer":..,"type":..}（也接受同名 uri 查询参数）
 *        返回值：加了 ?added=1 / ?added=0 的 uri；token 不对 / 载荷无效 → null
 *        为什么加这条：广播在模块 App 处于后台缓存态时会被系统延迟派发（要等 App 回到前台才落地），
 *        provider 调用则由系统直接把进程拉起来，答题当时就能写盘。
 *   insert / update / delete 一律不支持；openFile 抛 FileNotFoundException（这是数据通道，不是文件通道）。
 */
public class BankProvider extends ContentProvider {

    public static final String AUTHORITY = "com.xiaobai.quiz.bank";
    public static final Uri BASE_URI = Uri.parse("content://" + AUTHORITY);
    public static final String PATH_META = "meta";
    public static final String PATH_ALL = "all";

    public static final String COL_STAMP = "stamp";
    public static final String COL_TOTAL = "total";
    public static final String COL_ENABLED = "enabled";
    public static final String COL_JSON = "json";
    public static final String COL_ERROR = "error";

    public static final String PARAM_TOKEN = "token";

    /** insert 通道：目标进程交一道题过来（自动收藏）。 */
    public static final String PATH_AUTOSAVE = "autosave";
    /** insert 时值里携带载荷的列名。 */
    public static final String COL_JSON_IN = "json";
    /** insert 通道：目标进程交一行答题记录（AnswerLog 格式）过来 → 合并进答题历史。 */
    public static final String PATH_RECORD = "record";
    /** insert 时携带答题记录行的列名。 */
    public static final String COL_RECORD_IN = "record";

    private static final String[] COLUMNS = {
            COL_STAMP, COL_TOTAL, COL_ENABLED, COL_JSON, COL_ERROR
    };

    /** 合并 JSON 的内存缓存（按 stamp 命中），避免每次 query 都重新读盘拼串。 */
    private static volatile String cachedStamp = "";
    private static volatile String cachedJson = "";
    private static volatile int cachedTotal = 0;
    private static volatile int cachedEnabled = 0;

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(COLUMNS);
        Context ctx = getContext();
        String token = uri == null ? null : uri.getQueryParameter(PARAM_TOKEN);
        if ((token == null || token.trim().isEmpty())
                && selectionArgs != null && selectionArgs.length > 0) {
            token = selectionArgs[0];
        }
        if (!ConfigBridge.match(ctx, token)) {
            cursor.addRow(new Object[]{"", 0, 0, "", "token"});
            return cursor;
        }
        try {
            String path = uri == null ? "" : uri.getPath();
            if (path == null) {
                path = "";
            }
            if (path.startsWith("/")) {
                path = path.substring(1);
            }
            if (!PATH_ALL.equals(path) && !PATH_META.equals(path)) {
                cursor.addRow(new Object[]{"", 0, 0, "", "path"});
                return cursor;
            }
            load(ctx);
            String json = PATH_ALL.equals(path) ? cachedJson : "";
            cursor.addRow(new Object[]{cachedStamp, cachedTotal, cachedEnabled, json, ""});
        } catch (Throwable t) {
            cursor.addRow(new Object[]{"", 0, 0, "", String.valueOf(t.getMessage())});
        }
        return cursor;
    }

    /** 刷新缓存：stamp 没变就沿用上一份合并 JSON。 */
    private static synchronized void load(Context ctx) {
        List<BankStore.BankMeta> metas = BankStore.listBanks(ctx);
        int total = 0;
        int enabled = 0;
        for (int i = 0; i < metas.size(); i++) {
            BankStore.BankMeta m = metas.get(i);
            total += m.count;
            if (m.enabled) {
                enabled += m.count;
            }
        }
        String stamp = BankStore.stamp(ctx);
        if (stamp.equals(cachedStamp) && cachedJson != null && !cachedJson.isEmpty()) {
            cachedTotal = total;
            cachedEnabled = enabled;
            return;
        }
        cachedStamp = stamp;
        cachedTotal = total;
        cachedEnabled = enabled;
        cachedJson = BankStore.mergedJson(ctx, true);
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.xiaobai.bank";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        Context ctx = getContext();
        if (ctx == null || uri == null) {
            return null;
        }
        String token = uri.getQueryParameter(PARAM_TOKEN);
        if (!ConfigBridge.match(ctx, token)) {
            return null;
        }
        String path = uri.getPath();
        if (path != null && path.startsWith("/")) {
            path = path.substring(1);
        }
        try {
            if (PATH_RECORD.equals(path)) {
                String line = values == null ? null : values.getAsString(COL_RECORD_IN);
                if (line == null || line.isEmpty()) {
                    line = uri.getQueryParameter(COL_RECORD_IN);   // 也接受 uri 查询参数（content CLI 调试用）
                }
                if (line == null || !line.startsWith(AnswerLog.PREFIX)) {
                    return null;
                }
                AnswerHistoryStore.merge(ctx, line);
                return uri.buildUpon().appendQueryParameter("added", "1").build();
            }
            if (!PATH_AUTOSAVE.equals(path)) {
                return null;
            }
            String json = values == null ? null : values.getAsString(COL_JSON_IN);
            if (json == null || json.trim().isEmpty()) {
                json = uri.getQueryParameter(COL_JSON_IN);          // 也接受 uri 查询参数（content CLI 调试用）
            }
            if (json == null || json.trim().isEmpty()) {
                return null;
            }
            boolean added = BankAuto.savePayload(ctx, json);
            AppLog.i(ctx, added ? "自动收藏 +1（provider）" : "自动收藏：重复，跳过");
            return uri.buildUpon().appendQueryParameter("added", added ? "1" : "0").build();
        } catch (Throwable t) {
            AppLog.i(ctx, "题库写入失败：" + t.getMessage());
            return null;
        }
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        throw new FileNotFoundException("只支持 query：content://" + AUTHORITY + "/" + PATH_ALL
                + "?token=...");
    }
}
