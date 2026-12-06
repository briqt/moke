# v0.1 release 未开启混淆。以下规则为将来开启 R8 时预留。

# sshj / BouncyCastle：保留，避免反射相关问题
-keep class net.schmizz.sshj.** { *; }
-dontwarn net.schmizz.sshj.**
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn org.slf4j.**

# 终端渲染内核（vendored, Apache-2.0）
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }

# JNA / UniFFI（Rust core 强类型桥接）
-keepattributes RuntimeVisibleAnnotations
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class com.briqt.moke.core.uniffi.** { *; }
-dontwarn java.awt.**
