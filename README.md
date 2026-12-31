# 小白 · 学习通答题 Xposed 模块（公开版）

> 源码公开，供查看与自用；请自行准备模型 API 与签名证书。
> 本仓库**不含** keystore、构建产物、构建缓存。

包名 `com.xiaobai.quiz`，注入目标 `com.chaoxing.mobile`（学习通）。
纯 Java（无 Kotlin、无 Compose、无第三方网络库，HTTP 用 `HttpURLConnection`），Xposed API 82。

功能一句话：在学习通里**按音量+** → 抓当前页题目 → 问模型（三条线路互备）→ 自动点选/填空；
**按音量-** 开/关连续答题；连续模式下答完整页可自动点「下一题」。全程只有悬浮岛一个 UI，不用无障碍、不用悬浮窗权限。

---

## 1. 目录结构

```
小白/
├─ README.md
├─ settings.gradle / build.gradle / gradle.properties
├─ scripts/lint.py                      ← 无 SDK 时的自检脚本
├─ app/
│  ├─ build.gradle                      ← compileSdk 30 / minSdk 26 / targetSdk 28
│  ├─ proguard-rules.pro
│  └─ src/main/
│     ├─ AndroidManifest.xml            ← xposedmodule / xposedminversion=82 / xposedscope
│     ├─ assets/
│     │  ├─ xposed_init                 ← 单行 com.xiaobai.quiz.XposedEntry
│     │  └─ js/{extract,click,fill,next,option_point}.js   ← 选择器与 DOM 操作都在这
│     ├─ res/values/{strings,colors,styles}.xml
│     ├─ res/layout/{activity_main,view_overview,view_config,view_bank}.xml
│     ├─ res/mipmap-*/ic_launcher.png
├─ tests/BankSelfTest.java              ← 题库纯 Java 单测（javac + java 直接跑）
│     └─ java/com/xiaobai/quiz/         ← 32 个类，每个类顶部有职责注释
```

---

## 2. 怎么编译

需要：JDK 11+、Android SDK Platform 30 + Build-Tools、Gradle 7.4+（首次会用 AGP 7.4.2 自动下载）。

```bash
cd xiaobai-module
./gradlew assembleRelease          # 产物：app/build/outputs/apk/release/app-release.apk（未签名）
# 想直接装到手机上调试：
./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
```

没有 `gradlew` 脚本时用本机 gradle：

```bash
gradle wrapper --gradle-version 7.4.2   # 生成 gradlew，之后用 ./gradlew
```

⚠️ 依赖里 Xposed API 走 `https://api.xposed.info/`（`de.robv.android.xposed:api:82`，`compileOnly`，不打进 APK）；
`androidx.annotation` 也是 `compileOnly`，代码里没直接引用它，留它是给 IDE 与后续扩展用。

## 2.1 在手机上直接打包（无 Android SDK）

本机（Android + Termux 工具链）**没有** Android SDK / Gradle，也能把这份工程打成可安装 APK。
一键脚本：`scripts/build_apk.sh`（已实测，8.7 秒出包，产物 `dist/xiaobai-1.0.apk`）。

### 需要的四样东西

| 依赖 | 本机位置 / 获取方式 | 说明 |
|---|---|---|
| JDK（javac/java/keytool） | Termux/系统自带（加入 PATH 即可） | OpenJDK 21 实测可用 |
| `aapt2` + `apksigner` | 同上 termux bin 目录 | 资源编译链接 + v2/v3 签名 |
| `android.jar` | `$ANDROID_HOME/platforms/android-35/android.jar`（任意版本的 android.jar 均可） | 编译期 stub，同时给 d8 当 `--lib` |
| Xposed API 82 + r8 | `curl -sSLo api-82.jar https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar`；r8：`https://dl.google.com/dl/android/maven2/com/android/tools/r8/<ver>/r8-<ver>.jar`（） | 只做编译期 classpath 与 class→dex |

脚本用环境变量指定工具路径：

```bash
cd xiaobai-module
ANDROID_JAR=/path/android.jar XPOSED_JAR=/path/api-82.jar R8_JAR=/path/r8.jar \
  bash scripts/build_apk.sh
```

### 脚本干的七步

```bash
aapt2 compile --dir app/src/main/res -o build/res.zip
aapt2 link -I $ANDROID_JAR --manifest app/src/main/AndroidManifest.xml -A app/src/main/assets \
  --java build/gen --min-sdk-26 --target-sdk-version 28 -o build/base.apk build/res.zip
javac -source 8 -target 8 -encoding UTF-8 -cp "$ANDROID_JAR:$XPOSED_JAR" -d build/classes @build/sources.txt
java -cp $R8_JAR com.android.tools.r8.D8 --min-api 26 --lib $ANDROID_JAR --lib $XPOSED_JAR \
  --output build/dex $(find build/classes -name '*.class')
# ⑥ python3 zipfile 把 classes.dex 追加进 base.apk -> build/unsigned.apk
keytool -genkeypair -keystore keystore/xiaobai.jks -storetype PKCS12 -alias xiaobai \
  -keyalg RSA -keysize 2048 -validity 3650 -storepass <你的密码> -keypass <你的密码> -dname "CN=Xiaobai"
apksigner sign --ks keystore/xiaobai.jks --ks-pass pass:<你的密码> --key-pass pass:<你的密码> \
  --out dist/xiaobai-1.0.apk build/unsigned.apk
apksigner verify --verbose dist/xiaobai-1.0.apk
```

### 这条路线的坑（都已在脚本里绕开）

- **`/storage` 是 noexec**：`java -jar /storage/.../r8.jar` 起不来。用 `java -cp r8.jar com.android.tools.r8.D8`，并把 jar 先拷到 `/data/user/0/com.dsh.android/files/home/xb_build/`。
- **缺 `zipalign`**：targetSdk 28 不强制；`apksigner` 走 v2/v3 签名，实测 `verify` 直接通过，不需要对齐。
- **缺 `d8` 二进制**：用 r8 那个 jar 里的 D8 主类，`--min-api 26` 对应 dex 038。
- **r8 在 Maven Central 是 404**：r8 只挂在 Google Maven（`dl.google.com/dl/android/maven2/...`），别去 repo1.maven.org 找。
- **`rm -rf` 全清重建**的意义：`build/gen` 里的 R.java 必须每次重新生成，不然 `aapt2 link` 换 id 后 javac 编出来的 R 常量对不上资源表。
- **keystore 放在 `keystore/xiaobai.jks`（密码 `<你的密码>`，alias `xiaobai`）**，脚本里 `KS` 可覆盖；放在 `build/` 外是因为清 build 目录会把签名密钥一起删掉，下次重签证书变了就不能覆盖安装。
- **manifest 必须带 `android:versionCode` / `versionName`**：否则 `aapt2 dump badging` 里 versionCode 是空的，部分安装器会拒装。已在 `AndroidManifest.xml` 根标签补上 `versionCode="1" versionName="1.0"`。
- **打包完必查三项**：`assets/xposed_init` 内容（必须是 `com.xiaobai.quiz.XposedEntry`）、`assets/js/` 5 份都在、manifest 里 `xposedmodule` / `xposedminversion=82` / `xposedscope=@array/xposed_scope→com.chaoxing.mobile` 三个 meta-data 都在。脚本第 5 步做了成员自检。

## 3. 怎么装（LSPosed）

1. 装 APK（release 包需要自己用 apksigner 签一次，debug 包直接装）。
2. 打开 LSPosed 管理器 →「模块」→ 找到 **小白** → 启用。
3. 「作用域」里**只勾 `com.chaoxing.mobile`**（模块清单里 `xposedscope` 已经写好，一般自动勾上）。
4. 强制停止学习通再打开（或直接重启手机）。
5. 打开小白 App 填好 API（三组任填一组即可）→ 点「测试连接」→ 看到 ✓ → 「保存」。
6. 回学习通，进入题目页，**按音量+**。屏幕右上会出现悬浮岛，显示「识别页面中…」→「已自动选择 A」。

> 触发被 hook 吞掉：音量+ / 音量- 在学习通里只用于答题，不会真的调音量。

---

## 4. 五类改动"改哪里"

### 4.1 改接口（换模型供应商 / 换 Key / 换取值字段）
| 想改什么 | 改哪里 |
|---|---|
| 接口地址 / Key / 模型 | App 面板「主线路」三格，或直接改 `Config` 的默认值（`apiUrl/apiKey/model` 字段）；保存进 SharedPreferences `xiaobai_config` |
| 备用线路、DeepSeek 线路 | 面板「备用线路」「DeepSeek 线路」；DeepSeek 的 URL 与模型写死在 `Config.DEEPSEEK_URL / DEEPSEEK_MODEL` |
| 请求体结构 / 带图格式 | `ApiClient.buildBody()`（OpenAI 兼容：`{model, messages[{role,content}]}`，带图时 user.content 是 `[{type:text},{type:image_url}]`） |
| 地址自动补全 | `ApiClient.normalizeOpenAiUrl()`：只填域名或 `/v1` 时自动补 `/chat/completions` |
| 答案取值字段 | 面板「答案字段路径 responsePath」默认 `choices[0].message.content`，解析在 `JsonPath.get()` |
| 超时 / 重试 / 回退顺序 | `Config.timeoutSec`（5~120s）、`ApiClient.RETRY_DELAY_MS`（900ms，429/5xx 重试一次）、`ApiClient.askWithFallback()` 的三段顺序 |
| 错误分类文案 | `ApiClient.classifyError()`（模型 / 额度 / 限流 / Key / 接口 / 上下文 / 内容审核 / 5xx / 400） |

