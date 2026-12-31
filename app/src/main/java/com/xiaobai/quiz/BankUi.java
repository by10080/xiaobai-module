package com.xiaobai.quiz;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 职责：「题库」页的全部交互（模块进程里跑）。
 *   顶部统计卡：启用库数 / 总条数 / 最近更新；
 *   列表：每个库一行（名称 / 条数+更新时间 / 启用开关 / 删除）；
 *   操作：导入文件（ACTION_OPEN_DOCUMENT，可多选，支持 json/csv/tsv/txt/xlsx/docx）、
 *         新建一条、扫描目录导入（/sdcard/XiaobaiQuiz/bank/）、导出全部 JSON、清空全部。
 * 所有读写都走 BankStore（filesDir/banks），写完自动同步镜像，目标进程下一题就能用上。
 */
final class BankUi {

    private static final int REQ_PICK_FILES = 1001;
    private static final int REQ_STORAGE_PERM = 1002;
    /** 目录批量导入用的公共目录（App 外可访问）。 */
    private static final String PUBLIC_DIR = "XiaobaiQuiz";
    private static final String PUBLIC_BANK_DIR = "bank";

    private final Activity act;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private LinearLayout listBox;
    private LinearLayout emptyBox;
    private TextView tvSummary;
    private Button btnImport;
    private Button btnNew;
    private Button btnDir;
    private Button btnExport;
    private Button btnClear;
    private Button btnOcs;
    /** 「从答题历史生成题库」。 */
    private Button btnHistory;
    /** 「答题自动入库」开关（默认开，可关）。 */
    private Switch swAutoSave;
    /** setChecked 程序化回填时置位，避免触发监听器重复写盘。 */
    private boolean fillingAutoSave;

    /**
     * 当前活着的题库页实例（同一时刻只有一个 MainActivity）。
     * 后台（广播接收器）往「自动收藏」/「答题历史」里写完题，调 notifyBankChanged() 让列表立刻刷出来，
     * 不用等用户切页 / 重新进 App。
     */
    private static volatile BankUi current;

    // ---------- 本地题库服务卡片 ----------
    private Switch swLocalOcs;
    private TextView tvLocalOcsStatus;
    private TextView tvLocalOcsHint;
    private Button btnLocalOcsCopy;
    /** setChecked 会触发监听器：程序化回填状态时置位，避免当成用户点开关。 */
    private boolean fillingLocal;

    private Runnable pendingAfterPermission;

    BankUi(Activity act) {
        this.act = act;
    }

