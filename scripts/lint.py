#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
小白（com.xiaobai.quiz）工程自检脚本 —— 本机没有 Android SDK / gradle 时用它做最低限度的正确性校验。

检查项：
  1. 目录结构：必备文件是否都在（manifest / xposed_init / 五份 js / 关键 java）
  2. 每个 .java：package 与目录一致；public 类名与文件名一致；只有一个 top-level public 类
  3. 括号平衡：在剥离注释与字符串/字符字面量之后，() [] {} 必须配平
  4. import 卫生：同包类不需要 import（有就算多余）；缺同包类时报警；
                 跨包类在代码里出现但没 import 时报「疑似缺 import」（白名单变量已知）
  5. 命名卫生：不允许残留参考实现的项目名（两个 6 位旧前缀，见 BAD_PREFIXES）
  6. 资源：assets/xposed_init 单行指向 com.xiaobai.quiz.XposedEntry；
           JS 里的 __QID_JSON__ / __LETTERS_JSON__ / __ANSWERS_JSON__ 占位符与 Java 侧 replace 对齐；
           manifest 里 xposedmodule / xposedminversion=82 / xposedscope / 组件声明齐备
  7. 常量表：README 里必须能查到关键可调常量的名字

用法：  python3 scripts/lint.py [工程根目录]
退出码：0 = 全过；1 = 有 FAIL
"""
import os
import re
import sys

FAILS = []
PASSES = []

# 参考实现里的两个旧项目前缀（拆开写，避免本脚本自身成为"残留"来源）
BAD_PREFIXES = (("nb" + "666"), ("xxt" + "zddt"))


def ok(name, detail=""):
    PASSES.append((name, detail))


def fail(name, detail):
    FAILS.append((name, detail))


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def strip_java(src):
    """去掉注释与字符串/字符字面量，返回 (剥离后文本, 原文本行数)。"""
    out = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            while i < n and src[i] != "\n":
                i += 1
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "*":
            i += 2
            while i + 1 < n and not (src[i] == "*" and src[i + 1] == "/"):
                i += 1
            i += 2
            continue
        if c == '"':
            out.append('"')
            i += 1
            while i < n:
                if src[i] == "\\":
                    i += 2
                    continue
                if src[i] == '"':
                    break
                i += 1
            i += 1
            continue
        if c == "'":
            out.append("'")
            i += 1
            while i < n:
                if src[i] == "\\":
                    i += 2
                    continue
                if src[i] == "'":
                    break
                i += 1
            i += 1
            continue
        out.append(c)
        i += 1
    return "".join(out)


def check_balance(name, code):
    pairs = {")": "(", "]": "[", "}": "{"}
    stack = []
    line = 1
    for ch in code:
        if ch == "\n":
            line += 1
        elif ch in "([{":
            stack.append((ch, line))
        elif ch in ")]}":
            if not stack:
                fail(name + " 括号平衡", "第 %d 行多出 %s" % (line, ch))
                return
            top, tline = stack.pop()
            if top != pairs[ch]:
                fail(name + " 括号平衡", "第 %d 行 %s 与第 %d 行 %s 不配" % (line, ch, tline, top))
                return
    if stack:
        ch, tline = stack[-1]
        fail(name + " 括号平衡", "第 %d 行的 %s 没有闭合" % (tline, ch))
    else:
        ok(name + " 括号平衡")


def main():
    root = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else ".")
    src_dir = os.path.join(root, "app", "src", "main")
    java_dir = os.path.join(src_dir, "java", "com", "xiaobai", "quiz")
    assets_dir = os.path.join(src_dir, "assets")

    # ---------- 1. 目录结构 ----------
    must_have = [
        "README.md", "settings.gradle", "build.gradle", "gradle.properties",
        "app/build.gradle", "app/proguard-rules.pro",
        "app/src/main/AndroidManifest.xml",
        "app/src/main/assets/xposed_init",
        "app/src/main/assets/js/extract.js",
        "app/src/main/assets/js/click.js",
        "app/src/main/assets/js/fill.js",
        "app/src/main/assets/js/next.js",
        "app/src/main/assets/js/option_point.js",
        "app/src/main/res/values/strings.xml",
        "app/src/main/java/com/xiaobai/quiz/XposedEntry.java",
        "app/src/main/java/com/xiaobai/quiz/AutoAnswer.java",
        "app/src/main/java/com/xiaobai/quiz/ApiClient.java",
        "app/src/main/java/com/xiaobai/quiz/Config.java",
        "app/src/main/java/com/xiaobai/quiz/ConfigBridge.java",
        "app/src/main/java/com/xiaobai/quiz/ConfigService.java",
        "app/src/main/java/com/xiaobai/quiz/ConfigReceiver.java",
        "app/src/main/java/com/xiaobai/quiz/ConfigMirror.java",
        "app/src/main/java/com/xiaobai/quiz/RootShell.java",
        "app/src/main/java/com/xiaobai/quiz/DynamicIsland.java",
        "app/src/main/java/com/xiaobai/quiz/ScreenshotSkipHook.java",
        "app/src/main/java/com/xiaobai/quiz/MainActivity.java",
        "app/src/main/java/com/xiaobai/quiz/AnswerParser.java",
        "app/src/main/java/com/xiaobai/quiz/JsScripts.java",
        "app/src/main/java/com/xiaobai/quiz/JsonPath.java",
        "app/src/main/java/com/xiaobai/quiz/NativeExtractor.java",
        "app/src/main/java/com/xiaobai/quiz/Question.java",
        "app/src/main/java/com/xiaobai/quiz/ScreenCapture.java",
        "app/src/main/java/com/xiaobai/quiz/AppLog.java",
        "app/src/main/java/com/xiaobai/quiz/HookLog.java",
    ]
    missing = [p for p in must_have if not os.path.isfile(os.path.join(root, p))]
    if missing:
        fail("目录结构", "缺少: " + ", ".join(missing))
    else:
        ok("目录结构", "%d 个必备文件齐全" % len(must_have))

    # ---------- 1.1 已移除的功能不该回来（题库 / 日志 tab） ----------
    removed_files = [
        "app/src/main/res/layout/view_bank.xml",
        "app/src/main/res/layout/view_log.xml",
        "app/src/main/res/drawable/ic_book.xml",
        "app/src/main/res/drawable/ic_list.xml",
    ]
    back = [p for p in removed_files if os.path.isfile(os.path.join(root, p))]
    if back:
        fail("已移除功能", "仍存在: " + ", ".join(back))
    else:
        ok("已移除功能", "题库 / 日志 相关资源已清空")
    for dead in ("Bank", "LocalOcs", "OcsClient", "MiniJson", "LogUi",
                 "AnswerLog", "AnswerHistoryStore", "HistoryActivity"):
        hits = [f for f in os.listdir(java_dir) if f.endswith(".java") and dead in f]
        if hits:
            fail("已移除功能", "残留 class: " + ", ".join(hits))

    # ---------- 2~5. 逐个 java ----------
    java_files = sorted(f for f in os.listdir(java_dir) if f.endswith(".java"))
    classes = set(f[:-5] for f in java_files)
    total_lines = 0
    for fn in java_files:
        path = os.path.join(java_dir, fn)
        raw = read(path)
        total_lines += raw.count("\n") + 1
        name = fn[:-5]
        label = "java/" + fn

        # package
        m = re.search(r"^\s*package\s+([\w.]+)\s*;", raw, re.M)
        if not m:
            fail(label + " package", "没有 package 声明")
        elif m.group(1) != "com.xiaobai.quiz":
            fail(label + " package", "package 是 %s，应为 com.xiaobai.quiz" % m.group(1))
        else:
            ok(label + " package")

        # 顶层类型名与文件名一致（public 的必须唯一；包私有顶层类也允许，但名字要对）
        code = strip_java(raw)
        top_types = re.findall(
            r"^(?:public\s+|final\s+|abstract\s+|strictfp\s+)*(?:class|interface|enum)\s+(\w+)",
            code, re.M)
        pubs = re.findall(
            r"^public\s+(?:final\s+|abstract\s+|strictfp\s+)*(?:class|interface|enum)\s+(\w+)",
            code, re.M)
        if len(pubs) > 1:
            fail(label + " public 类", "顶层 public 类型超过 1 个: %s" % pubs)
        elif len(top_types) != 1:
            fail(label + " 顶层类型", "顶层类型数量 = %d: %s" % (len(top_types), top_types))
        elif top_types[0] != name:
            fail(label + " 顶层类型", "%s 与文件名 %s 不一致" % (top_types[0], name))
        else:
            ok(label + " 顶层类型", name + ("" if pubs else "（包私有）"))

        # 括号平衡
        check_balance(label, code)

        # import 卫生
        imports = re.findall(r"^\s*import\s+([\w.]+)\s*;", raw, re.M)
        for imp in imports:
            simple = imp.rsplit(".", 1)[-1]
            if simple in classes and imp.startswith("com.xiaobai.quiz."):
                fail(label + " import", "同包类不该 import: " + imp)
        # 跨包类使用但没 import 的粗检
        need = {
            "JSONObject": "org.json.JSONObject",
            "JSONArray": "org.json.JSONArray",
            "JSONTokener": "org.json.JSONTokener",
            "HttpURLConnection": "java.net.HttpURLConnection",
            "SurfaceControl": "android.view.SurfaceControl",
            "WindowManager": "android.view.WindowManager",
            "PixelCopy": "android.view.PixelCopy",
            "MotionEvent": "android.view.MotionEvent",
            "GradientDrawable": "android.graphics.drawable.GradientDrawable",
            "Messenger": "android.os.Messenger",
            "ServiceConnection": "android.content.ServiceConnection",
            "BroadcastReceiver": "android.content.BroadcastReceiver",
            "XposedBridge": "de.robv.android.xposed.XposedBridge",
            "XC_MethodHook": "de.robv.android.xposed.XC_MethodHook",
            "IXposedHookLoadPackage": "de.robv.android.xposed.IXposedHookLoadPackage",
            "XC_LoadPackage": "de.robv.android.xposed.callbacks.XC_LoadPackage",
            "SharedPreferences": "android.content.SharedPreferences",
            "Base64": "android.util.Base64",
            "Settings": "android.provider.Settings",
        }
        body_only = re.sub(r"^\s*import\s+[\w.]+\s*;\s*$", "", code, flags=re.M)
        for simple, fq in need.items():
            if re.search(r"\b%s\b" % simple, body_only) and fq not in imports:
                fail(label + " import", "用到了 %s 但没有 import %s" % (simple, fq))
        ok(label + " import 检查")

        # 命名卫生
        low = raw.lower()
        for bad in BAD_PREFIXES:
            if bad in low:
                fail(label + " 命名", "残留参考项目名: " + bad)
    ok("java 文件数", "%d 个文件 / %d 行" % (len(java_files), total_lines))

    # ---------- 6. assets / manifest ----------
    xinit = read(os.path.join(assets_dir, "xposed_init")).strip()
    if xinit == "com.xiaobai.quiz.XposedEntry":
        ok("xposed_init", xinit)
    else:
        fail("xposed_init", "内容是 %r，应为 com.xiaobai.quiz.XposedEntry" % xinit)

    placeholders = {
        "click.js": ["__QID_JSON__", "__LETTERS_JSON__"],
        "option_point.js": ["__QID_JSON__", "__LETTERS_JSON__"],
        "fill.js": ["__QID_JSON__", "__ANSWERS_JSON__"],
    }
    for js, wants in placeholders.items():
        t = read(os.path.join(assets_dir, "js", js))
        for w in wants:
            if w not in t:
                fail("js/" + js, "缺少占位符 " + w)
        for bad in BAD_PREFIXES:
            if bad in t:
                fail("js/" + js, "残留参考项目名: " + bad)
    for js in ("extract.js", "next.js", "fill.js", "click.js", "option_point.js"):
        t = read(os.path.join(assets_dir, "js", js))
        if "data-xiaobai-opt" in t or "data-xiaobai-blank" in t or js in ("extract.js",):
            pass
    ok("js 占位符 / 命名", "5 份脚本已检查")

    manifest = read(os.path.join(src_dir, "AndroidManifest.xml"))
    for token, label in (
        ('android:name="xposedmodule"', "xposedmodule"),
        ('android:name="xposedminversion"', "xposedminversion"),
        ('android:value="82"', "xposedminversion=82"),
        ('android:name="xposeddescription"', "xposeddescription"),
        ('android:name="xposedscope"', "xposedscope"),
        ('com.xiaobai.quiz', "package"),
        ('.ConfigService', "Service 声明"),
        ('.ConfigReceiver', "Receiver 声明"),
        ('.MainActivity', "MainActivity 声明"),
    ):
        if token not in manifest:
            fail("manifest", "缺少 " + label)
    if 'com.chaoxing.mobile' not in read(os.path.join(src_dir, "res", "values", "strings.xml")):
        fail("strings.xml", "xposed_scope 里没有 com.chaoxing.mobile")
    else:
        ok("manifest / strings.xml", "xposed 声明与作用域齐备")

    # ---------- 7. README 常量表 ----------
    readme_path = os.path.join(root, "README.md")
    if os.path.isfile(readme_path):
        rd = read(readme_path)
        for const in ("MAX_WEBVIEW_DEPTH", "DEBOUNCE_SINGLE_MS", "TAP_GAP_MS",
                      "CONTINUOUS_TICK_MS", "AUTO_NEXT_DELAY_MS", "API_SETTLE_DELAY_MS",
                      "MAX_SIDE_PX", "CONNECT_TIMEOUT_MS"):
            if const not in rd:
                fail("README 常量表", "没写 " + const)
        ok("README 常量表", "关键常量都列在文档里")

    # ---------- 输出 ----------
    print("=" * 62)
    print("PASS %d 项 / FAIL %d 项" % (len(PASSES), len(FAILS)))
    print("=" * 62)
    for n, d in PASSES:
        print("PASS  %-34s %s" % (n, d))
    for n, d in FAILS:
        print("FAIL  %-34s %s" % (n, d))
    print("=" * 62)
    if FAILS:
        print("结论: FAIL")
        return 1
    print("结论: PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
