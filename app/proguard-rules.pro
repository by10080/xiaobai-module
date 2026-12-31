# ===== 小白（com.xiaobai.quiz）混淆规则 =====
# 目前 release 也是 minifyEnabled false（模块体量小，没必要冒 R8 改名风险）。
# 如果将来要开混淆，下面这些必须保留。

# Xposed 入口（assets/xposed_init 里写的就是这个类名，被 LSPosed 反射加载）
-keep class com.xiaobai.quiz.XposedEntry { *; }
-keep class de.robv.android.xposed.** { *; }

# 被 Android 框架 / 其他进程按名字拉起的组件
-keep class com.xiaobai.quiz.MainActivity { *; }
-keep class com.xiaobai.quiz.HistoryActivity { *; }
-keep class com.xiaobai.quiz.ConfigService { *; }
-keep class com.xiaobai.quiz.ConfigReceiver { *; }

# Hook 里用反射调 evaluateJavascript / PixelCopy / SurfaceControl，字符串名字必须留着
-keepclassmembers class * {
    public * evaluateJavascript(..);
}
-keep class android.view.SurfaceControl$Transaction { *; }

# org.json / java.lang.reflect 都用得上，别被裁
-keep class org.json.** { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# 关掉混淆期的日志裁剪提示
-dontwarn androidx.annotation.**