    void attach() {
        if (act == null) {
            return;
        }
        listBox = (LinearLayout) act.findViewById(R.id.bankList);
        emptyBox = (LinearLayout) act.findViewById(R.id.bankEmpty);
        tvSummary = (TextView) act.findViewById(R.id.tvBankSummary);
        btnImport = (Button) act.findViewById(R.id.btnBankImport);
        btnNew = (Button) act.findViewById(R.id.btnBankNew);
        btnDir = (Button) act.findViewById(R.id.btnBankDir);
        btnExport = (Button) act.findViewById(R.id.btnBankExport);
        btnClear = (Button) act.findViewById(R.id.btnBankClear);
        btnOcs = (Button) act.findViewById(R.id.btnBankOcs);
        btnHistory = (Button) act.findViewById(R.id.btnBankHistory);
        current = this;

        if (btnImport != null) {
            btnImport.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    pickFiles();
                }
            });
        }
        if (btnNew != null) {
            btnNew.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    showNewQuestionDialog();
                }
            });
        }
        if (btnDir != null) {
            btnDir.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    runWithStorage(new Runnable() {
                        public void run() {
                            importDirectory();
                        }
                    });
                }
            });
        }
        if (btnExport != null) {
            btnExport.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    runWithStorage(new Runnable() {
                        public void run() {
                            exportAll();
                        }
                    });
                }
            });
        }
        if (btnClear != null) {
            btnClear.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    confirmClearAll();
                }
            });
        }
        if (btnOcs != null) {
            btnOcs.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    showOcsDialog(null);
                }
            });
        }
        if (btnHistory != null) {
            btnHistory.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    generateFromHistory();
                }
            });
        }
        swAutoSave = (Switch) act.findViewById(R.id.swBankAutoSave);
        if (swAutoSave != null) {
            swAutoSave.setOnCheckedChangeListener(
                    new android.widget.CompoundButton.OnCheckedChangeListener() {
                        public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                            if (fillingAutoSave) {
                                return;
                            }
                            onAutoSaveToggle(checked);
                        }
                    });
        }

        // ---------- 本地题库服务（127.0.0.1:32511） ----------
        swLocalOcs = (Switch) act.findViewById(R.id.swLocalOcs);
        tvLocalOcsStatus = (TextView) act.findViewById(R.id.tvLocalOcsStatus);
        tvLocalOcsHint = (TextView) act.findViewById(R.id.tvLocalOcsHint);
        btnLocalOcsCopy = (Button) act.findViewById(R.id.btnLocalOcsCopy);
        if (swLocalOcs != null) {
            swLocalOcs.setOnCheckedChangeListener(
                    new android.widget.CompoundButton.OnCheckedChangeListener() {
                        public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                            if (fillingLocal) {
                                return;
                            }
                            onLocalOcsToggle(checked);
                        }
                    });
        }
        if (btnLocalOcsCopy != null) {
            btnLocalOcsCopy.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    copyLocalOcsAddress();
                }
            });
        }
        refresh();
    }

    // ==================== 列表 / 统计 ====================

    /**
     * 重建题库来源列表。一行 = 一个来源（本地库 / 在线题库源 OCS / 「AI 模型作答」），
     * 三种来源都有同一个勾选框：勾上参与答题，取消勾选就不参与（AI 取消后完全不请求模型）。
     * 列表顺序 = 答题时的查询顺序：本地库 → 在线源（按 sources 里的先后）→ AI 模型作答。
     */
    void refresh() {
        if (act == null) {
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                final List<BankStore.BankMeta> metas = BankStore.listBanks(act);
                final boolean aiOn = BankSources.aiEnabled(act);
                final List<BankSource> ocs = BankSources.listOcs(act);
                final String stamp = new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                        .format(new Date(System.currentTimeMillis()));

                final List<BankSource> rows = new ArrayList<BankSource>();
                int localOn = 0;
                int localEnabledCount = 0;
                int localTotalCount = 0;
                long latest = 0L;
                for (int i = 0; i < metas.size(); i++) {
                    BankStore.BankMeta m = metas.get(i);
                    if (m.enabled) {
                        localOn++;
                        localEnabledCount += m.count;
                    }
                    localTotalCount += m.count;
                    if (m.updatedAt > latest) {
                        latest = m.updatedAt;
                    }
                    rows.add(BankSource.local(m.name, m.enabled, m.count, m.updatedAt));
                }
                int ocsOn = 0;
                for (int i = 0; i < ocs.size(); i++) {
                    if (ocs.get(i).enabled) {
                        ocsOn++;
                    }
                    rows.add(ocs.get(i));
                }
                rows.add(BankSource.ai(aiOn));

                final int fLocalCount = metas.size();
                final int fOcsCount = ocs.size();
                final int fEnabledItems = localOn + ocsOn + (aiOn ? 1 : 0);
                final int fTotalItems = rows.size();
                final int fLocalEnabledCount = localEnabledCount;
                final int fLocalTotalCount = localTotalCount;
                final long fLatest = latest;

                ui.post(new Runnable() {
                    public void run() {
                        if (tvSummary != null) {
                            String last = fLatest > 0L
                                    ? new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                                    .format(new Date(fLatest))
                                    : "—";
                            tvSummary.setText("启用 " + fEnabledItems + " 项 / 共 " + fTotalItems + " 项"
                                    + "（本地库 " + fLocalCount + " 个 + 在线 " + fOcsCount + " 个 + AI 1 个）"
                                    + "\n总条数 " + fLocalTotalCount + " 条（启用的本地库 "
                                    + fLocalEnabledCount + " 条）· 最近更新 " + last
                                    + "（" + stamp + " 刷新）"
                                    + "\n答题顺序：本地库 → 在线题库源 → AI 模型作答（没勾的源不参与）");
                        }
                        rebuildList(rows, fLocalCount == 0 && fOcsCount == 0);
                        refreshAutoSaveSwitch();
                        refreshLocalOcs();
                    }
                });
            }
        }, "xiaobai-bank-refresh").start();
    }

    private void rebuildList(List<BankSource> rows, boolean nothingButAi) {
        if (listBox == null) {
            return;
        }
        listBox.removeAllViews();
        if (emptyBox != null) {
            emptyBox.setVisibility(nothingButAi ? View.VISIBLE : View.GONE);
        }
        for (int i = 0; i < rows.size(); i++) {
            listBox.addView(buildRow(rows.get(i)));
        }
    }

    private View buildRow(final BankSource src) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_card);
        row.setPadding(dp(8), dp(10), dp(8), dp(10));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rp.topMargin = dp(8);
        row.setLayoutParams(rp);

        // 勾选框：一行一个，三种来源都靠它决定参不参与答题
        android.widget.CheckBox cb = new android.widget.CheckBox(act);
        cb.setChecked(src.enabled);
        cb.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                onToggle(src, checked);
            }
        });
        row.addView(cb);

        LinearLayout texts = new LinearLayout(act);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView name = new TextView(act);
        name.setText(src.name);
        name.setTextSize(14);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setTextColor(act.getColor(R.color.xb_text_primary));
        name.setSingleLine(true);
        texts.addView(name);

        TextView info = new TextView(act);
        info.setTextSize(11);
        info.setTextColor(act.getColor(R.color.xb_text_secondary));
        String when = "";
        if (src.isLocal() && src.updatedAt > 0L) {
            when = " · " + new SimpleDateFormat("MM-dd HH:mm", Locale.US)
                    .format(new Date(src.updatedAt));
        }
        info.setText("[" + src.typeLabel() + "] " + src.detail() + when
                + (src.enabled ? "" : " · 已停用"));
        texts.addView(info);
        row.addView(texts);

        if (src.isOcs()) {
            // 在线源的查询顺序可调（上移 / 下移）
            row.addView(smallAction("↑", new View.OnClickListener() {
                public void onClick(View v) {
                    moveOcs(src.name, -1);
                }
            }));
            row.addView(smallAction("↓", new View.OnClickListener() {
                public void onClick(View v) {
                    moveOcs(src.name, 1);
                }
            }));
            row.addView(smallAction("改", new View.OnClickListener() {
                public void onClick(View v) {
                    showOcsDialog(src);
                }
            }));
        }
        if (!src.isAi()) {
            // AI 那条不能删，只能取消勾选
            TextView del = new TextView(act);
            del.setText("删除");
            del.setTextSize(12);
            del.setTextColor(act.getColor(R.color.xiaobai_accent));
            del.setPadding(dp(6), dp(8), dp(4), dp(8));
            del.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (src.isOcs()) {
                        confirmDeleteOcs(src.name);
                    } else {
                        confirmDelete(src.name);
                    }
                }
            });
            row.addView(del);
        }
        return row;
    }

    private TextView smallAction(String label, View.OnClickListener l) {
        TextView tv = new TextView(act);
        tv.setText(label);
        tv.setTextSize(13);
        tv.setTextColor(act.getColor(R.color.xb_text_secondary));
        tv.setPadding(dp(6), dp(8), dp(6), dp(8));
        tv.setOnClickListener(l);
        return tv;
    }

    private void onToggle(BankSource src, final boolean on) {
        final String name = src.name;
        final String type = src.type;
        new Thread(new Runnable() {
            public void run() {
                if (BankSource.TYPE_AI.equals(type)) {
                    BankSources.setAiEnabled(act, on);
                } else if (BankSource.TYPE_OCS.equals(type)) {
                    BankSources.setOcsEnabled(act, name, on);
                    // 勾的是内置的「本地题库服务」那条 → 服务跟着开 / 关
                    if (BankSources.isBuiltin(BankSources.findOcs(act, name))) {
                        if (on) {
                            BankSources.setLocalEnabled(act, true, 0);
                            LocalOcsService.startNow(act);
                        } else {
                            LocalOcsService.stopNow(act);
                        }
                        ui.postDelayed(new Runnable() {
                            public void run() {
                                refreshLocalOcs();
                            }
                        }, 900L);
                    }
                } else {
                    BankStore.setEnabled(act, name, on);
                }
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        toast(on ? "已启用「" + name + "」" : "已停用「" + name + "」");
                    }
                });
            }
        }, "xiaobai-bank-toggle").start();
    }

    // ==================== 本地题库服务卡片 ====================

    /** 刷新卡片：状态（运行中 / 已停止）、端口、开关位置。主线程调用。 */
    private void refreshLocalOcs() {
        if (act == null) {
            return;
        }
        BankSources.LocalCfg cfg = BankSources.localCfg(act);
        boolean on = LocalOcsService.isRunning();
        int port = on ? LocalOcsService.runningPort() : cfg.port;
        if (port <= 0) {
            port = LocalOcsServer.DEFAULT_PORT;
        }
        if (swLocalOcs != null) {
            fillingLocal = true;
            swLocalOcs.setChecked(on);
            fillingLocal = false;
        }
        if (tvLocalOcsStatus != null) {
            tvLocalOcsStatus.setText((on ? "● 运行中" : "○ 已停止")
                    + " · 端口 " + port
                    + " · " + LocalOcsServer.HOST + ":" + port + "/query"
                    + (on ? "" : (LocalOcsService.lastError().isEmpty()
                    ? "" : "\n上次失败：" + LocalOcsService.lastError())));
        }
        if (tvLocalOcsHint != null) {
            String base = act.getString(R.string.xb_local_ocs_hint);
            tvLocalOcsHint.setText(base
                    + "\n当前监听 " + LocalOcsServer.HOST + ":" + port
                    + (on ? "（运行中）" : "（未启动）")
                    + "\n开关关着时，内置的「" + BankSources.BUILTIN_NAME + "」那条在线源会被停用");
        }
    }

    /** 开 / 关本地服务：写 sources.json（localOcs.enabled + 内置源 enabled）→ 启停前台服务。 */
    private void onLocalOcsToggle(final boolean on) {
        new Thread(new Runnable() {
            public void run() {
                if (on) {
                    BankSources.LocalCfg cfg = BankSources.localCfg(act);
                    BankSources.setLocalEnabled(act, true, cfg.port);
                    BankSources.ensureBuiltin(act, cfg.port, true);
                    LocalOcsService.startNow(act);
                } else {
                    LocalOcsService.stopNow(act);
                    BankSources.setLocalEnabled(act, false, 0);
                    BankSources.ensureBuiltin(act, 0, false);
                }
                LocalOcsService.invalidateIndex();
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        toast(on ? "本地题库服务已开启" : "本地题库服务已关闭");
                    }
                });
            }
        }, "xiaobai-local-ocs-toggle").start();
        // 端口顺延 / 服务启停要一点时间，900ms 后再刷一次卡片
        ui.postDelayed(new Runnable() {
            public void run() {
                refreshLocalOcs();
            }
        }, 900L);
    }

    /** 复制 OCS 模板地址（含 ${title} ${type} ${options} 占位符）。 */
    private void copyLocalOcsAddress() {
        int port = LocalOcsService.isRunning()
                ? LocalOcsService.runningPort() : BankSources.localCfg(act).port;
        String url = BankSources.builtinUrl(port);
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    act.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                toast("没有剪贴板服务");
                return;
            }
            cm.setPrimaryClip(android.content.ClipData.newPlainText("本地题库地址", url));
            toast("已复制：" + url);
        } catch (Throwable t) {
            toast("复制失败：" + t);
        }
    }

    private void moveOcs(final String name, final int delta) {
        new Thread(new Runnable() {
            public void run() {
                BankSources.moveOcs(act, name, delta);
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                    }
                });
            }
        }, "xiaobai-bank-move").start();
    }

    private void confirmDeleteOcs(final String name) {
        new AlertDialog.Builder(act)
                .setTitle("删除在线题库源")
                .setMessage("删除「" + name + "」这条在线题库源？（本地题目不受影响）")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        new Thread(new Runnable() {
                            public void run() {
                                BankSources.deleteOcs(act, name);
                                ui.post(new Runnable() {
                                    public void run() {
                                        refresh();
                                        toast("已删除「" + name + "」");
                                    }
                                });
                            }
                        }, "xiaobai-ocs-del").start();
                    }
                }).show();
    }

    private void confirmDelete(final String name) {
        new AlertDialog.Builder(act)
                .setTitle("删除题库")
                .setMessage("删除「" + name + "」以及里面的全部题目？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        new Thread(new Runnable() {
                            public void run() {
                                BankStore.deleteBank(act, name);
                                ui.post(new Runnable() {
                                    public void run() {
                                        refresh();
                                        toast("已删除「" + name + "」");
                                    }
                                });
                            }
                        }, "xiaobai-bank-del").start();
                    }
                }).show();
    }

    // ==================== 在线题库源（OCS）配置 ====================

    /**
     * 新增 / 修改一条在线题库源。语义沿用 OCS AnswererWrapper：
     *   URL 与参数模板里可以用 ${title} ${type} ${options} 三个占位符；
     *   GET 时参数模板按查询串拼到 URL 后面，POST 时按请求体发；
     *   响应按 answerPath（如 data.answer）取答案，留空则自动尝试 data.answer / answer / result / data。
     *
     * @param existing null = 新增，非 null = 修改
     */
    private void showOcsDialog(final BankSource existing) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(8));

        final EditText etName = addField(box, "名称（唯一，列表里用它区分）",
                existing == null ? "" : existing.name, true);
        final EditText etUrl = addField(box, "URL（可用 ${title} ${type} ${options}）",
                existing == null ? "" : existing.url, true);
        final EditText etMethod = addField(box, "方法（GET 或 POST）",
                existing == null ? "GET" : existing.method, true);
        final EditText etHeaders = addField(box, "头部（每行一个 Key: Value，可留空）",
                existing == null ? "" : existing.headers, false);
        final EditText etBody = addField(box,
                "参数模板（GET 查询串 q=${title}&t=${type}；POST 请求体，可留空）",
                existing == null ? "" : existing.body, false);
        etBody.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        final EditText etPath = addField(box, "答案路径（如 data.answer；留空自动找）",
                existing == null ? "" : existing.answerPath, true);
        final EditText etCt = addField(box, "响应类型（json / form / text）",
                existing == null ? "json" : existing.contentType, true);

        final android.widget.CheckBox cb = new android.widget.CheckBox(act);
        cb.setText("启用（勾上参与答题）");
        cb.setChecked(existing == null || existing.enabled);
        box.addView(cb);

        android.widget.ScrollView sv = new android.widget.ScrollView(act);
        sv.addView(box);

        new AlertDialog.Builder(act)
                .setTitle(existing == null ? "新增在线题库" : "修改在线题库")
                .setView(sv)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        BankSource src = new BankSource();
                        src.type = BankSource.TYPE_OCS;
                        src.name = text(etName).trim();
                        src.url = text(etUrl).trim();
                        src.method = text(etMethod).trim();
                        src.headers = text(etHeaders);
                        src.body = text(etBody);
                        src.answerPath = text(etPath);
                        src.contentType = text(etCt);
                        src.enabled = cb.isChecked();
                        src.normalize();
                        if (src.name.isEmpty()) {
                            toast("名称不能为空");
                            return;
                        }
                        if (src.url.isEmpty()) {
                            toast("URL 不能为空");
                            return;
                        }
                        saveOcs(src);
                    }
                }).show();
    }

    private void saveOcs(final BankSource src) {
        new Thread(new Runnable() {
            public void run() {
                BankSources.addOcs(act, src);
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        toast("已保存在线题库「" + src.name + "」");
                    }
                });
            }
        }, "xiaobai-ocs-save").start();
    }

    private void confirmClearAll() {
        new AlertDialog.Builder(act)
                .setTitle("清空全部题库")
                .setMessage("把本机所有题库文件都删掉？此操作不可撤销。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清空", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        new Thread(new Runnable() {
                            public void run() {
                                BankStore.clearAll(act);
                                ui.post(new Runnable() {
                                    public void run() {
                                        refresh();
                                        toast("已清空全部题库");
                                    }
                                });
                            }
                        }, "xiaobai-bank-clear").start();
                    }
                }).show();
    }

    // ==================== 导入文件 ====================

    private void pickFiles() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            act.startActivityForResult(i, REQ_PICK_FILES);
        } catch (Throwable t) {
            toast("这台设备没有可用的文件选择器");
        }
    }

    /** MainActivity 转发 startActivityForResult 的结果。 */
    void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_PICK_FILES || data == null) {
            return;
        }
        final List<Uri> uris = new ArrayList<Uri>();
        try {
            android.content.ClipData clip = data.getClipData();
            if (clip != null && clip.getItemCount() > 0) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    uris.add(clip.getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            String path = data.getDataString();
            if (uris.isEmpty() && path != null) {
                uris.add(Uri.parse(path));
            }
        } catch (Throwable t) {
            toast("读取所选文件失败");
            return;
        }
        if (uris.isEmpty()) {
            return;
        }
        chooseDestination(uris);
    }

    /** 选文件后：每个文件各建一个库 / 合并进已有库 / 合并进新库。 */
    private void chooseDestination(final List<Uri> uris) {
        final String[] items = {"每个文件各自建一个库", "合并进已有的库…", "合并进一个新库…"};
        new AlertDialog.Builder(act)
                .setTitle("导入 " + uris.size() + " 个文件")
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            importEachAsOwnBank(uris);
                        } else if (which == 1) {
                            chooseExistingBank(uris);
                        } else {
                            askBankName(uris, "固定题库");
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void importEachAsOwnBank(final List<Uri> uris) {
        doImport(uris, false, null, true);
    }

    private void chooseExistingBank(final List<Uri> uris) {
        final List<BankStore.BankMeta> metas = BankStore.listBanks(act);
        final String[] names = new String[metas.size() + 1];
        for (int i = 0; i < metas.size(); i++) {
            names[i] = metas.get(i).name + "（" + metas.get(i).count + " 条）";
        }
        names[metas.size()] = "＋ 新建库…";
        new AlertDialog.Builder(act)
                .setTitle("合并进哪个库")
                .setItems(names, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which >= metas.size()) {
                            askBankName(uris, null);
                        } else {
                            doImport(uris, true, metas.get(which).name, false);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askBankName(final List<Uri> uris, final String preset) {
        final EditText et = new EditText(act);
        et.setText(preset == null ? displayName(uris.get(0)) : preset);
        et.setHint("题库名称（文件名会用它）");
        et.setSingleLine(true);
        new AlertDialog.Builder(act)
                .setTitle("新题库名称")
                .setView(et)
                .setNegativeButton("取消", null)
                .setPositiveButton("导入", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        String name = et.getText() == null ? "" : et.getText().toString().trim();
                        if (name.isEmpty()) {
                            toast("名字不能为空");
                            return;
                        }
                        doImport(uris, true, name, false);
                    }
                }).show();
    }

    /**
     * @param merge       true = 合并（去重），false = 覆盖
     * @param fixedName   非空 = 全部合并进这一个库
     * @param perFile     true = 每个文件各自建库（库名 = 文件名去掉扩展名）
     */
    private void doImport(final List<Uri> uris, final boolean merge, final String fixedName,
                          final boolean perFile) {
        toast("开始导入…");
        new Thread(new Runnable() {
            public void run() {
                final StringBuilder msg = new StringBuilder();
                int totalAdded = 0;
                int failed = 0;
                for (int i = 0; i < uris.size(); i++) {
                    Uri uri = uris.get(i);
                    String name = displayName(uri);
                    try {
                        byte[] data = readUri(uri);
                        if (data == null) {
                            throw new IllegalArgumentException("读不出内容");
                        }
                        if (data.length > BankParser.MAX_FILE_BYTES) {
                            throw new IllegalArgumentException("超过 32MB 上限（" + (data.length / 1048576)
                                    + "MB）");
                        }
                        List<BankQuestion> qs = BankParser.parse(name, data);
                        if (qs.isEmpty()) {
                            throw new IllegalArgumentException("没解析出题目（检查表头 / 分隔符）");
                        }
                        String bankName = fixedName != null ? fixedName
                                : (perFile ? stripExt(name) : fixedName);
                        if (bankName == null || bankName.trim().isEmpty()) {
                            bankName = stripExt(name);
                        }
                        for (int k = 0; k < qs.size(); k++) {
                            BankQuestion q = qs.get(k);
                            if (q.source == null || q.source.isEmpty()) {
                                q.source = name;
                            }
                        }
                        int added = BankStore.upsert(act, bankName, qs, merge);
                        totalAdded += added;
                        msg.append(name).append(" → 「").append(bankName).append("」+")
                                .append(added).append(" 条（解析 ").append(qs.size())
                                .append("，去重后新增）\n");
                    } catch (Throwable t) {
                        failed++;
                        msg.append(name).append(" × ").append(brief(t)).append('\n');
                    }
                }
                final int fAdded = totalAdded;
                final int fFailed = failed;
                final String detail = msg.toString();
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        new AlertDialog.Builder(act)
                                .setTitle("导入完成：新增 " + fAdded + " 条"
                                        + (fFailed > 0 ? "，" + fFailed + " 个文件失败" : ""))
                                .setMessage(detail)
                                .setPositiveButton("好", null)
                                .show();
                    }
                });
            }
        }, "xiaobai-bank-import").start();
    }

    // ==================== 新建一条 ====================

    private void showNewQuestionDialog() {
        final List<BankStore.BankMeta> metas = BankStore.listBanks(act);
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(8), dp(18), dp(8));

        final EditText etBank = addField(box, "题库（不存在会自动新建）",
                metas.isEmpty() ? "手动添加" : metas.get(0).name, false);
        final EditText etStem = addField(box, "题干", "", true);
        final EditText etOptions = addField(box, "选项（每行一个，可带 A. 前缀；没有选项就留空）", "", true);
        etOptions.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        final EditText etAnswer = addField(box, "答案（单选/多选写字母如 A 或 ABD；判断写 对/错；填空直接写答案）",
                "", false);
        final EditText etType = addField(box, "题型（留空自动判断；single/multi/judge/fill/essay）", "", false);

        new AlertDialog.Builder(act)
                .setTitle("新建一条题目")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        BankQuestion q = new BankQuestion();
                        q.stem = text(etStem);
                        q.answer = text(etAnswer).trim();
                        String optRaw = text(etOptions);
                        if (!optRaw.trim().isEmpty()) {
                            String[] lines = optRaw.split("\\r?\\n");
                            for (int i = 0; i < lines.length; i++) {
                                String line = lines[i].trim();
                                if (!line.isEmpty()) {
                                    q.options.add(line);
                                }
                            }
                        }
                        q.type = BankText.inferType(text(etType), q.options, q.answer);
                        q.source = "手动添加";
                        if (!q.valid()) {
                            toast("题干不能为空");
                            return;
                        }
                        if (q.answer.isEmpty()) {
                            toast("答案不能为空");
                            return;
                        }
                        String bankName = text(etBank).trim();
                        if (bankName.isEmpty()) {
                            bankName = "手动添加";
                        }
                        saveOne(bankName, q);
                    }
                }).show();
    }

    private void saveOne(final String bankName, final BankQuestion q) {
        new Thread(new Runnable() {
            public void run() {
                final boolean added;
                final String err;
                try {
                    added = BankStore.addOne(act, bankName, q);
                    err = null;
                } catch (Throwable t) {
                    ui.post(new Runnable() {
                        public void run() {
                            toast("保存失败：" + brief(t));
                        }
                    });
                    return;
                }
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        toast(added ? "已加入「" + bankName + "」" : "同题干的题目已存在，跳过");
                    }
                });
            }
        }, "xiaobai-bank-add").start();
    }

    private EditText addField(LinearLayout box, String label, String value, boolean single) {
        TextView tv = new TextView(act);
        tv.setText(label);
        tv.setTextSize(12);
        tv.setTextColor(act.getColor(R.color.xb_text_secondary));
        tv.setPadding(0, dp(10), 0, 0);
        box.addView(tv);

        EditText et = new EditText(act);
        et.setText(value);
        et.setTextSize(14);
        et.setTextColor(act.getColor(R.color.xb_text_primary));
        et.setBackgroundResource(R.drawable.bg_input);
        et.setPadding(dp(10), dp(8), dp(10), dp(8));
        if (single) {
            et.setSingleLine(true);
        }
        box.addView(et);
        return et;
    }

    /** 回填「答题自动入库」开关状态（主线程调用）。 */
    private void refreshAutoSaveSwitch() {
        if (swAutoSave == null || act == null) {
            return;
        }
        boolean on = BankSources.autoSaveEnabled(act);
        if (swAutoSave.isChecked() == on) {
            return;
        }
        fillingAutoSave = true;
        try {
            swAutoSave.setChecked(on);
        } finally {
            fillingAutoSave = false;
        }
    }

    /** 开关落盘：sources.json 的 autoSave.enabled 改掉 → stamp 变 → 目标进程下一题重拉配置。 */
    private void onAutoSaveToggle(final boolean on) {
        new Thread(new Runnable() {
            public void run() {
                BankSources.setAutoSaveEnabled(act, on);
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        toast(on ? "答题自动入库已开启（答过的题存进『自动收藏』）"
                                : "答题自动入库已关闭");
                    }
                });
            }
        }, "xiaobai-bank-autosave").start();
    }

    // ==================== 后台变更 → 列表刷新 ====================

    /** 后台（广播接收器）写完题库后调用：让活着的题库页立刻重画列表。 */
    static void notifyBankChanged() {
        BankUi u = current;
        if (u != null) {
            u.postRefresh();
        }
    }

    private void postRefresh() {
        if (act == null) {
            return;
        }
        if (act.isFinishing()) {
            current = null;
            return;
        }
        ui.post(new Runnable() {
            public void run() {
                refresh();
            }
        });
    }

    // ==================== 从答题历史生成题库 ====================

    /**
     * 读 filesDir/answer_history.log → 筛 题干 / 答案都非空 → 合并进「答题历史」库（按题干归一化去重）。
     * 历史里没有选项文本，匹配交给 contains / bigram 两级。
     */
    private void generateFromHistory() {
        new Thread(new Runnable() {
            public void run() {
                int added = 0;
                int skipped = 0;
                String error = null;
                try {
                    int[] r = BankAuto.generateFromHistory(act);
                    added = r[0];
                    skipped = r[1];
                } catch (Throwable t) {
                    error = brief(t);
                }
                final int fAdded = added;
                final int fSkipped = skipped;
                final String fError = error;
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        if (fError != null) {
                            toast("生成失败：" + fError);
                            return;
                        }
                        toast(BankAuto.historyResultText(fAdded, fSkipped));
                    }
                });
            }
        }, "xiaobai-bank-history").start();
    }

    // ==================== 目录批量导入 / 导出 ====================

    private File publicDir() {
        return new File(Environment.getExternalStorageDirectory(), PUBLIC_DIR);
    }

    private void importDirectory() {
        final File dir = new File(publicDir(), PUBLIC_BANK_DIR);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        File[] files = dir.listFiles();
        final List<File> targets = new ArrayList<File>();
        if (files != null) {
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                if (f.isFile() && isSupported(f.getName())) {
                    targets.add(f);
                }
            }
        }
        if (targets.isEmpty()) {
            new AlertDialog.Builder(act)
                    .setTitle("批量导入目录是空的")
                    .setMessage("把题库文件（.json / .csv / .tsv / .txt / .xlsx / .docx）放到：\n"
                            + dir.getAbsolutePath()
                            + "\n\n每个文件会各自建一个库（库名 = 文件名）。放好后再点一次「扫描目录导入」。")
                    .setPositiveButton("好", null)
                    .show();
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                int added = 0;
                int failed = 0;
                StringBuilder detail = new StringBuilder();
                for (int i = 0; i < targets.size(); i++) {
                    File f = targets.get(i);
                    try {
                        byte[] data = readFile(f);
                        List<BankQuestion> qs = BankParser.parse(f.getName(), data);
                        if (qs.isEmpty()) {
                            throw new IllegalArgumentException("没解析出题目");
                        }
                        int n = BankStore.upsert(act, stripExt(f.getName()), qs, false);
                        added += n;
                        detail.append(f.getName()).append(" +").append(n).append(" 条\n");
                    } catch (Throwable t) {
                        failed++;
                        detail.append(f.getName()).append(" × ").append(brief(t)).append('\n');
                    }
                }
                final int fAdded = added;
                final int fFailed = failed;
                final String text = detail.toString();
                ui.post(new Runnable() {
                    public void run() {
                        refresh();
                        new AlertDialog.Builder(act)
                                .setTitle("目录导入完成：新增 " + fAdded + " 条"
                                        + (fFailed > 0 ? "，" + fFailed + " 个失败" : ""))
                                .setMessage(text)
                                .setPositiveButton("好", null)
                                .show();
                    }
                });
            }
        }, "xiaobai-bank-dir").start();
    }

    private static boolean isSupported(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return n.endsWith(".json") || n.endsWith(".csv") || n.endsWith(".tsv")
                || n.endsWith(".txt") || n.endsWith(".xlsx") || n.endsWith(".docx");
    }

    private void exportAll() {
        new Thread(new Runnable() {
            public void run() {
                final String path;
                final int bytes;
                try {
                    String json = BankStore.exportAll(act);
                    File dir = publicDir();
                    if (!dir.exists()) {
                        dir.mkdirs();
                    }
                    String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                            .format(new Date(System.currentTimeMillis()));
                    File f = new File(dir, "bank-export-" + stamp + ".json");
                    FileOutputStream out = new FileOutputStream(f);
                    byte[] raw = json.getBytes("UTF-8");
                    out.write(raw);
                    out.flush();
                    out.close();
                    path = f.getAbsolutePath();
                    bytes = raw.length;
                } catch (Throwable t) {
                    ui.post(new Runnable() {
                        public void run() {
                            toast("导出失败：" + brief(t));
                        }
                    });
                    return;
                }
                ui.post(new Runnable() {
                    public void run() {
                        new AlertDialog.Builder(act)
                                .setTitle("已导出 " + bytes + " 字节")
                                .setMessage(path)
                                .setPositiveButton("好", null)
                                .show();
                    }
                });
            }
        }, "xiaobai-bank-export").start();
    }

    // ==================== 权限 / 工具 ====================

    private void runWithStorage(Runnable task) {
        if (Build.VERSION.SDK_INT < 23 || hasStoragePermission()) {
            task.run();
            return;
        }
        pendingAfterPermission = task;
        try {
            act.requestPermissions(new String[]{
                    "android.permission.READ_EXTERNAL_STORAGE",
                    "android.permission.WRITE_EXTERNAL_STORAGE"
            }, REQ_STORAGE_PERM);
        } catch (Throwable t) {
            toast("没有存储权限，先用「导入文件」选文件吧");
        }
    }

    void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_STORAGE_PERM) {
            return;
        }
        boolean granted = grantResults != null && grantResults.length > 0
                && grantResults[0] == 0;
        if (granted && pendingAfterPermission != null) {
            Runnable r = pendingAfterPermission;
            pendingAfterPermission = null;
            r.run();
        } else if (!granted) {
            toast("没给存储权限：目录导入 / 导出用不了，「导入文件」仍然可用");
        }
    }

    private boolean hasStoragePermission() {
        try {
            return act.checkSelfPermission("android.permission.WRITE_EXTERNAL_STORAGE")
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return true;
        }
    }

    private String displayName(Uri uri) {
        Cursor c = null;
        try {
            c = act.getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    String n = c.getString(i);
                    if (n != null && !n.trim().isEmpty()) {
                        return n;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        String last = uri == null ? null : uri.getLastPathSegment();
        return last == null || last.trim().isEmpty() ? "题库.txt" : last;
    }

    private byte[] readUri(Uri uri) throws Exception {
        InputStream in = act.getContentResolver().openInputStream(uri);
        if (in == null) {
            return null;
        }
        try {
            return readAll(in);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private byte[] readFile(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            return readAll(in);
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        long total = 0L;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            total += n;
            if (total > BankParser.MAX_FILE_BYTES + 1024L) {
                throw new IllegalArgumentException("文件超过 32MB 上限");
            }
        }
        return bos.toByteArray();
    }

    private static String stripExt(String name) {
        String n = name == null ? "" : name.trim();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    private static String text(EditText et) {
        return et == null || et.getText() == null ? "" : et.getText().toString();
    }

    private static String brief(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) {
            m = t.getClass().getSimpleName();
        }
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    private int dp(int v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        try {
            Toast.makeText(act, s, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