### 4.2 改提示词
| 想改什么 | 改哪里 |
|---|---|
| 通用系统提示词 | App 面板「系统提示词」→ `Config.systemPrompt`（`Config.DEFAULT_PROMPT` 是默认值） |
| 选择题题面格式 | `AutoAnswer.buildChoicePrompt()`（题目 / 选项 / 当前已选 / 题型 / 只输出字母） |
| 填空题题面格式 | `AutoAnswer.buildFillPrompt()`（带「空的数量」与「当前已填」） |
| 简答题题面格式 | `AutoAnswer.buildEssayPrompt()` |
| 视觉线路题面 | `AutoAnswer.buildVisionPrompt()` |
| 内置覆盖提示词 | `AutoAnswer.FILL_SYSTEM_PROMPT / ESSAY_SYSTEM_PROMPT / VISION_SYSTEM_PROMPT`（填空、简答、视觉会临时覆盖面板那份通用提示词） |
| 答案解析（字母 / 空 / 换行） | `AutoAnswer.parseLetters()`、`parseFillAnswers()`、`parseEssayAnswer()`、`stripAnswerPrefix()` |

### 4.3 改选择器（抓题 / 点选 / 填空 / 翻页）
| 想改什么 | 改哪里 |
|---|---|
| 题目容器 / 标题 / 选项 / 勾选判据 | `assets/js/extract.js`（`optionsOf()`、`.Zy_TItle`、`optionCard()`、`selected()`、`visualHighlight()`） |
| 题面纯文本兜底（A/B 字母排版） | `extract.js` 的 `genericExtract()` 与 `letterOnly()`、`markerType()` |
| 填空框识别 | `extract.js` 的 `fillExtract()` / `looseFillExtract()` |
| 选项坐标计算 | `assets/js/option_point.js`（`[data-xiaobai-opt]` → 中心坐标 + `vw/vh`） |
| JS 点击兜底 | `assets/js/click.js`（`el.click()`） |
| 填空写入 | `assets/js/fill.js`（contenteditable → `execCommand('insertText')`；input/textarea → 原型 value setter + input/change/keyup） |
| 「下一题」怎么找 | `assets/js/next.js`（文本 ≤8 字、可见、未 disabled，优先屏幕内） |
| 原生控件兜底（非 WebView） | `NativeExtractor.java`（`extract()` / `clickOption()` / `clickNext()` / `fillFields()`） |
| 标记属性名前缀 | 全工程统一 `data-xiaobai-opt` / `data-xiaobai-opt-letter` / `data-xiaobai-blank` / `data-xiaobai-id`；改要同时改 5 份 JS |

⚠️ 改完 `.js` **要重新打包**：Java 侧先读 `assets/js/*.js`（`JsScripts` 用 `createPackageContext("com.xiaobai.quiz")` 借模块的 AssetManager 读），
读不到才回退到 `JsScripts` 里的 Java 常量。**只改 assets 不改常量**能生效；**只改常量不改 assets** 在模块装着的设备上不生效。

### 4.4 改按键 / 触发
| 想改什么 | 改哪里 |
|---|---|
| 用别的键触发 | `XposedEntry.KEY_VOLUME_UP / KEY_VOLUME_DOWN`（24 / 25）与两行 `AutoAnswer.onVolumeUp/onVolumeDown` 调用 |
| 防抖 | `AutoAnswer.DEBOUNCE_SINGLE_MS` / `DEBOUNCE_TOGGLE_MS`（350ms） |
| busy 时的重试 | `AutoAnswer.SINGLE_RETRY_DELAY_MS`（500ms）/ `SINGLE_RETRY_MAX`（6 次） |
| 连续模式轮询 & 间隔 | `CONTINUOUS_TICK_MS`（1000ms）、`CONTINUOUS_RETRY_MS`（400ms）、`Config.continuousIntervalMs`（默认 2200ms，面板可改，<1000 会被钳回 2200） |
| 点完下一题的锁定 / 暂停 / 宽限 | `NEXT_LOCK_MS`（2000ms）、`NEXT_PAUSE_MS`（1000ms）、`NEXT_GRACE_MS`（8000ms） |
| 是否自动下一题 | 面板「答完自动点下一题」→ `Config.autoNext` |
| 目标 App 白名单 | `XposedEntry.handleLoadPackage()` 里的包名判断 + `Config.DEFAULT_TARGET`，同时改 manifest 的 `res/values/strings.xml` 里 `xposed_scope` 数组 |

### 4.5 改 UI
| 想改什么 | 改哪里 |
|---|---|
| 配置面板的字段 / 文案 | `MainActivity.onCreate()`（纯代码：`ScrollView` + 竖排 `LinearLayout`，没有布局资源依赖） |
| 历史页 | `HistoryActivity.render()`（每张卡片一个 TextView） |
| 日志页（v1.9，底部导航第 4 个 tab） | `LogUi.attach()` / `refresh()` / `card()`（代码建卡）；布局 `res/layout/view_log.xml`；图标 `res/drawable/ic_list.xml` |
| 悬浮岛外形 / 尺寸 / 配色 / 自动隐藏 | `DynamicIsland`：`COLLAPSED_WIDTH_DP`(168)、`EXPANDED_WIDTH_DP`(280)、`HEIGHT_DP`(40)、`COLLAPSED_CHARS`(16)、`AUTO_HIDE_MS`(3500)、`DRAG_SLOP_DP`(6)、`attach()` 里 `GradientDrawable` 的填充色 `0xCC14161A` 与描边 `0x55FFFFFF` |
| 悬浮岛是否显示 | 面板开关 → `Config.showIsland` → `AutoAnswer.applyRuntimeConfig()` → `DynamicIsland.setEnabled()` |
| 悬浮岛窗口参数 | `DynamicIsland.WINDOW_TYPE`(1000=APPLICATION_PANEL)、`WINDOW_FLAGS`(808)、`WINDOW_FORMAT`(-3)、`WINDOW_TITLE`("XiaobaiIsland"，`ScreenshotSkipHook` 靠它识别) |
| 岛不进截屏 | `ScreenshotSkipHook.install()`（hook `ViewRootImpl.setView/relayoutWindow/performTraversals` → `SurfaceControl.Transaction.setSkipScreenshot`） |

---

## 5. 可配置项总表（值 / 含义 / 在哪改）

