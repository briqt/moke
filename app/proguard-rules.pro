# Keep original source positions in on-device crash reports while shrinking unused code.
-dontoptimize
-dontobfuscate
-keepattributes SourceFile,LineNumberTable,RuntimeVisibleAnnotations

-keep,allowshrinking public class com.briqt.moke.ui.ViewerBridge
-keepclassmembers public class com.briqt.moke.ui.ViewerBridge {
    @android.webkit.JavascriptInterface public <methods>;
}

# JCA loads provider implementations by class name.
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class org.bouncycastle.openssl.PEMDecryptor
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn javax.crypto.**

-dontwarn net.schmizz.sshj.**
-dontwarn org.ietf.jgss.**
-dontwarn javax.security.auth.login.**
-dontwarn org.slf4j.**

# 终端渲染内核（vendored, Apache-2.0）
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }

# JNA / UniFFI（Rust core 强类型桥接）
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class com.briqt.moke.core.uniffi.** { *; }
-dontwarn java.awt.**
