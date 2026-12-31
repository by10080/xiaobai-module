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
xiaobai-module/
├─ README.md
├─ .gitignore                           ← build/ dist/ keystore/ *.apk 都不进 git
├─ settings.gradle / build.gradle / gradle.properties
├─ scripts/build_apk.sh                 ← 无 Android SDK 时一键出包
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
│     ├─ res/layout/{activity_main,view_overview,view_config}.xml
│     ├─ res/mipmap-*/ic_launcher.png
│     └─ java/com/xiaobai/quiz/         ← 20 个类，每个类顶部有职责注释
├─ tests/AnswerSelfTest.java            ← 答案解析 / 文本上限纯 Java 单测（javac + java 直接跑）
```

界面只有 **2 个 tab**：总览 / 配置。公开版不含题库（本地 / 在线 / 本地 OCS 服务）与答题日志功能，
答题只走「抓题 → 模型 → 落答案」这一条链路。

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
一键脚本：`scripts/build_apk.sh`（已实测，约 7 秒出包，产物 `dist/xiaobai-1.10.apk`）。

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
  KS_PASS=<你的 keystore 密码> bash scripts/build_apk.sh
```

> `KS_PASS` **必须**由环境变量提供（脚本里没写死任何密码）；首次运行会自动在 `keystore/xiaobai.jks` 生成签名证书。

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
  --out dist/xiaobai-1.10.apk build/unsigned.apk