| 常量 | 值 | 含义 | 在哪改 |
|---|---|---|---|
| `AutoAnswer.MAX_WEBVIEW_DEPTH` | 40 | 找 WebView 的控件树深度上限 | `AutoAnswer.java` |
| `NativeExtractor.MAX_DEPTH` | 40 | 原生控件树遍历深度上限 | `NativeExtractor.java` |
| `AutoAnswer.DEBOUNCE_SINGLE_MS` | 350 ms | 音量+ 防抖 | `AutoAnswer.java` |
| `AutoAnswer.DEBOUNCE_TOGGLE_MS` | 350 ms | 音量- 防抖 | `AutoAnswer.java` |
| `AutoAnswer.SINGLE_RETRY_DELAY_MS` | 500 ms | busy 时单题触发重试间隔 | `AutoAnswer.java` |
| `AutoAnswer.SINGLE_RETRY_MAX` | 6 次 | busy 时单题最多重试几次 | `AutoAnswer.java` |
| `AutoAnswer.TAP_GAP_MS` | 70 ms | MotionEvent DOWN→UP 间隔 | `AutoAnswer.java` |
| `AutoAnswer.CLICK_STEP_DELAY_MS` | 120 ms | 多选逐项点击间隔 | `AutoAnswer.java` |
| `AutoAnswer.CONTINUOUS_TICK_MS` | 1000 ms | 连续模式轮询节拍 | `AutoAnswer.java` |
| `AutoAnswer.CONTINUOUS_RETRY_MS` | 400 ms | 被锁 / busy 时的重排间隔 | `AutoAnswer.java` |
| `AutoAnswer.AUTO_NEXT_DELAY_MS` | 1000 ms | 答完整页到点「下一题」的等待 | `AutoAnswer.java` |
| `AutoAnswer.NEXT_LOCK_MS` | 2000 ms | 点完下一题后的锁定 | `AutoAnswer.java` |
| `AutoAnswer.NEXT_PAUSE_MS` | 1000 ms | 点完下一题后暂停采集 | `AutoAnswer.java` |
| `AutoAnswer.NEXT_GRACE_MS` | 8000 ms | 点完下一题后的宽限期 | `AutoAnswer.java` |
| `AutoAnswer.NEXT_FIND_TIMEOUT_MS` | 6000 ms | 等 NEXT_JS 回调的总超时 | `AutoAnswer.java` |
| `AutoAnswer.EXTRACT_TIMEOUT_MS` | 4000 ms | 等 EXTRACT_JS 回调的总超时 | `AutoAnswer.java` |
| `AutoAnswer.API_SETTLE_DELAY_MS` | 1000 ms | 拿到题后等页面稳定再请求模型 | `AutoAnswer.java` |
| `AutoAnswer.CONFIG_WAIT_MS` | 3500 ms | 等配置服务 / 广播的超时 | `AutoAnswer.java` |
| `AutoAnswer.VISION_MIN_TIMEOUT_SEC` | 60 s | 视觉线路读超时下限 | `AutoAnswer.java` |
| `AutoAnswer.ACTIVATION_REPORT_INTERVAL_MS` | 5000 ms | 上报「hook 已生效」的最小间隔 | `AutoAnswer.java` |
| `AutoAnswer.ISLAND_WATCH_MS` | 1500 ms | 悬浮岛看门狗轮询间隔：关掉开关后岛 ≤该间隔 内消失 | `AutoAnswer.java` |
| `AutoAnswer.ISLAND_CHANNEL_RETRY_MS` | 5000 ms | 镜像读不到时走 Service/Broadcast 通道的最小重试间隔 | `AutoAnswer.java` |
| `NativeExtractor.NEXT_TEXT_MAX_LEN` | 8 字 | 原生「下一题」按钮文本长度上限 | `NativeExtractor.java` |
| `NativeExtractor.CLICKABLE_UP_LEVELS` | 3 层 | 向上找可点击父节点的层数 | `NativeExtractor.java` |
| `NativeExtractor.OPTION_TEXT_MAX_LEN` | 200 字 | 超过就不当选项文本 | `NativeExtractor.java` |
| `ApiClient.CONNECT_TIMEOUT_MS` | 15000 ms | TCP 连接超时 | `ApiClient.java` |
| `ApiClient.RETRY_DELAY_MS` | 900 ms | 429 / 5xx 重试前等待 | `ApiClient.java` |
| `ApiClient.TIMEOUT_MIN_SEC` / `TIMEOUT_MAX_SEC` | 5 / 120 s | 读超时钳制范围 | `ApiClient.java` |
| `ApiClient.MAX_RESPONSE_BYTES` | 4 MB | 单次响应最大读取 | `ApiClient.java` |
| `ScreenCapture.MAX_SIDE_PX` | 1280 px | 截图长边上限（等比缩小） | `ScreenCapture.java` |
| `ScreenCapture.CAPTURE_TIMEOUT_MS` | 1500 ms | 等 PixelCopy 回调的超时 | `ScreenCapture.java` |
| `ScreenCapture.IMAGE_TIMEOUT_SEC` | 10 s | 题目图片下载超时 | `ScreenCapture.java` |
| `ScreenCapture.MAX_IMAGE_BYTES` | 4 MB | 单张图片最大字节 | `ScreenCapture.java` |
| `DynamicIsland.WINDOW_TYPE` | 1000 | TYPE_APPLICATION_PANEL | `DynamicIsland.java` |
| `DynamicIsland.WINDOW_FLAGS` | 808 | NOT_FOCUSABLE\|NOT_TOUCH_MODAL\|LAYOUT_NO_LIMITS\|LAYOUT_IN_SCREEN | `DynamicIsland.java` |
| `DynamicIsland.WINDOW_FORMAT` | -3 | PixelFormat.TRANSLUCENT | `DynamicIsland.java` |
| `DynamicIsland.WINDOW_TITLE` | "XiaobaiIsland" | 窗口标题，截屏屏蔽的识别标记 | `DynamicIsland.java` |
| `DynamicIsland.COLLAPSED_WIDTH_DP` / `EXPANDED_WIDTH_DP` / `HEIGHT_DP` | 168 / 280 / 40 dp | 收起宽 / 展开宽 / 高 | `DynamicIsland.java` |
| `DynamicIsland.COLLAPSED_CHARS` | 16 字 | 收起态最多显示字数 | `DynamicIsland.java` |
| `DynamicIsland.AUTO_HIDE_MS` | 3500 ms | 普通提示自动隐藏 | `DynamicIsland.java` |
| `DynamicIsland.DRAG_SLOP_DP` | 6 dp | 超过算拖动而非点击 | `DynamicIsland.java` |
| `Config.MIN_CONTINUOUS_INTERVAL_MS` | 1000 ms | 连续间隔下限（低于它钳回 2200） | `Config.java` |
| `Config.timeoutSec`（字段默认值） | 30 s | 接口读超时默认 | `Config.java` / 面板 |
| `Config.continuousIntervalMs`（字段默认值） | 2200 ms | 连续答题间隔默认 | `Config.java` / 面板 |
| `Config.DEEPSEEK_URL` / `DEEPSEEK_MODEL` | api.deepseek.com/chat/completions / deepseek-flash | DeepSeek 线路固定值 | `Config.java` |
| `Config.DEFAULT_RESPONSE_PATH` | choices[0].message.content | 答案取值路径 | `Config.java` / 面板 |
| `ConfigBridge.WHAT_GET_CONFIG` | 1 | Messenger 取配置的 what | `ConfigBridge.java` |
| `ConfigBridge.FIXED_TOKEN` | "xiaobai-cfg-4c1d9e7a2b6f83d0" | 无 root 时的回退 token（发布前改成你自己的随机串） | `ConfigBridge.java` |
| `ConfigBridge.GLOBAL_CONFIG` / `GLOBAL_TOKEN` | xiaobai_config_v2 / xiaobai_bridge_token | 系统设置里的镜像 key | `ConfigBridge.java` |
| `ConfigMirror.PREFIX` | "v1:" | 镜像值前缀 | `ConfigMirror.java` |
| `RootShell.DEFAULT_TIMEOUT_SEC` | 10 s | su 命令超时 | `RootShell.java` |
| `AnswerHistoryStore.MAX_RECORDS` | 300 条 | 历史最多保留 | `AnswerHistoryStore.java` |
| `AppLog.MAX_LINES` | 500 行 | 面板日志最多保留 | `AppLog.java` |
| `AnswerLog` 单行长度上限 | 32 / 16 / 600 / 300 / 1400 | 时间 / 类型 / 题目 / 答案 / 解析 | `AnswerLog.formatEntry()` |
| `XposedEntry.KEY_VOLUME_UP` / `KEY_VOLUME_DOWN` | 24 / 25 | 单题触发 / 连续模式开关 | `XposedEntry.java` |

---

## 6. 六条关键链路落在哪

| 链路 | 落点 |
|---|---|
| 三线路回退（主 → 备用 → DeepSeek，429/5xx 每条重试一次） | `ApiClient.askWithFallback()` → `askOnceWithRetry()` → `ask()`；线路可用性判据 `Config.isPrimaryComplete()` 等（字段填满 **且** 指纹 == signature） |
| JS 抓题（EXTRACT_JS + genericExtract / fillExtract / looseFillExtract 三级降级） | `AutoAnswer.extractQuestions()` → `collectWebViews()` → `evaluateJs()`；解析 `AutoAnswer.parseExtract()`；JS 本体 `assets/js/extract.js`（`genericExtract` / `fillExtract` / `looseFillExtract`） |
| 点击三路径（坐标 MotionEvent → JS el.click() → 原生 performClick） | `AutoAnswer.clickOne()`：`JsScripts.optionPoint` + `findPoint` + `tapHit()`（路径 1）→ `JsScripts.click` + `evalFirst`（路径 2）→ `NativeExtractor.clickOption()` → `performNativeClick()`（路径 3） |
| autoNext（找「下一题」并点） | `AutoAnswer.scheduleAutoNext()` → `navigateNext()` → `NativeExtractor.clickNext()` / `findNextPoint()` + `tapHit()`；按钮定位在 `assets/js/next.js` |
| 悬浮岛（可拖动 / 点击开合 / 状态文本） | `DynamicIsland.attach()` / `render()` / `DragTouch`（`AutoAnswer.status()`、`showBusy()`、`updateIslandIdle()` 驱动；`ScreenshotSkipHook` 让它不进截屏）。1.3 起目标进程不再弹 Toast：`AutoAnswer.toast()` 改为只落日志的空实现，岛文案只用通用状态（识别页面中… / 已作答 / 出错了 / 待命），不含选项字母与答案正文 |
| 跨进程配置（三条路） | 写入：`Config.save()` → `ConfigMirror.write()`（root + `settings put global`）；读出：`AutoAnswer.requestConfig()` → `ConfigMirror.read()` → `requestConfigViaService()` → `requestConfigViaBroadcast()`；组件侧 `ConfigService.messenger` / `ConfigReceiver.onReceive()`；token 在 `ConfigBridge.token()` / `publishToken()` |

补充：答题记录回流 —— `AutoAnswer.recordAnswer()`（先 provider insert `content://com.xiaobai.quiz.bank/record`，失败退回 `ACTION_ANSWER_RECORD` 广播）→ `ConfigReceiver` / `BankProvider.insert()` → `AnswerHistoryStore.merge()` → 「日志」tab（`LogUi.refresh()`）与 `HistoryActivity.render()` 都读它。

---

## 7. 跨进程配置：三档环境下的表现

### 通道本身（按优先级，`AutoAnswer.requestConfig()`）
| 顺序 | 通道 | 需要什么 | 代码 |
|---|---|---|---|
| 1 | Settings.Global 镜像：`xiaobai_config_v2 = v1:<Base64(json)>` | 面板保存时**有 root**（`settings put` 需要） | `ConfigMirror.write()/read()` |
| 2 | 导出 Service + Messenger：what=1，replyTo 收 `EXTRA_CONFIG` | 两侧 token 对得上（见下） | `ConfigService` / `AutoAnswer.requestConfigViaService()` |
| 3 | 导出 Receiver 有序广播：`ACTION_GET_CONFIG`，`setResultExtras(EXTRA_CONFIG)` | 两侧 token 对得上 | `ConfigReceiver` / `AutoAnswer.requestConfigViaBroadcast()` |

### token 双轨制（`ConfigBridge`）
| 值 | 来源 | 什么时候生效 |
|---|---|---|
| 已发布的**随机** token | `publishToken()` 生成 UUID → root 写 `Settings.Global.xiaobai_bridge_token` 并置 prefs 发布标记 | 有 root 且写入成功；两侧都读系统设置里那个值 |
| `ConfigBridge.FIXED_TOKEN` | 编译期常量 `"xiaobai-cfg-4c1d9e7a2b6f83d0"`（**发布前请改成你自己的**） | 读不到已发布随机 token 时，两侧同时回退到它 |

`ConfigBridge.token()` 的取值顺序：已发布随机 token（`Settings.Global` / 模块 prefs 且发布标记为真）→ 没有就用 `FIXED_TOKEN`。
校验点 `ConfigBridge.match(context, candidate)`：候选等于「随机 token **或** `FIXED_TOKEN`」任一即放行，`ConfigService` 与 `ConfigReceiver` 用的都是这同一个判定点。
组件**没有**设 `android:permission`（不是 signature 级），校验纯代码级 —— 否则免 root 环境会被系统挡住。

