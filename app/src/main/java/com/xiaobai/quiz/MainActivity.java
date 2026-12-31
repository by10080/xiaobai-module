package com.xiaobai.quiz;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 职责：模块配置面板（XML 布局 + 玻璃感卡片风格）。
 *   - 两个页面：总览页（pageOverview）/ 配置页（pageConfig），底部胶囊导航切换显隐
 *   - 配置页分组：主线路（apiUrl / apiKey / model）、备用线路、DeepSeek Key、系统提示词、
 *                 目标包名、连续间隔 ms、超时秒、responsePath、三个开关（autoNext / 悬浮岛 / 截图视觉）
 *   - 按钮：保存 / 测试连接 / 查看历史
 *   - 保存 = 写 SharedPreferences → 生成随机 token 并镜像进系统设置 → 整份配置 Base64 写进 Settings.Global
 *   - 测试连接 = 对「已填满」的线路各发一次连通性测试，成功就把该线路的字段指纹写进 signature
 *             （AutoAnswer 端只认「填满 + 指纹一致」的线路，避免 key 写错还一直拿它试）
 *   - 总览页的数据全部实时取：Build / Config / RootShell / PackageManager，没有写死的假状态
 */
public class MainActivity extends Activity {

    private static final String TEST_PROMPT = "这是一次连通性测试，请只回复：OK";
    /** 与 app/build.gradle 的 versionName / AndroidManifest 的 versionName 保持一致（手工打包无 BuildConfig）。 */
    public static final String VERSION_NAME = "1.9";
    /** 适配对象：学习通。 */
    private static final String TARGET_PKG = "com.chaoxing.mobile";
    /** Root 检测是同步 su，节流 10 秒，避免每次 onResume 都起子进程。 */
    private static final long ROOT_RECHECK_MS = 10000L;

    // ---------- 配置页控件 ----------
    private EditText etApiUrl;
    private EditText etApiKey;
    private EditText etModel;
    private EditText etBackupUrl;
    private EditText etBackupKey;
    private EditText etBackupModel;
    private EditText etDeepseekKey;
    private EditText etPrompt;
    private EditText etTarget;
    private EditText etInterval;
    private EditText etTimeout;
    private EditText etResponsePath;
    private CheckBox cbAutoNext;
    private CheckBox cbIsland;
    private CheckBox cbVision;
    private TextView tvStatus;
    private TextView tvTestResult;
    private Button btnSave;
    private Button btnTest;
    private Button btnHistory;

    // ---------- 总览页控件 ----------
    private TextView tvDevice;
    private TextView tvActivationTitle;
    private TextView tvActivationInfo;
    private FrameLayout badgeActivation;
    private TextView tvVersionName;
    private TextView tvVersionApi;
    private TextView tvRootState;
    private TextView tvApiState;
    private TextView tvTargetVersion;
    private TextView btnHelp;
    private LinearLayout cardFeedback;

    // ---------- 骨架 / 导航 ----------
    private ScrollView scroll;
    private LinearLayout pageOverview;
    private LinearLayout pageConfig;
    private LinearLayout pageBank;
    private LinearLayout pageLog;
    private LinearLayout navBar;
    private LinearLayout tabOverview;
    private LinearLayout tabConfig;
    private LinearLayout tabBank;
    private LinearLayout tabLog;
    private ImageView icNavOverview;
    private ImageView icNavConfig;
    private ImageView icNavBank;
    private ImageView icNavLog;
    private TextView tvNavOverview;
    private TextView tvNavConfig;
    private TextView tvNavBank;
    private TextView tvNavLog;

    /** 题库页的全部交互（列表 / 导入 / 新建 / 导出 / 清空）。 */
    private BankUi bankUi;

    /** 日志页（答题日志列表：时间 / 题型 / 题干 / 答案 / 来源 + 清空日志）。 */
    private LogUi logUi;