apksigner verify --verbose dist/xiaobai-1.10.apk
```

### 这条路线的坑（都已在脚本里绕开）

- **`/storage` 是 noexec**：`java -jar /storage/.../r8.jar` 起不来。用 `java -cp r8.jar com.android.tools.r8.D8`，并把 jar 先拷到 `/data/user/0/com.dsh.android/files/home/xb_build/`。
- **缺 `zipalign`**：targetSdk 28 不强制；`apksigner` 走 v2/v3 签名，实测 `verify` 直接通过，不需要对齐。
- **缺 `d8` 二进制**：用 r8 那个 jar 里的 D8 主类，`--min-api 26` 对应 dex 038。
- **r8 在 Maven Central 是 404**：r8 只挂在 Google Maven（`dl.google.com/dl/android/maven2/...`），别去 repo1.maven.org 找。
- **`rm -rf` 全清重建**的意义：`build/gen` 里的 R.java 必须每次重新生成，不然 `aapt2 link` 换 id 后 javac 编出来的 R 常量对不上资源表。
- **keystore 放在 `keystore/xiaobai.jks`（密码由环境变量 `KS_PASS` 提供，alias `xiaobai`）**，脚本里 `KS` 可覆盖；放在 `build/` 外是因为清 build 目录会把签名密钥一起删掉，下次重签证书变了就不能覆盖安装。`keystore/` 与 `*.jks` 都在 `.gitignore` 里，不进 git。
- **manifest 必须带 `android:versionCode` / `versionName`**：否则 `aapt2 dump badging` 里 versionCode 是空的，部分安装器会拒装。已在 `AndroidManifest.xml` 根标签写好 `versionCode="11" versionName="1.10"`。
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
| 配置面板的字段 / 文案 | `res/layout/view_config.xml` + `MainActivity.fillForm()` / `readUi()`（字段绑定在 `bindViews()`） |
| 总览卡片 | `res/layout/view_overview.xml` + `MainActivity.refreshDashboard()` |
| 底部导航（2 个 tab：总览 / 配置） | `res/layout/activity_main.xml` 的 `tabOverview` / `tabConfig` + `MainActivity.selectTab(0|1)` / `styleTab()` |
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
| `AppLog.MAX_LINES` | 500 行 | 面板日志最多保留 | `AppLog.java` |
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

## 9. 已知未测项

- 贴图 / 视觉线路的 `PixelCopy` 截屏与 data URL 请求，只在代码层面对齐参考实现，**未在真机跑通**。
- `SurfaceControl.Transaction.setSkipScreenshot` 的常量在 API 30~35 之间存在差异，`ScreenshotSkipHook` 失败时只是岛会被截进图，不影响答题。
- `assets/js/*.js` 是从反编译产物整理过来的**原文（DOM 标记属性统一用 `data-xiaobai-*` 前缀）**，选择器命中率依赖学习通页面版本；未在本机真机验证任何一版页面。
- 原生控件兜底（`NativeExtractor.extract()`）是按 A/B 字母排版做的启发式，比 WebView 路线粗糙，命中率未测。
- 跨进程配置在**完全无 root** 时走 FIXED_TOKEN + Service/Broadcast 这条回退链（见 §7），未在免 root 环境实测握手。
- Gradle/AGP 未在本机实际构建过（本机无 Android SDK），改走 `scripts/build_apk.sh` 无 SDK 路线：aapt2 + javac + D8 + apksigner 全流程已实测通过，产出 `dist/xiaobai-1.10.apk`（v2+v3 签名，`apksigner verify` 通过）。APK 内部成员（classes.dex / assets 5 份 js / xposed_init / 三个 xposed meta-data）已逐项核对。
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

---

## v1.10 / versionCode 11 变更（公开版：移除题库与日志）

公开版只保留「AI 答题」这一条主链路。**题库**（1.4 本地题库 → 1.6 多来源 OCS → 1.7 本地 OCS 服务 → 1.8 自动入库）
与**日志**（1.9 答题日志 tab）两个功能整套拆掉了，其余功能原样保留。

### 删掉的文件

| 类别 | 文件 |
|---|---|
| 本地题库 / 索引 | `BankQuestion.java`、`BankParser.java`、`BankIndex.java`、`BankText.java` |
| 题库存取 | `BankStore.java`、`BankMirror.java`、`BankProvider.java`、`BankAuto.java` |
| 在线题库（OCS） | `BankSource.java`、`BankSources.java`、`BankClient.java`、`OcsClient.java`、`MiniJson.java` |
| 本地题库服务 | `LocalOcsServer.java`、`LocalOcsService.java` |
| 题库界面 | `BankUi.java`、`res/layout/view_bank.xml`、`res/drawable/ic_book.xml` |
| 答题日志 / 历史 | `LogUi.java`、`AnswerLog.java`、`AnswerHistoryStore.java`、`HistoryActivity.java`、`res/layout/view_log.xml`、`res/drawable/ic_list.xml` |
| 相关单测 | `tests/BankSelfTest.java`、`tests/BankSourcesSelfTest.java`、`tests/AutoBankSelfTest.java`、`tests/LocalOcsSelfTest.java`、`tests/AnswerLogSelfTest.java` |

### 改动的文件

| 文件 | 改动 |
|---|---|
| `activity_main.xml` | 删 `pageBank` / `pageLog` 两个页面容器与 `tabBank` / `tabLog` 两项；底部导航只剩 **2 个 tab：总览 / 配置** |
| `MainActivity.java` | 删 `bankUi` / `logUi` / `tabBank` / `tabLog` 的绑定与 `selectTab(2|3)`；`selectTab` 只接受 0 / 1；删配置页「查看历史」按钮的跳转；`VERSION_NAME` → `"1.10"` |
| `view_config.xml` | 删 `btnHistory` 按钮 |
| `strings.xml` | 删 `xb_tab_bank` 系列、`xb_bank_*`、`xb_local_ocs_*`、`xb_tab_log` 系列、`xb_log_*`、`xb_btn_history` |
| `AutoAnswer.java` | 删 `tryBankAnswer()` / `queryOnlineSources()` / `optionsText()` / `twoDigits()` / `BANK_SEQ` / `BANK_APPLY_DELAY_MS` / `BANK_WRITE`、`recordAnswer()` / `reportAutoSave()` / `insertAutoSave()` / `typeOfQuestion()`；`onExtracted` 直接走模型；`finishAnswer()` 只留 `(activity, fromContinuous, q, toastText)` |
| `ConfigBridge.java` | 删 `ACTION_ANSWER_RECORD` / `ACTION_ANSWER_AUTOSAVE` / `EXTRA_ANSWER_RECORD` / `EXTRA_ANSWER_QUESTION` |
| `ConfigReceiver.java` | 删答题记录与自动入库两个分支；保留 `ACTION_GET_CONFIG` / `ACTION_SET_ISLAND` / `ACTION_HOOK_ACTIVE` |
| `XposedEntry.java` | 删本地题库的 loopback 放行，改为通用的明文 HTTP 放行 `hookCleartext()`（模型接口可以是 http） |
| `AndroidManifest.xml` | `versionCode 10 → 11`、`versionName 1.9 → 1.10`；删 `HistoryActivity`、`LocalOcsService`、`BankProvider`、两条 ANSWER_* intent-filter；删 `READ/WRITE_EXTERNAL_STORAGE` 与 `FOREGROUND_SERVICE` |
| `scripts/lint.py` | 必备文件表按现状更新；新增「已移除功能」检查（题库 / 日志 文件不许回来） |
| `scripts/build_apk.sh` | 默认 `VERSION_NAME` → `1.10`，用法注释补 `KS_PASS` |

### 现在的答题流程

```
音量+ / 音量- → 抓题 → 组 prompt → 三线路模型（主 / 备用 / DeepSeek）→ 点击 / 填空 / 多选取消 → 自动下一题
```

没有模型请求以外的答题来源了：抓不到题就跳过该题，没配模型就提示去面板填。

### 未测项（v1.10）

- 2 个 tab 的界面只做了编译与资源引用静态核对，**没有装到 LSPosed 里真机点一遍**。
- `hookCleartext()` 放行明文 HTTP 的行为未在真机用 http 接口地址验证过。