### 三档环境
| 环境 | 通道 1（镜像配置） | 通道 2/3（Service / Broadcast） | 结果 |
|---|---|---|---|
| **有 root**（Magisk / KernelSU） | ✅ 写入成功 | ✅ 用已发布随机 token | 三条全通，优先级 1 → 2 → 3 |
| **无 root**（LSPatch 等免 root 加载） | ❌ 写不进系统设置 | ✅ 两侧 token 都是 `FIXED_TOKEN` → 握手通过 | 通道 1 被跳过，直接走 2，失败再走 3 —— **配置仍能拿到** |
| **两者都拿不到**（模块未安装 / 组件被禁 / token 被改） | ❌ | ❌ | hook 仍生效、音量键仍被吞；提示「读取配置失败」，不答题 |

> 首次进入学习通时 `AutoAnswer.prefetchConfig()` 会在后台线程预热一次 token（可能触发一次 su），之后命中缓存。

---

## 8. 自检（没有 Android SDK 时也能跑）

```bash
python3 scripts/lint.py          # 结构 / package / 顶层类名 / 括号平衡 / import / 命名残留 / manifest / JS 占位符
```

脚本 PASS 之后，如果机器上有 `android.jar`（任意 API 30+ 的 stub 都行）与 Xposed API 82 的 jar，可以再做一次真编译校验：

```bash
curl -sSLo api-82.jar https://api.xposed.info/de/robv/android/xposed/api/82/api-82.jar
javac -source 8 -target 8 -encoding UTF-8 \
      -cp "$ANDROID_JAR:api-82.jar" -d /tmp/xiaobai-classes \
      app/src/main/java/com/xiaobai/quiz/*.java
```


---

## 9. 本地题库（v1.4 起）

### 9.1 数据模型与落盘

一条题目：`{id, stem(题干), type(single|multi|judge|fill|essay), options[], answer, source, note}`。

| 路径 | 内容 |
| --- | --- |
| `filesDir/banks/index.json` | `{"banks":[{name,enabled,count,updatedAt}]}` —— 库名 / 启用 / 条数 / 更新时间 |
| `filesDir/banks/<库名>.json` | `{"name":..,"updatedAt":..,"items":[ ... ]}` —— 单个库的全部题目 |
| `/sdcard/XiaobaiQuiz/bank/` | 批量导入目录（每个文件各建一个库，库名 = 文件名） |
| `/sdcard/XiaobaiQuiz/bank-export-<时间>.json` | 「导出全部 JSON」的产物 |

上限：单库 `MAX_BANK_BYTES = 32MB`，全部累计 `MAX_TOTAL_BYTES = 64MB`，超了弹提示直接拒绝写入。
去重：导入时按**题干归一化**去重，保留先出现的那条；合并导入只把新题干追加进去。

### 9.2 支持的导入格式

| 格式 | 约定 |
| --- | --- |
| `.json` | `[{ "stem":"…","options":["A. xx","B. yy"],"answer":"A","type":"single" }]` 或 `{"items":[…]}` / `{"questions":[…]}` |
| `.csv` / `.tsv` | 表头含 题干 / 选项A..H / 答案 / 题型（列名容错：题目、正确答案、类型、选项1、A 都能认）；无表头时按位置猜 |
| `.txt` | 每行 `题干\|答案`，或 `题干\|A.xx B.yy\|A`（`\|` 与 Tab 都认）；也支持多行块：题干一行 + 选项各一行 + 「答案：X」一行 |
| `.xlsx` | 自写解析：ZipInputStream 读 `xl/sharedStrings.xml` + `xl/worksheets/sheet1.xml`（有无 `sheet1` 就找第一个 `sheet*.xml`），只认简单表格（含 inlineStr / 数值 / 空列补齐） |
| `.docx` | ZipInputStream 读 `word/document.xml`，`<w:p>` 逐段取 `<w:t>` 文本，交给 txt 多行块规则解析 |

未知扩展名会按内容嗅探（PK 头 → xlsx/docx；`{`/`[` → json；含表头词 → csv/tsv；否则 txt）。

### 9.3 匹配（`BankIndex.lookup`）

| 级别 | 判据 | 常量 |
| --- | --- | --- |
| ① `exact` | 题干归一化完全相等 | — |
| ② `contains` | 一方包含另一方，且长度差 ≤ 较长一方 30%（双方归一化长度 ≥ 6） | `CONTAINS_MIN_LEN=6` / `CONTAINS_MAX_LEN_DIFF=0.30` |
| ③ `options` | 选项归一化集合交集 ≥ 2 个，且 交集/较大集合 ≥ 0.60 | `OPTION_MIN_SHARED=2` / `OPTION_MIN_OVERLAP=0.60` |
| ④ `bigram` | 题干 bigram Dice 系数 ≥ 0.82 | `BIGRAM_THRESHOLD=0.82` |

归一化（`BankText.normalize`）：全角→半角、去题号（`1.` / `1、` / `(1)` / `（1）` / `第1题` / `①`）、去空白、去标点、小写。
选项归一化 `canonicalOption` 额外剥掉 `A.` / `A、` / `A)` / `(A)` / `A：` 这类标签。
同一级多个候选且答案不一致 → 判为歧义，跳到下一级（宁可问模型也不猜）。

命中后「库答案 → 页面字母」的落地（`BankIndex.resolve`）：字母答案按选项文本映射到页面上的同名选项（页面选项顺序不同也能对上），映射不成再直接用字母；判断题 `对/错/√/×/T/F` 映射到页面上的 正确/错误 选项；填空 / 简答原样交回（多空用 `|` 分隔，`parseFillAnswers` 认）。

### 9.4 接入答题流程（`AutoAnswer`）

```
extractQuestions → chooseQuestion → [先查本地题库]
                                     ├─ 命中 → HookLog「题库命中 seq=N level=exact bank=xxx」→ ApiClient.ok(answer)
                                     │        → onAnswer（点击 / 填空 / 多选题先取消 / 记录 / 下一题 全复用原链路）
                                     └─ 没命中 → 有 API 线路就走原来的 askAndApply（LLM），没有 API 就提示去填模型
```

- 题库为空 / 没勾选任何库 / 通道读不到 → 一律直接走 LLM，不报错、不影响答题。
- 「没配模型但有题库」也能用：`onConfig` 不再因为 `!hasAnyApi()` 提前失败，而是先抓题查库。
- `BANK_APPLY_DELAY_MS = 200`（命中后落答案前的短暂等待）；`BANK_SEQ` 是日志里的 `seq=N`。

### 9.5 跨进程通道（模块进程 → 学习通进程）

| 顺序 | 通道 | 说明 |
| --- | --- | --- |
| ① | `content://com.xiaobai.quiz.bank/meta?token=…` + `/all?token=…` | `BankProvider`，exported、只读。`meta` 只回 `stamp/total/enabled`（轻量探测），`stamp` 变了才拉 `/all` 的合并 JSON。token 校验走 `ConfigBridge.match`（随机 token 或编译期 `FIXED_TOKEN` 任一放行） |
| ② | `Settings.Global` 分片镜像 | `BankMirror`：`xiaobai_bank_meta=v1:<片数>:<长度>`，`xiaobai_bank_0..N-1` 每片 `CHUNK=12000` 字符（Base64，避免 shell 引号问题）；写需 root（`RootShell`），读不需要。载荷 > `MAX_MIRROR_CHARS=400000` 就放弃镜像只剩 provider |
| ③ | 都不行 | `BankClient.load()` 返回 null → 调用方走 LLM；连续失败 5 秒退避，不反复撞 |

进程内按 `stamp` 缓存解析好的 `BankIndex`，同一版本不重复解析；`BankProvider` 侧也按 `stamp` 缓存合并 JSON。

### 9.6 界面

第三个底部 tab「题库」（`view_bank.xml` + `BankUi`）：顶部统计卡（启用条数 / 总条数 / 最近更新）、每个库一行（名称 · 条数 · 时间 · 启用开关 · 删除）、
操作按钮 `导入文件`（`ACTION_OPEN_DOCUMENT` 多选，导入时可选「每个文件各建一库 / 合并进已有库 / 合并进新库」）、`新建一条`、`扫描目录导入`、`导出全部 JSON`、`清空全部`；空态有引导文案，说明卡写明格式与匹配顺序。

### 9.7 单测

```bash
javac -encoding UTF-8 -d build/testcls \
      app/src/main/java/com/xiaobai/quiz/{MiniJson,BankText,BankQuestion,BankParser,BankIndex,BankSource}.java \
      tests/BankSelfTest.java
java -cp build/testcls com.xiaobai.quiz.BankSelfTest

# 多来源（1.6）：需要 android.jar 上 classpath（BankSources/BankStore 里用到 Context，只编译不调用）
javac -encoding UTF-8 -cp $ANDROID_JAR -d build/testcls \
      app/src/main/java/com/xiaobai/quiz/{MiniJson,BankText,BankQuestion,BankParser,BankSource,BankSources,BankStore,BankMirror,RootShell,AppLog,BankIndex,OcsClient}.java \
      tests/BankSourcesSelfTest.java
java -cp "build/testcls:$ANDROID_JAR" com.xiaobai.quiz.BankSourcesSelfTest
```

覆盖 归一化 / 选项归一化 / 四级匹配（含未命中与长度差超限）/ csv / tsv / txt（单行 + 多行块）/ json / docx / xlsx（sharedStrings + inlineStr + 数值列）/ 去重 / 答案落地（选项文本映射、判断题、多空填空）/ 合并 JSON → `BankIndex`。当前 **113 PASS / 0 FAIL**。

### 9.8 题库相关未测项