    private long lastRootCheckMs;
    /** fillForm 里 setChecked 会触发 cbIsland 的监听器，置位期间不当作「用户切换」。 */
    private boolean fillingForm;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applySystemBars();
        bindViews();
        wireListeners();
        fillForm(Config.load(this));
        selectTab(0);
        refreshStatus();
        bankUi = new BankUi(this);
        bankUi.attach();
        logUi = new LogUi(this);
        logUi.attach();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
        if (bankUi != null) {
            bankUi.refresh();
        }
        // 回前台时刷新日志页（在学习通里答完题切回来就能看到新记录）
        if (logUi != null && pageLog != null && pageLog.getVisibility() == View.VISIBLE) {
            logUi.refresh();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (bankUi != null) {
            bankUi.onActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (bankUi != null) {
            bankUi.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
    }

    // ---------- 绑定 ----------

    private void applySystemBars() {
        try {
            Window w = getWindow();
            w.setStatusBarColor(getColor(R.color.xb_gradient_top));
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        } catch (Throwable ignored) {
        }
    }

    private void bindViews() {
        scroll = (ScrollView) findViewById(R.id.scroll);
        pageOverview = (LinearLayout) findViewById(R.id.pageOverview);
        pageConfig = (LinearLayout) findViewById(R.id.pageConfig);
        pageBank = (LinearLayout) findViewById(R.id.pageBank);
        pageLog = (LinearLayout) findViewById(R.id.pageLog);
        navBar = (LinearLayout) findViewById(R.id.navBar);
        tabOverview = (LinearLayout) findViewById(R.id.tabOverview);
        tabConfig = (LinearLayout) findViewById(R.id.tabConfig);
        tabBank = (LinearLayout) findViewById(R.id.tabBank);
        tabLog = (LinearLayout) findViewById(R.id.tabLog);
        icNavOverview = (ImageView) findViewById(R.id.icNavOverview);
        icNavConfig = (ImageView) findViewById(R.id.icNavConfig);
        icNavBank = (ImageView) findViewById(R.id.icNavBank);
        icNavLog = (ImageView) findViewById(R.id.icNavLog);
        tvNavOverview = (TextView) findViewById(R.id.tvNavOverview);
        tvNavConfig = (TextView) findViewById(R.id.tvNavConfig);
        tvNavBank = (TextView) findViewById(R.id.tvNavBank);
        tvNavLog = (TextView) findViewById(R.id.tvNavLog);

        tvDevice = (TextView) findViewById(R.id.tvDevice);
        tvActivationTitle = (TextView) findViewById(R.id.tvActivationTitle);
        tvActivationInfo = (TextView) findViewById(R.id.tvActivationInfo);
        badgeActivation = (FrameLayout) findViewById(R.id.badgeActivation);
        tvVersionName = (TextView) findViewById(R.id.tvVersionName);
        tvVersionApi = (TextView) findViewById(R.id.tvVersionApi);
        tvRootState = (TextView) findViewById(R.id.tvRootState);
        tvApiState = (TextView) findViewById(R.id.tvApiState);
        tvTargetVersion = (TextView) findViewById(R.id.tvTargetVersion);
        btnHelp = (TextView) findViewById(R.id.btnHelp);
        cardFeedback = (LinearLayout) findViewById(R.id.cardFeedback);

        etApiUrl = (EditText) findViewById(R.id.etApiUrl);
        etApiKey = (EditText) findViewById(R.id.etApiKey);
        etModel = (EditText) findViewById(R.id.etModel);
        etBackupUrl = (EditText) findViewById(R.id.etBackupUrl);
        etBackupKey = (EditText) findViewById(R.id.etBackupKey);
        etBackupModel = (EditText) findViewById(R.id.etBackupModel);
        etDeepseekKey = (EditText) findViewById(R.id.etDeepseekKey);
        etPrompt = (EditText) findViewById(R.id.etPrompt);
        etTarget = (EditText) findViewById(R.id.etTarget);
        etInterval = (EditText) findViewById(R.id.etInterval);
        etTimeout = (EditText) findViewById(R.id.etTimeout);
        etResponsePath = (EditText) findViewById(R.id.etResponsePath);
        cbAutoNext = (CheckBox) findViewById(R.id.cbAutoNext);
        cbIsland = (CheckBox) findViewById(R.id.cbIsland);
        cbVision = (CheckBox) findViewById(R.id.cbVision);
        tvTestResult = (TextView) findViewById(R.id.tvTestResult);
        tvStatus = (TextView) findViewById(R.id.tvStatus);
        btnSave = (Button) findViewById(R.id.btnSave);
        btnTest = (Button) findViewById(R.id.btnTest);
        btnHistory = (Button) findViewById(R.id.btnHistory);
    }

    private void wireListeners() {
        tabOverview.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                selectTab(0);
            }
        });
        tabConfig.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                selectTab(1);
            }
        });
        tabBank.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                selectTab(2);
            }
        });
        tabLog.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                selectTab(3);
            }
        });
        btnHelp.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showHelpDialog();
            }
        });
        cardFeedback.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showFeedbackDialog();
            }
        });
        btnSave.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                saveFromUi();
            }
        });
        btnTest.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                testConnection();
            }
        });
        // 悬浮岛开关：勾掉/勾上立刻保存 + 立刻写镜像，无需再按「保存」
        cbIsland.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (fillingForm) {
                    return;
                }
                onIslandToggled(isChecked);
            }
        });
        btnHistory.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, HistoryActivity.class));
            }
        });
    }

    // ---------- 页面切换 ----------

    /** 底部导航：0 总览 / 1 配置 / 2 题库 / 3 日志（答题日志列表）。 */
    private void selectTab(int index) {
        boolean overview = index == 0;
        boolean config = index == 1;
        boolean bank = index == 2;
        boolean log = index == 3;
        pageOverview.setVisibility(overview ? View.VISIBLE : View.GONE);
        pageConfig.setVisibility(config ? View.VISIBLE : View.GONE);
        pageBank.setVisibility(bank ? View.VISIBLE : View.GONE);
        pageLog.setVisibility(log ? View.VISIBLE : View.GONE);
        styleTab(tabOverview, icNavOverview, tvNavOverview, overview);
        styleTab(tabConfig, icNavConfig, tvNavConfig, config);
        styleTab(tabBank, icNavBank, tvNavBank, bank);
        styleTab(tabLog, icNavLog, tvNavLog, log);
        if (bank && bankUi != null) {
            bankUi.refresh();
        }
        if (log && logUi != null) {
            logUi.refresh();
        }
        scroll.post(new Runnable() {
            public void run() {
                scroll.scrollTo(0, 0);
            }
        });
    }

    private void styleTab(LinearLayout tab, ImageView icon, TextView label, boolean selected) {
        int color = getColor(selected ? R.color.xb_nav_active : R.color.xb_nav_inactive);
        label.setTextColor(color);
        icon.setColorFilter(color);
        if (selected) {
            tab.setBackgroundResource(R.drawable.bg_nav_item_selected);
        } else {
            tab.setBackground(null);
        }
        label.setTypeface(null, selected
                ? android.graphics.Typeface.BOLD
                : android.graphics.Typeface.NORMAL);
    }

    // ---------- 总览页数据（全部实时取） ----------

    private void refreshDashboard() {
        tvVersionName.setText("v" + VERSION_NAME);
        tvVersionApi.setText("Android API " + Build.VERSION.SDK_INT);
        tvDevice.setText(deviceLine());

        Config c = Config.load(this);
        boolean apiReady = c.isPrimaryComplete() || c.isBackupComplete() || c.isDeepseekComplete();
        tvApiState.setText(apiReady ? R.string.xb_state_configured : R.string.xb_state_unconfigured);
        tvApiState.setTextColor(getColor(apiReady ? R.color.xb_green_text : R.color.xb_nav_inactive));

        refreshActivation();
        refreshTargetApp();
        refreshRootState();
    }

    /** Build.MANUFACTURER + Build.MODEL（型号里已带厂商名就不重复拼）· Android xx (API xx) */
    private String deviceLine() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String dev;
        if (maker.length() == 0 || model.toLowerCase(Locale.US).startsWith(maker.toLowerCase(Locale.US))) {
            dev = model;
        } else if (model.length() == 0) {
            dev = maker;
        } else {
            dev = maker + " " + model;
        }
        String rel = Build.VERSION.RELEASE == null ? "?" : Build.VERSION.RELEASE;
        return dev + " · Android " + rel + " (API " + Build.VERSION.SDK_INT + ")";
    }

    /** 激活状态只看真实来源：Config.activatedAt（hookActiveAt）与 hookActive 标记，没值就是等待激活。 */
    private void refreshActivation() {
        long at = Config.activatedAt(this);
        boolean active = at > 0L || Config.isActivated(this);
        if (active) {
            tvActivationTitle.setText(R.string.xb_activation_ok_title);
            String base = getString(R.string.xb_activation_ok_sub);
            if (at > 0L) {
                base = base + " · " + new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(at));
            }
            tvActivationInfo.setText(base);
            badgeActivation.setBackgroundResource(R.drawable.bg_circle_green);
        } else {
            tvActivationTitle.setText(R.string.xb_activation_pending_title);
            tvActivationInfo.setText(R.string.xb_activation_pending_sub);
            badgeActivation.setBackgroundResource(R.drawable.bg_circle_gray);
        }
    }

    /** 适配版本：PackageManager 取学习通的 versionName + versionCode。 */
    @SuppressWarnings("deprecation")
    private void refreshTargetApp() {
        String text;
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(TARGET_PKG, 0);
            long vc;
            if (Build.VERSION.SDK_INT >= 28) {
                vc = pi.getLongVersionCode();
            } else {
                vc = pi.versionCode;
            }
            String vn = pi.versionName == null || pi.versionName.length() == 0 ? "?" : pi.versionName;
            text = "v" + vn + " · " + vc;
        } catch (Throwable t) {
            text = getString(R.string.xb_target_missing);
        }
        tvTargetVersion.setText(text);
    }

    /** Root 状态：后台线程跑 su 执行 id，看输出里有没有 uid=0。 */
    private void refreshRootState() {
        long now = System.currentTimeMillis();
        if (lastRootCheckMs > 0L && now - lastRootCheckMs < ROOT_RECHECK_MS) {
            return;
        }
        lastRootCheckMs = now;
        tvRootState.setText(R.string.xb_state_checking);
        tvRootState.setTextColor(getColor(R.color.xb_nav_inactive));
        new Thread(new Runnable() {
            public void run() {
                boolean granted = false;
                try {
                    RootShell.Result r = RootShell.run("id");
                    granted = r != null && r.ok && r.output.contains("uid=0");
                } catch (Throwable ignored) {
                }
                final boolean ok = granted;
                ui.post(new Runnable() {
                    public void run() {
                        tvRootState.setText(ok ? R.string.xb_state_granted : R.string.xb_state_denied);
                        tvRootState.setTextColor(getColor(ok ? R.color.xb_green_text : R.color.xb_nav_inactive));
                    }
                });
            }
        }, "xiaobai-root-check").start();
    }

    // ---------- 弹窗 ----------

    private void showHelpDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.xb_dialog_help_title)
                .setItems(R.array.xb_help_items, null)
                .setPositiveButton(R.string.xb_dialog_ok, null)
                .show();
    }

    private void showFeedbackDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.xb_dialog_feedback_title)
                .setMessage(R.string.xb_dialog_feedback_body)
                .setPositiveButton(R.string.xb_dialog_ok, null)
                .show();
    }

    // ---------- 表单填充 ----------

    private void fillForm(Config c) {
        fillingForm = true;
        etApiUrl.setText(nz(c.apiUrl));
        etApiKey.setText(nz(c.apiKey));
        etModel.setText(nz(c.model));
        etBackupUrl.setText(nz(c.backupApiUrl));
        etBackupKey.setText(nz(c.backupApiKey));
        etBackupModel.setText(nz(c.backupModel));
        etDeepseekKey.setText(nz(c.deepseekKey));
        etPrompt.setText(nz(c.systemPrompt));
        etTarget.setText(nz(c.targetPackage));
        etInterval.setText(String.valueOf(c.continuousIntervalMs));
        etTimeout.setText(String.valueOf(c.timeoutSec));
        etResponsePath.setText(nz(c.responsePath));
        cbAutoNext.setChecked(c.autoNext);
        cbIsland.setChecked(c.showIsland);
        cbVision.setChecked(c.visionEnabled);
        fillingForm = false;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s == null ? "" : s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ---------- 读写 ----------

    private Config readUi() {
        Config c = new Config();
        c.apiUrl = text(etApiUrl);
        c.apiKey = text(etApiKey);
        c.model = text(etModel);
        c.backupApiUrl = text(etBackupUrl);
        c.backupApiKey = text(etBackupKey);
        c.backupModel = text(etBackupModel);
        c.deepseekKey = text(etDeepseekKey);
        c.systemPrompt = text(etPrompt).isEmpty() ? Config.DEFAULT_PROMPT : text(etPrompt);
        c.targetPackage = text(etTarget).isEmpty() ? Config.DEFAULT_TARGET : text(etTarget);
        c.continuousIntervalMs = Math.max(Config.MIN_CONTINUOUS_INTERVAL_MS, parseInt(text(etInterval), 2200));
        c.timeoutSec = Math.max(5, Math.min(120, parseInt(text(etTimeout), 60)));
        c.responsePath = text(etResponsePath).isEmpty() ? Config.DEFAULT_RESPONSE_PATH : text(etResponsePath);
        c.autoNext = cbAutoNext.isChecked();
        c.showIsland = cbIsland.isChecked();
        c.visionEnabled = cbVision.isChecked();
        // 保留既有签名：字段改了以后指纹会变，签名自然失效 → 必须重新测试连接
        Config old = Config.load(this);
        c.answerSamples = old.answerSamples;   // 采样次数没有界面项，保留既有值（默认 1）
        c.primarySignature = old.primarySignature;
        c.backupSignature = old.backupSignature;
        c.deepseekSignature = old.deepseekSignature;
        return c;
    }

    private static String text(EditText e) {
        return e == null || e.getText() == null ? "" : e.getText().toString().trim();
    }

    private void saveFromUi() {
        final Config c = readUi();
        c.save(this);
        ConfigBridge.token(this);
        refreshStatus();
        tvTestResult.setText("已保存，正在把配置镜像写进系统设置…");
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
        // su / settings 可能很慢：排进镜像队列的后台线程，串行执行 → 顺序固定为
        //   c.save 排队的镜像写 → publishToken → 再写一次镜像（保证目标进程读到的是这一份）
        final android.content.Context app = getApplicationContext();
        ConfigMirror.runSerial(new Runnable() {
            public void run() {
                final boolean tokenOk = ConfigBridge.publishToken(app);
                final boolean mirrorOk = ConfigMirror.writeSync(app, c);
                ui.post(new Runnable() {
                    public void run() {
                        refreshStatus();
                        tvTestResult.setText("已保存。配置镜像："
                                + (mirrorOk ? "已写入系统设置（目标进程可用）" : "未写入系统设置（无 root / su 被拒）—— 两侧改用 FIXED_TOKEN 走 Service / 广播通道")
                                + "\nToken：" + (tokenOk ? "已发布" : "未发布（用 FIXED_TOKEN）")
                                + "\n已启用线路：" + ApiClient.describeRoutes(c));
                    }
                });
            }
        });
    }

    /**
     * 「显示灵动岛」开关：勾选/取消后立刻保存并写镜像，不需要再按「保存」。
     * 目标进程有看门狗（AutoAnswer.ISLAND_WATCH_MS = 1500ms）读镜像，所以关掉后正在显示的岛 ≤1.5s 内消失，
     * 不需要重启学习通、不需要重进页面。
     */
    private void onIslandToggled(final boolean on) {
        final Config c = readUi();
        c.save(this);
        ConfigBridge.token(this);
        refreshStatus();
        final String state = on ? "已开启" : "已关闭";
        tvTestResult.setText("灵动岛" + state + "，正在同步到学习通…");
        Toast.makeText(this, "灵动岛" + state, Toast.LENGTH_SHORT).show();
        final android.content.Context app = getApplicationContext();
        ConfigMirror.runSerial(new Runnable() {
            public void run() {
                final boolean tokenOk = ConfigBridge.publishToken(app);
                final boolean mirrorOk = ConfigMirror.writeSync(app, c);
                ui.post(new Runnable() {
                    public void run() {
                        refreshStatus();
                        tvTestResult.setText("灵动岛" + state + "，立即生效（学习通里 ≤1.5 秒自动同步）"
                                + "\n配置镜像：" + (mirrorOk ? "已写入系统设置" : "未写入系统设置（改用 Service / 广播通道）")
                                + "\nToken：" + (tokenOk ? "已发布" : "未发布（用 FIXED_TOKEN）"));
                    }
                });
            }
        });
    }

    private void testConnection() {
        final Config c = readUi();
        if (!c.isPrimaryFieldsFilled() && !c.isBackupFieldsFilled() && !c.isDeepseekFieldsFilled()) {
            tvTestResult.setText("三组都没填，先填一组（地址 + Key + 模型）再测试");
            return;
        }
        tvTestResult.setText("正在测试…");
        new Thread(new Runnable() {
            public void run() {
                final StringBuilder sb = new StringBuilder();
                if (c.isPrimaryFieldsFilled()) {
                    ApiClient.Result r = ApiClient.ask(c, TEST_PROMPT);
                    if (r.ok) {
                        c.markVerified("primary");
                        sb.append("主线路 ✓ ").append(ApiClient.abbreviate(r.answer, 40));
                    } else {
                        sb.append("主线路 ✗ ").append(r.error);
                    }
                    sb.append('\n');
                }
                if (c.isBackupFieldsFilled()) {
                    ApiClient.Result r = ApiClient.ask(c.forBackup(), TEST_PROMPT);
                    if (r.ok) {
                        c.markVerified("backup");
                        sb.append("备用线路 ✓ ").append(ApiClient.abbreviate(r.answer, 40));
                    } else {
                        sb.append("备用线路 ✗ ").append(r.error);
                    }
                    sb.append('\n');
                }
                if (c.isDeepseekFieldsFilled()) {
                    ApiClient.Result r = ApiClient.ask(c.forDeepseek(), TEST_PROMPT);
                    if (r.ok) {
                        c.markVerified("deepseek");
                        sb.append("DeepSeek ✓ ").append(ApiClient.abbreviate(r.answer, 40));
                    } else {
                        sb.append("DeepSeek ✗ ").append(r.error);
                    }
                    sb.append('\n');
                }
                final String msg = sb.toString().trim();
                ui.post(new Runnable() {
                    public void run() {
                        // 测试通过的线路写回配置（signature 落盘），AutoAnswer 端才会认它
                        c.save(MainActivity.this);
                        tvTestResult.setText(msg + "\n已启用线路：" + ApiClient.describeRoutes(c));
                        refreshStatus();
                        ui.post(new Runnable() {
                            public void run() {
                                // 拿 token 才能走 Service / Broadcast 握手，放后台避免 su 卡 UI
                                new Thread(new Runnable() {
                                    public void run() {
                                        configSync();
                                    }
                                }, "xiaobai-token").start();
                            }
                        });
                    }
                });
            }
        }, "xiaobai-test").start();
    }

    private void configSync() {
        ConfigBridge.token(this);
        ConfigBridge.publishToken(this);
    }

    // ---------- 状态文字 ----------

    private void refreshStatus() {
        Config c = Config.load(this);
        StringBuilder sb = new StringBuilder();
        boolean active = Config.isActivated(this);
        sb.append("模块状态：").append(active ? "已在学习通中生效 ✓" : "尚未检测到学习通里的 hook 上报");
        if (active) {
            long at = Config.activatedAt(this);
            sb.append("（").append(fmt(at)).append("）");
        }
        sb.append('\n');
        sb.append("当前线路：").append(ApiClient.describeRoutes(c)).append('\n');
        sb.append("目标包名：").append(c.targetPackage).append('\n');
        sb.append("连续间隔：").append(c.continuousIntervalMs).append(" ms，超时：").append(c.timeoutSec).append(" s\n");
        sb.append("自动下一题：").append(c.autoNext ? "开" : "关")
                .append("，悬浮岛：").append(c.showIsland ? "开" : "关")
                .append("，视觉截图：").append(c.visionEnabled ? "开" : "关").append('\n');
        sb.append("触发：音量+ 单题，音量- 连续模式开关（在学习通内按）\n");
        sb.append("配置文件：").append(getFilesDir().getAbsolutePath()).append("/xiaobai.log");
        tvStatus.setText(sb.toString());
        refreshDashboard();
    }

    private static String fmt(long ts) {
        if (ts <= 0) {
            return "-";
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ts));
    }
}
