# Keep original source positions in on-device crash reports while shrinking unused code.
-dontoptimize
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,RuntimeVisibleAnnotations

-keep,allowshrinking public class com.briqt.moke.ui.ViewerBridge
-keepclassmembers public class com.briqt.moke.ui.ViewerBridge {
    @android.webkit.JavascriptInterface public <methods>;
}

# 终端渲染内核（vendored, Apache-2.0）
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }

# JNA / UniFFI（Rust core 强类型桥接）
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class com.briqt.moke.core.uniffi.** { *; }
-dontwarn java.awt.**