- 「导入文件」走系统文件选择器（`ACTION_OPEN_DOCUMENT`）的真机点击流程未实测（单测只覆盖解析本身）。
- `/sdcard/XiaobaiQuiz/bank/` 目录批量导入与导出需要存储权限，未在真机点过授权弹窗。
- `BankProvider` 在学习通进程里 `ContentResolver.query` 的实测握手未做（只在模块进程里查过通断）；镜像兜底同理。
- 真题（学习通实际页面）的匹配命中率未统计，四级阈值是按参考实现调的经验值。

---

## 10. 已知未测项

- 贴图 / 视觉线路的 `PixelCopy` 截屏与 data URL 请求，只在代码层面对齐参考实现，**未在真机跑通**。
- `SurfaceControl.Transaction.setSkipScreenshot` 的常量在 API 30~35 之间存在差异，`ScreenshotSkipHook` 失败时只是岛会被截进图，不影响答题。
- `assets/js/*.js` 是从反编译产物整理过来的**原文（DOM 标记属性统一用 `data-xiaobai-*` 前缀）**，选择器命中率依赖学习通页面版本；未在本机真机验证任何一版页面。
- 原生控件兜底（`NativeExtractor.extract()`）是按 A/B 字母排版做的启发式，比 WebView 路线粗糙，命中率未测。
- 跨进程配置在**完全无 root** 时走 FIXED_TOKEN + Service/Broadcast 这条回退链（见 §7），未在免 root 环境实测握手。
- Gradle/AGP 未在本机实际构建过（本机无 Android SDK），改走 `scripts/build_apk.sh` 无 SDK 路线：aapt2 + javac + D8 + apksigner 全流程已实测通过，产出 `dist/xiaobai-1.0.apk`（v2+v3 签名，`apksigner verify` 通过）。APK 内部成员（classes.dex / assets 5 份 js / xposed_init / 三个 xposed meta-data）已逐项核对。
- 产物 APK **只做了静态与签名校验，未实际装到 LSPosed 里 hook 学习通跑一遍**（模块启用后的真实答题链路仍未测）。
- 学习通是否会校验「脚本注入后的 DOM 变动」未测。

---

## v1.5 / versionCode 6 变更（多题同屏不串、长题读全、解析更稳）

- **稳定 qid**：`extract.js` 的 `makeQid(prefix, docIndex, ordinal, title)` → `c1_3-093ba693`
  （前缀 c=容器 / g=通用 / f=填空 / l=宽松，docIndex=第几个 document，ordinal=本页第几题，
  `-hash8` = 题干去掉空白后的 djb2 哈希前 8 位）。同一页重复抽取得到**同一个 qid**，
  Java 侧的 `ANSWERED` / `SKIPPED` 才命中，同屏多题不会重复答同一题。
- **题目隔离**：`narrowCard()` 收窄选项卡片（不能包含别的选项、文本不能远大于选项本身）；
  `click.js` / `option_point.js` 严格比对 `data-xiaobai-opt="<qid>|<字母>"`，并检查
  `data-xiaobai-id`（最近的题块 qid）一致，字母点只点一次。整页多题时不会点到别的题。
- **文本上限**：题干 600 → **12000**，选项 300 → **4000**，整页 pageText 4000 → **40000**，
  材料 **6000**（`CAP_TITLE / CAP_OPTION / CAP_PAGE_TEXT / CAP_MATERIAL`，JS 与 Java 同值）。
- **共享材料**：`collectMaterialCandidates()` + `materialOf()` 在题块之前抓 >200 字、不含选项、
  不含题块的文本（选择器 `div.mark_material, .mark_material, .material, .read-content,
  [class*=material], [class*=passage], [class*=reading], [class*=article], [class*=ReadContent],
  [class*=readContent], [class*=contentText]`，兜底是题块前 8 个兄弟节点里第一个 >200 字的）。
  命中来源写进 `materialFrom`，Java 侧日志 `ask ... material=N materialFrom=...`。
  提示词顺序：`【材料】…【问题】…【选项】A. …`。`NativeExtractor` 同样按「A 之前 ≥200 字的
  TextView 当材料」切分。
- **答案解析**：新增纯 Java `AnswerParser`（不依赖 Android，可单测）：
  - 字母 token **全部收全**（`ABD` / `A、B、D` / `A B D` / `答案：A、B、D` / 全角都认；单选只取第一个）；
  - 判断题词映射（正确/错误/对/错/√/×/True/False，且「不正确」优先判错）；
  - `answerBody()`：「答案：/最终答案：」行优先，否则取全文（填空多行不被压平）；
  - 解析不出来 → 返回空 → Java 记日志并 **跳过该题**（不点不填、不计已答）。
- **作答前清旧选区**：`staleLetters()` 把「已选但不在本次目标里」的字母先取消，再点目标项
  （单选多选都清），避免上一题/上一次残留的选区影响这一题。
- **提示词**：统一加 `【输出要求】只输出答案本身，不要输出解析过程`，并按题型写清输出字母还是填空文本。
- **超时**：`Config.timeoutSec` 默认 30 → **60**（允许 5–120），超时算可重试。
- **多次采样（可选，默认关）**：`Config.answerSamples` 默认 **1**（只问一次），设成 2–5 时
  同一题独立问 n 次、按归一化结果取**多数**（`AnswerParser.sameAnswer` 比较），不做复核式二段问。
- 单测：`tests/AnswerSelfTest.java`（纯 Java）。跑法：
  `javac -encoding UTF-8 -d build/testcls app/src/main/java/com/xiaobai/quiz/Question.java app/src/main/java/com/xiaobai/quiz/AnswerParser.java tests/AnswerSelfTest.java && java -cp build/testcls com.xiaobai.quiz.AnswerSelfTest`

---

## v1.6 / versionCode 7 变更（题库列表 = 可勾选的多来源列表）

### 变更概览

「题库」页不再是「本地题库文件列表」，而是一张**统一的可勾选来源列表**。三种来源同一个勾选框，
可以选、可以多选、也可以一个都不选；**一个都不选 = 没有任何答题来源**（题目直接跳过）。

| 顺序 | 来源 | 类型标记 | 勾选语义 |
| --- | --- | --- | --- |
| ① | 本地题库（`filesDir/banks/<库名>.json`） | `本地` | 参与四级匹配 |
| ② | 在线题库源 OCS（可配多条，`↑`/`↓` 调顺序） | `在线` | 启用就按顺序 HTTP 查，单条超时 5s，失败 / 未命中继续下一条 |
| ③ | **AI 模型作答**（内置，不可删除） | `AI` | 勾上才调模型；取消勾选后本地 / 在线都没命中也不发任何模型请求，只跳过该题 |

### 新增/改动的类

| 文件 | 说明 |
| --- | --- |
| `BankSource.java`（新） | 来源统一模型 + `toJson` / `fromMap` / `typeLabel` / `detail` / `normalize`。纯 Java |
| `BankSources.java`（新） | `filesDir/banks/sources.json` 的读写（AI 开关 + OCS 列表）、增删改、`moveOcs` 调序。`aiEnabled(String)` / `listOcs(String)` / `build(...)` 是纯 Java，可单测 |
| `OcsClient.java`（新） | OCS AnswererWrapper 语义的 HTTP 查询：占位符替换、GET 查询串 / POST 请求体、headers、`answerPath` 解析、5s 超时、512KB 响应上限 |
| `BankIndex.java`（改） | 新增 `aiEnabled` 与 `ocs`（只带启用的在线源），`fromJson` 从下发布载荷里解析 |
| `BankStore.java`（改） | `index.json` 每行加 `type`、新加 `sources` 数组；下发布载荷加 `ai` / `ocs`；`stamp` 把 AI 开关与在线源配置也算进指纹（否则改了开关目标进程不会重拉）；重建索引 / 体积统计时跳过 `sources.json` |
| `BankClient.java`（改） | 新增 `aiEnabled(ctx)` / `ocsSources(ctx)`；`meta.total<=0` 也照样拉 `/all`（否则「只有 AI 那一条、本地库全空」时读不到开关） |
| `BankUi.java`（改） | 列表改成三类来源混排 + 勾选框 + 类型标签 + `↑`/`↓`/改/删；总览文案改成「启用 X 项 / 共 Y 项（本地库 N 个 + 在线 M 个 + AI 1 个）」；新增「＋ 新增在线题库」弹窗 |
| `AutoAnswer.java`（小改） | 见下面「答题优先级」；只在现有 `tryBankAnswer` / `onExtracted` 里插了 OCS 查询与 AI 开关门禁，其他流程一行未动 |
| `view_bank.xml` / `strings.xml` | 新增 `btnBankOcs` 按钮与文案，说明卡改写为三级查询顺序 |
| `tests/BankSourcesSelfTest.java`（新） | 多来源单测，**93 PASS / 0 FAIL** |

### sources.json 格式

`filesDir/banks/sources.json`：

```json
{"version":1,
 "ai":{"enabled":true},
 "ocs":[
   {"type":"ocs","name":"在线1","url":"http://host/q?q=${title}","method":"GET",
    "headers":"Authorization: Bearer xxx\nAccept: application/json",
    "body":"q=${title}&t=${type}","contentType":"json","answerPath":"data.answer",
    "enabled":true,"updatedAt":1700000000000,"count":0}
 ]}
```

- `ai.enabled`：题库列表里「AI 模型作答」那一项的勾选状态（**默认 true**；文件缺失 / 解析失败也按 true，即老行为）。
- `ocs[]`：顺序就是查询顺序；`enabled=false` 的条目照旧留着但不参与查询。
- `method` 只认 `GET` / `POST`（其它值回落 `GET`）；`contentType` = `json`（默认）/ `form` / `text`。
- `headers` 每行 `Key: Value`；`body` 是参数模板（GET → 查询串，POST → 请求体）。
- `answerPath` 如 `data.answer`、`data[0].answer`；**配了就以它为准**（取不到即未命中），留空时按
  `data.answer → answer → data.result → result → data.data.answer → data → result.answer → answer.answer`
  逐个试；`contentType=text` 时整个响应体就是答案。
- 命中判据：取到的字符串非空，且不是 `无答案 / 未找到 / undefined / null / none` 这类占位。

`index.json` 现在长这样（列表页就是读它 + `sources.json`）：

```json
{"banks":[{"name":"本地1","type":"local","enabled":true,"count":12,"updatedAt":0}],
 "sources":[{"type":"ai","name":"AI 模型作答","enabled":true,"count":0,"updatedAt":0},
            {"type":"ocs","name":"在线1","url":"...","method":"GET","enabled":true,...}]}
```

下发给目标进程（provider `/all` 与镜像同一份）的合并 JSON 追加两个键：

```json
{"stamp":"..-3-4","ai":{"enabled":false},"ocs":[ /* 只含启用的在线源 */ ],"banks":[ /* 启用的本地库 */ ]}
```

### 答题优先级（`AutoAnswer`）

```
extractQuestions → chooseQuestion
   → tryBankAnswer()
        ① BankClient.lookup(...)                本地四级匹配，命中即作答（不请求网络）
        ② queryOnlineSources(...)               按 sources 顺序逐条 OcsClient.query(...)
                                                命中 → HookLog「在线题库命中 name=… cost=…ms」
        都命中 → ApiClient.ok(answer, "bank:<库名>/<级别>") → onAnswer（原链路）
        └─ 都没命中 → 返回 false
   → BankClient.aiEnabled(ctx)？
        否 → HookLog「AI 已禁用，跳过 id=…」→ skipQuestion（不点 / 不填 / 不计已答）→ return
        是 → HookLog「AI 作答（已启用） id=…」→ 原来那条：!hasApi 提示 / askAndApply(...)
```

日志关键字：`题库命中 seq=N level=… bank=…`（本地）、`题库未命中`、`在线题库未命中 name=… cost=…ms`、
`在线题库命中 name=… cost=…ms answer=…`、`AI 已禁用，跳过`、`AI 作答（已启用）`。

**AI 关闭的硬保证**：整个答题链路里 `ApiClient.askWithFallback` / `ApiClient.ask` 的调用点只有
`askAndApply`（自身不会被别处调用）与 `askSamples`，而 `askAndApply` 的唯一调用点在 `AutoAnswer`
`onExtracted` 里，紧跟在 `if (!BankClient.aiEnabled(aiCtx)) { …return; }` 之后。核验命令：

```bash
grep -n "askAndApply(" app/src/main/java/com/xiaobai/quiz/AutoAnswer.java            # 只有 1 个调用点
grep -rn "askWithFallback\|ApiClient.ask(" app/src/main/java/com/xiaobai/quiz/*.java
grep -n "aiEnabled" app/src/main/java/com/xiaobai/quiz/AutoAnswer.java               # 门禁就在调用点之前
```

（`MainActivity` 里那 3 处 `ApiClient.ask` 是「测试连接」按钮，不属于答题链路。）

### 未测项（v1.6）

- 「＋ 新增在线题库」弹窗、勾选框、`↑`/`↓` 调序的真机点击流程未实测（代码路径与 1.5 的老按钮一致）。
- 真实 OCS 在线题库的 HTTP 往返未实测（本机没有可用的在线题库地址，也不带任何题库数据）；
  `OcsClient` 只做了 URL / 占位符 / 响应解析的纯 Java 单测。
- 目标进程读到 `ai.enabled=false` 后的真实跳过行为未在真机验证（需要 LSPosed 里跑一遍学习通）。
- 一个都不勾选时「无答题来源」的表现与新 AI 门禁叠加后的连续模式节拍未实测。


---

## v1.7 / versionCode 8 变更（本地题库服务 —— 不依赖外部 OCS 服务器）

在线题库源（OCS AnswererWrapper 语义）现在是**跑在手机本地**的：
App 自己起一个只绑 `127.0.0.1` 的极简 HTTP/1.1 服务，把「本地题库四级匹配」直接暴露成 `/query`
接口；题库页那个开关一开，`sources.json` 里就自动多一条内置 OCS 源指向它。
**全程不联网**（AI 兜底默认关闭），离线也能答。

### 新增文件

| 文件 | 行数 | 职责 |
| --- | --- | --- |
| `app/.../LocalOcsServer.java` | 629 | `ServerSocket` 手写 HTTP/1.1（读请求行 + headers + Content-Length body，回 `Connection: close`）；只绑 `127.0.0.1`；`/health` `/query` 两个路由；accept 线程 + 4 线程池；纯 Java，可 JVM 单测 |
| `app/.../LocalOcsService.java` | 297 | 前台服务：`startForeground` + `NotificationChannel` 常驻通知「小白本地题库服务运行中 · 端口 32511」；端口顺延；把实际端口写回 `sources.json` |
| `tests/LocalOcsSelfTest.java` | 348 | 真回环单测（起真服务 + `HttpURLConnection` 打回来 + `OcsClient.query` 走真 OCS 语义），**56 PASS / 0 FAIL** |

### 改动文件

| 文件 | 改了什么 |
| --- | --- |
| `BankSource.java` | 新增 `builtin` 字段（`toMap / toJson / fromMap` 都带）；`typeLabel()` 对内置源返回 `在线·本地` |
| `BankSources.java` | 新增 `LocalCfg`（`enabled / useAi / port`）、`localCfgOf(String)`、`build(ai, ocs, local)`、`setLocal` / `setLocalEnabled` / `ensureBuiltin` / `builtinUrl` / `builtinSource` / `isBuiltin`；`build(ai, ocs)` 老签名保留（默认值）；所有写盘都原样保留 `localOcs` 段 |
| `BankIndex.java` | 新增 `bankCount`（合并 JSON 的 `banks` 数组长度），`/health` 的 `banks` 用它 |
| `BankUi.java` | 题库页顶部卡片：状态 / 端口 / 开关 / 复制地址；`refreshLocalOcs()` `onLocalOcsToggle()` `copyLocalOcsAddress()`；内置源那条勾选框跟着启停服务 |
| `view_bank.xml` | 新卡片 `cardLocalOcs`（`tvLocalOcsStatus` / `swLocalOcs` / `btnLocalOcsCopy` / `tvLocalOcsHint`） |
| `strings.xml` | `xb_local_ocs_*` 7 条 |
| `AndroidManifest.xml` | `FOREGROUND_SERVICE` 权限；`application` 加 `usesCleartextTraffic="true"`；注册 `.LocalOcsService`（`exported=false`, `stopWithTask=true`）；版本 7→**8** / 1.6→**1.7** |
| `XposedEntry.java` | 新增 `hookCleartextLoopback()`：把 `NetworkSecurityPolicy.isCleartextTrafficPermitted(String)` 对 `127.0.0.1 / localhost / ::1` 置 true（学习通 targetSdk ≥ 28 默认拒 cleartext，其它域名不变） |
| `app/build.gradle` | `versionCode 8` / `versionName "1.7"` |
| `scripts/build_apk.sh` | 默认 `VERSION_NAME=1.7` → 产物 `dist/xiaobai-1.7.apk` |
| `MainActivity.java` | `VERSION_NAME = "1.7"` |
| `tests/logs/local-ocs-selftest.log` | 单测原样输出 |

### 接口约定（`http://127.0.0.1:32511`）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/health` | 探活：`{"ok":true,"ver":"1.0","banks":1,"items":234,"port":32511}`（`banks`=启用的库数，`items`=题目条数） |
| GET | `/query?title=..&type=..&options=..` | 四级匹配；`options` 用 `A. xx\nB. yy` 形式（换行 URL 编码成 `%0A`） |
| POST | `/query` | body 吃 JSON `{"title":"..","type":"..","options":".."}`（也认 `a=1&b=2` 的 form 体）；查询串里给了的值优先 |
| 其它 | `*` | `404` + `{"code":3,...}` |
| 非 GET/POST | `/query` | `405` + `{"code":3,...}` |

响应体（HTTP 一律 200，错误也在 JSON 里）：

| 场景 | 响应 |
| --- | --- |
| 命中 | `{"code":0,"msg":"ok","data":{"answer":"B","from":"local","bank":"测试库","level":"exact"}}` |
| 未命中 | `{"code":1,"msg":"not found","data":null}` |
| 缺 title | `{"code":2,"msg":"missing title","data":null}` |

`level` 取值：`exact` / `contains` / `options` / `bigram`（对应 `BankIndex.lookup` 的四级）。
`from` 取值：`local`（本地题库）/ `ai`（AI 兜底，默认关）。响应头固定
`Content-Type: application/json; charset=utf-8`、`Content-Length`、`Connection: close`、`Cache-Control: no-store`。

### 示例 curl

```bash
# 探活
curl -s http://127.0.0.1:32511/health

# GET 查题（options 里的换行要用 %0A）
curl -s -G 'http://127.0.0.1:32511/query' \
  --data-urlencode 'title=下列哪一种动物属于哺乳动物？' \
  --data-urlencode 'type=single' \
  --data-urlencode $'options=A. 鲨鱼\nB. 鲸鱼\nC. 鳄鱼\nD. 企鹅'

# POST JSON（等价写法）
curl -s -X POST http://127.0.0.1:32511/query -H 'Content-Type: application/json' \
  -d '{"title":"下列哪一种动物属于哺乳动物？","type":"single","options":"A. 鲨鱼\nB. 鲸鱼"}'
```

### 端口 / 开关在哪

- 端口默认 **32511**，被占用就顺延 `32512` → `32513`（最多试 3 次），实际端口写在
  `filesDir/banks/sources.json` 的 `localOcs.port`，界面与通知里都会显示。
- 开关两个入口，等价：
  1. 题库页顶部「**本地题库服务**」卡片里的 `开启` 开关（带 状态 / 端口 / 「复制地址」）；
  2. 题库列表里那条 `[在线·本地] 本地题库服务` 的勾选框。
- App 被杀死服务跟着结束（不做保活）；关服务只把内置源 `enabled` 置 false，**不删**（用户自己建的 OCS 源一律不动）。
- 「AI 兜底」默认 **关**：要开就把 `sources.json` 里 `"localOcs":{"useAi":true}` 改成 true（还需要 `ai.enabled=true` 且三条线路里至少一条已「测试连接」通过）。

### sources.json 新增段

```json
{"version":1,
 "ai":{"enabled":true},
 "localOcs":{"enabled":true,"useAi":false,"port":32511},
 "ocs":[
   {"type":"ocs","name":"本地题库服务",
    "url":"http://127.0.0.1:32511/query?title=${title}&type=${type}&options=${options}",
    "method":"GET","headers":"","body":"","contentType":"json",
    "answerPath":"data.answer","enabled":true,"builtin":true}
 ]}
```

- 内置源永远插在 `ocs[]` **最前面**（本地先查，查不到再走外网源）；`builtin=true` 是识别标记，
  名字固定 `本地题库服务`，`answerPath=data.answer`（对应 `/query` 的 `data.answer`），GET 请求。
- `OcsClient` 的语义一字未改（5s 超时 / 512KB 上限 / 占位符 / 默认答案路径候选）——
  本地服务只是 OCS 语义的一个普通源，目标进程里就是普通的 `http://127.0.0.1:...` 请求。

### 怎么把它接到别的 App

1. 打开开关（服务在跑，`curl http://127.0.0.1:32511/health` 返回 `{"ok":true,...}`）。
2. 任何能发 HTTP 的地方填这条模板（`${title} ${type} ${options}` 按 OCS AnswererWrapper 约定替换）：
   `http://127.0.0.1:32511/query?title=${title}&type=${type}&options=${options}`，答案在 `data.answer`。
3. 别的 App 若要连，**它自己的 manifest 必须放行 cleartext**（`android:usesCleartextTraffic="true"` 或
   networkSecurityConfig 里允许 `127.0.0.1`），否则 `targetSdk ≥ 28` 的系统会直接抛
   `Cleartext HTTP traffic to 127.0.0.1 not permitted`。**学习通进程内由 `XposedEntry.hookCleartextLoopback()` 自动放行。**
4. 端口顺延过的话（例如 32512）按界面显示的实际端口填。

### 单测跑法（v1.7 新增）

```bash
javac -encoding UTF-8 -d build/testcls \
      app/src/main/java/com/xiaobai/quiz/{MiniJson,BankText,BankQuestion,BankParser,BankSource,BankIndex,LocalOcsServer,OcsClient}.java \
      tests/LocalOcsSelfTest.java
java -cp build/testcls com.xiaobai.quiz.LocalOcsSelfTest     # 56 PASS / 0 FAIL
```

覆盖：`/health` 200 + JSON 字段、`/query` 命中（`answer/from/bank/level`）、仅题干也能命中、
unset/空 `title` → `code=2`、不在库里 → `code=1`、POST JSON、POST 数组 options、POST form、
未知路径 404 `code=3`、端口占用顺延 +1、`stop()` 后可重起、`parseQuery` / `urlDecode` / `splitOptions` / `healthJson`、
`OcsClient.query()` 用内置模板真打本地服务拿到 `B`（未命中返回 null）。

（v1.6 的两套单测照样过：`BankSelfTest` 113 PASS / 0 FAIL、`BankSourcesSelfTest` 93 PASS / 0 FAIL；
后者现在要把 `LocalOcsServer.java` 加进编译列表。）

### 未测项（v1.7）

- 「本地题库服务」卡片开关 / 复制地址按钮的**真机点击流程**未实测（代码路径与其它按钮一致）。
- 前台服务与常驻通知的**真机表现**（Android 8〜15 各版本的通知渠道 / `startForeground` 是否被系统拦 /
  息屏后 loopback 是否可达）未实测；只做了「编译通过 + 逻辑路径」检查。
- 目标进程（学习通）里 `OcsClient` 走 `http://127.0.0.1:<port>` 的**真实往返**未实测
  （单测是在宿主机 JVM 里起同代码的服务打回环，没在 LSPosed 里跑过学习通）。
- `hookCleartextLoopback()` 在真实学习通进程里的命中情况未验证（hook 装不上也会被 try/catch 吞掉，不影响其它 hook）。
- 端口顺延后「内置源 URL 同步成实际端口」的**界面刷新时序**未在真机验证（代码里 900ms 后再刷一次卡片）。

## v1.8 变更（答题自动入库 + 从答题历史生成题库）

### 开关

`filesDir/banks/sources.json` 新增一段（默认 **true**，可关）：

```json
{"version":1,"ai":{"enabled":true},"autoSave":{"enabled":true},
 "localOcs":{"enabled":false,"useAi":false,"port":32511},"ocs":[]}
```

- `BankSources.autoSaveEnabled(json)` / `autoSaveEnabled(Context)`（缺段 / 解析失败按 true）
- `BankSources.setAutoSaveEnabled(Context, boolean)` —— 只改这一段，`ai` / `ocs` / `localOcs` 原样保留
- `BankSources.build(ai, ocs, local, autoSave)` 四参版本；三参版本默认 `autoSave=true`
- **`BankStore.stamp(ctx)` 里加了 `as:0/1` 指纹**，改开关会换 stamp → 目标进程的 `BankClient` 缓存失效重拉
- `BankStore.mergedJson()` 里加了 `"autoSave":{"enabled":...}` → `BankIndex.autoSave` 字段 → `BankClient.autoSaveBank(ctx)`
  （读不到配置按 **true**，与 `aiEnabled` 同一套老行为约定）
- 界面：题库页操作卡顶部 `swBankAutoSave` 开关（`BankUi.onAutoSaveToggle`）

### 跨进程上报

目标进程（学习通）里 `AutoAnswer.recordAnswer()` 在记日志之后调 `reportAutoSave()`：

| 项 | 值 |
| --- | --- |
| 动作 | `com.xiaobai.quiz.ACTION_ANSWER_AUTOSAVE`（`ConfigBridge.ACTION_ANSWER_AUTOSAVE`） |
| extra | `answer_question` = `{"stem":..,"options":["A. xx",..],"answer":"A","type":"single"}` |
| 鉴权 | 同一条通道的 `token`（`ConfigBridge.match`） |
| 主通道 | `ContentResolver.insert(content://com.xiaobai.quiz.bank/autosave?token=…, {json: …})` |
| 兜底 | 广播到 `.ConfigReceiver`（`exported=true`，**必须带 intent-filter**） |
| 线程 | `AutoAnswer.BANK_WRITE`（单线程池，不占答题主线程） |

写入路径：`BankProvider.insert`（path=`autosave`）→ `BankAuto.savePayload` →
`BankStore.appendMerged(ctx, "自动收藏", [q])` → 落 `filesDir/banks/自动收藏.json`
→ `{"name":"自动收藏","updatedAt":…,"items":[{id,stem,type,options,answer,source,note}]}`。

- 去重：`BankText.normalize(stem)`（`BankQuestion.dedupKey()`）——`1、中国的首都是…` 与 `中国的首都是…` 同一键
- 选项：存 `A. 选项文本` 原样文本（与 `BankParser` 一致），`BankAuto.optionsLookNormalized` 可校验
- 答案：选择题只存字母（`AB（选项文本…）` 的展示串在 `answerForBank` 里截到括号前取字母），
  填空 / 简答存原答案；`BankIndex.resolve` 的字母 / 文本 / 判断三路映射都能直接用
- 「自动收藏」就是普通本地库：列表里可勾选、可删、可导出

**为什么加了 provider insert**：广播在模块 App 处于**后台缓存态**时会被系统延迟派发（要等 App 回到前台才落地），
实测 `am broadcast` 返回成功但 `onReceive` 不动（`dumpsys activity processes` 显示 `cch-empty isPendingFreeze=true`）。
Provider 调用会把模块 App 的进程直接拉起来，App 在后台也能当场写盘。

### 从答题历史生成题库

题库页操作卡新增按钮「从答题历史生成题库」（`btnBankHistory` → `BankUi.generateFromHistory`）：

- 读 `filesDir/answer_history.log`（`AnswerHistoryStore.records()`）
- 筛 `question` / `answer` 都非空的条目，`type` 用 `BankText.inferType`
- 合并进 `filesDir/banks/答题历史.json`（name=`答题历史`），条目 `{stem=question,answer=answer,type=…}`，**无 options**
  → 匹配走 `contains` / `bigram` 两级；文本答案会被 `BankIndex.resolve` 映射成页面字母
- 归一化去重；已存在则合并追加
- 提示：`已从历史生成 N 条（跳过 M 条重复）`（`BankAuto.historyResultText(added, skipped)`）

### 后台写入后的列表刷新

`BankUi.notifyBankChanged()`（静态钩子）：`BankAuto.savePayload` / `generateFromHistory` 写盘成功后调它，
活着的题库页 `ui.post(refresh())` 立刻重画；App 不在前台则下次 `onResume` / 切到题库页时 `refresh()` 自动拉新。

### 单测（v1.8 新增）

```bash
javac -encoding UTF-8 -nowarn -cp "$ANDROID_JAR:$XPOSED_JAR" -d build/testcls \
      $(find build/gen app/src/main/java -name '*.java') tests/AutoBankSelfTest.java
java -cp "build/testcls:$ANDROID_JAR" com.xiaobai.quiz.AutoBankSelfTest   # 78 PASS / 0 FAIL
```

覆盖：上报载荷往返（`payloadOf` → `fromPayload`）、`autoSave` 开关默认 true / 写回 / 三参重载、
答案形态（`A（北京）` → `A`、多选 `AB`、填空原样）、选项带 `A.` 前缀、归一化去重、
历史→题库（空题干 / 空答案跳过 + 去重 + `skipped` 计数）、合并追加语义（`newOnly` 幂等）、
入库后被 `BankIndex.lookup` 命中（exact → 页面字母）、历史条目（无选项）命中 + 文本答案映射字母、
`autoSave` 进 `stamp` 指纹。

### 未测项（v1.8）

- 学习通进程内 `AutoAnswer.reportAutoSave` 的真实触发（需真机答题）未实测；机制用 `am broadcast` / `content insert` 在模块侧单独验证。
- `BankUi` 历史生成按钮的真机点击流程未实测（逻辑层用 JVM 单测覆盖）。
- 题库镜像（`BankMirror`）在「自动收藏」频繁追加时的分片上限行为未实测（`MAX_MIRROR_CHARS=400000`，超限自动清空并只用 provider）。


---

## v1.9 / versionCode 10 变更（答题日志列表 = 第 4 个 tab「日志」）

### 要解决的问题

答过的题要能在 App 里翻看：时间、题型、题干、答案、来源。v1.8 之前只有 `HistoryActivity`
（配置页「查看历史」按钮进去的纯文本页），既不在主导航里，也没有题型标签 / 来源 / 展开长题干。

### 改动一览

| 文件 | 改动 |
|---|---|
| `AnswerLog.java` | 上限提成常量：`MAX_TIME_CHARS=32 / MAX_TYPE_CHARS=16 / MAX_QUESTION_CHARS=1200（原 600）/ MAX_ANSWER_CHARS=600（原 300）/ MAX_EXPLANATION_CHARS=1400`；新增 `typeLabel()`（single/multi/judge/fill/essay 与旧写法 选择/填空/简答 → 单选/多选/判断/填空/简答）、`shortTime()`（`2026-12-31 09:52:07` → `12-31 09:52`）、`sourceText()`（空说明兜底「来源：AI 模型」）。`safe()` 仍把 `\|`/换行压成全角与空格，一行一条可 5 段切分 |
| `ApiClient.java` | `Result` 新增 `source` 字段（默认「AI 模型」）；`ok(answer, raw, source)` / `withSource(r, source)`；`askWithFallback()` 三条线路分别标「AI 模型 · 主线路 / 备用线路 / DeepSeek」；`withAnswer()` 保留 source |
| `AutoAnswer.java` | `recordAnswer(activity, q, type, answer, source)`：题型以题干模型 `type` 为准（`typeOfQuestion()` → single/multi/judge/fill/essay），题干 `q.title`，答案 = 最终点选/填入内容，来源 = `r.source`。`finishAnswer()` 多带一个 `recordSource` 参数（4 处调用点全补）。`tryBankAnswer()` 命中时给来源文案：`本地题库命中 · <库名> · 级别 <level> · 分数 <score>` / `在线题库命中 · <源名>`。写盘：provider insert `content://com.xiaobai.quiz.bank/record?token=…` → 失败退回 `ACTION_ANSWER_RECORD` 广播（两条路都进 `AnswerHistoryStore.merge`） |
| `LogUi.java`（新） | 「日志」页全部交互：`attach()` / `refresh()` / `card()` / `confirmClear()`；空态切换、统计文案、按钮禁用态、点击卡片展开/收起题干 |
| `res/layout/view_log.xml`（新） | 标题区 + 统计卡（`tvLogSummary` / `btnLogClear`）+ 空态（`logEmpty`）+ 列表容器（`logList`） |
| `res/drawable/ic_list.xml`（新） | 三行列表图标（24dp vector，用当前色 colorFilter 上色，与其它 tab 图标一致） |
| `res/layout/activity_main.xml` | 新增 `pageLog`（include `view_log`）与底部导航第 4 个 tab `tabLog`（`icNavLog` / `tvNavLog`） |
| `MainActivity.java` | `VERSION_NAME="1.9"`；`pageLog` / `tabLog` / `icNavLog` / `tvNavLog` 绑定；`tabLog` 点击 → `selectTab(3)`；`selectTab()` 支持第 4 页并在切入时 `logUi.refresh()`；`onResume()` 在日志页可见时刷新；`logUi = new LogUi(this); logUi.attach()` |
| `res/values/strings.xml` | `xb_tab_log` / `xb_log_*`（标题、副标题、统计、空态、展开/收起、清空确认弹窗文案）共 13 条 |
| `AndroidManifest.xml` / `app/build.gradle` / `scripts/build_apk.sh` | 版本 1.9 / versionCode 10；脚本默认产物 `dist/xiaobai-1.9.apk` |

### 日志格式（一行一条，`filesDir/answer_history.log`）

```
答题记录|2026-12-31 12:13:07|简答|请简述光合作用中光反应阶段发生的场所…|类囊体薄膜；光系统 I/II；ATP 与 NADPH|AI 模型 · DeepSeek
答题记录|2026-12-31 12:10:05|单选|光在真空中的速度是多少？|A|本地题库命中 · 物理基础 · 级别 exact · 分数 1.0
答题记录|2026-12-31 12:11:42|多选|下列关于细胞膜的描述哪些是正确的？|ABD|在线题库命中 · ocsSrc
答题记录|2026-12-31 12:12:30|判断|我国现行宪法是1982年通过的。|正确|AI 模型 · 主线路
```

字段：`PREFIX | time | type | question | answer | explanation(来源)`。
上限：时间 32 / 题型 16 / 题干 1200 / 答案 600 / 来源 1400 字；超过追加 `…`（截断后 1201 字等）。
竖线 → 全角 `｜`，`\r`/`\n` → 空格；`decodeLine()` 只认带前缀的行，少于 4 段丢弃。

### 四个 tab

`总览（tabOverview） → 配置（tabConfig） → 题库（tabBank） → 日志（tabLog）`，
`selectTab(0|1|2|3)`，`styleTab()` 统一处理选中色 / 背景 / 加粗。

### 日志页的读法

1. `AnswerHistoryStore.records(context)`：`filesDir/answer_history.log` 一行一条 → `AnswerLog.decodeLine` → `Map<key,Entry>`
   （key = time+type+question+answer 去重）→ 按 `time` 倒序 → 最多 300 条。
2. `LogUi.refresh()`：`共 N 条 · 最近更新 MM-dd HH:mm`（取第一条的时间）、空态 / 列表切换、`清空日志` 按钮禁用态。
3. 每张卡片：标题行（`短时间` + `题型标签` 药丸）→ 题干（`maxLines=3` + 省略号，>90 字或含换行时挂「点击展开全文」）→
   答案（`答案：…` 粗体绿字 + `bg_pill_green`）→ 来源小字。
4. 「清空日志」= `AlertDialog` 二次确认（带条数）→ `AnswerHistoryStore.clear()` → `refresh()` + Toast。

### 单测（v1.9 新增）

```bash
javac -encoding UTF-8 -d build/testcls \
      app/src/main/java/com/xiaobai/quiz/AnswerLog.java tests/AnswerLogSelfTest.java
java -cp build/testcls com.xiaobai.quiz.AnswerLogSelfTest     # 61 PASS / 0 FAIL
```

覆盖：格式→解析往返（6 字段逐项相等）、竖线/换行转义与 5 段切分、题干 1200 / 答案 600 / 说明 1400 截断、
999 字不截断、题型标签 11 种映射、时间短标签 4 种、来源小字 4 种、5 种题型往返、
多行文本解析（4 行里混一行无关文本只留 3 条、缺字段丢弃）、去重 / 倒序 / 清空。

全量回归（带 `build/gen` 里的 `R.java`）：`AnswerSelfTest 69`、`BankSelfTest 113`、`BankSourcesSelfTest 93`、
`AutoBankSelfTest 78`、`LocalOcsSelfTest 56`、`AnswerLogSelfTest 61`，全部 0 FAIL。

### 真机验证（2026-12-31，本机 1272x2772 / density 476）

- 装 `dist/xiaobai-1.9.apk` → `pm install -r` Success；`aapt2 dump badging` 显示 `versionCode='10' versionName='1.9'`。
- 往 `filesDir/answer_history.log` 追加 4 条真格式记录（单选/多选/判断/简答各一，含 1.0 / ocsSrc / DeepSeek 三种来源）+ 原有 2 条，
  `am start -n com.xiaobai.quiz/.MainActivity` 后截图确认：底部 4 个 tab（总览/配置/题库/日志，日志选中态高亮）、
  `共 6 条 · 最近更新 12-31 12:13`、卡片按时间倒序、题型药丸、答案绿底高亮、来源小字（含旧记录兜底「来源：AI 模型」）。
- 点击长题干卡片 → 题干从 3 行展开成全文、提示从「点击展开全文」变「点击收起」（截图对比确认）。
- 验证完已把 `answer_history.log` 还原成验证前的 2 条（备份 `/data/local/tmp/answer_history.log.bak`）。

### 未测项（v1.9）

- 「清空日志」的 AlertDialog 真机点击流程未实测（截图被另一个 DSH 会话的悬浮窗遮挡、坐标不稳）；弹窗逻辑
  （标题/带条数的正文/取消-清空两个按钮）由代码与 `AnswerHistoryStore.clear()` 单测级覆盖。
- 学习通进程内一次真实作答 → provider insert / 广播 → 日志页出现新记录的完整端到端链路未实测（需真机答题）；
  模块侧写入通道（provider insert 与广播两条）由 v1.8 线用 `am broadcast` / `content insert` 单独验证过。
- 300 条满载时的滚动流畅度未实测（当前真机只渲染 6 条）。
